// Package redis reads the revocation state auth-service owns and listens for
// JWKS and revocation invalidation signals. gateway-auth never writes to these keys.
package redis

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	goredis "github.com/redis/go-redis/v9"
	"go.uber.org/zap"

	"github.com/ecommerce/gateway-auth/internal/common/keybuilder"
	"github.com/ecommerce/gateway-auth/internal/domain"
)

type jtiCacheEntry struct {
	denied    bool
	expiresAt time.Time
}

type userCacheEntry struct {
	hasMarker     bool
	revokedBefore int64
	expiresAt     time.Time
}

// RevocationStore implements port.RevocationStore with an optional event-driven
// short-TTL local cache backed by Redis Pub/Sub invalidation. When Pub/Sub is
// disconnected or cacheTTL <= 0, every call bypasses the cache and queries Redis
// directly (strict fail-closed fallback).
type RevocationStore struct {
	client      goredis.UniversalClient
	keys        keybuilder.Builder
	timeout     time.Duration
	cacheTTL    time.Duration
	maxEntries  int
	pubsubReady atomic.Bool

	mu        sync.RWMutex
	jtiCache  map[string]jtiCacheEntry
	userCache map[string]userCacheEntry
}

func NewRevocationStore(client goredis.UniversalClient, keys keybuilder.Builder, timeout time.Duration) *RevocationStore {
	return &RevocationStore{
		client:    client,
		keys:      keys,
		timeout:   timeout,
		jtiCache:  make(map[string]jtiCacheEntry),
		userCache: make(map[string]userCacheEntry),
	}
}

// WithCache enables short-TTL local caching once Pub/Sub invalidation is healthy.
func (s *RevocationStore) WithCache(ttl time.Duration, maxEntries int) *RevocationStore {
	s.cacheTTL = ttl
	if maxEntries <= 0 {
		maxEntries = 16384
	}
	s.maxEntries = maxEntries
	return s
}

// SetPubSubReady toggles local caching based on Pub/Sub connectivity and flushes
// the cache on every state transition so no revocation missed while disconnected
// can survive in memory.
func (s *RevocationStore) SetPubSubReady(ready bool) {
	s.FlushCache()
	s.pubsubReady.Store(ready)
}

// FlushCache drops all locally cached revocation facts.
func (s *RevocationStore) FlushCache() {
	s.mu.Lock()
	s.jtiCache = make(map[string]jtiCacheEntry)
	s.userCache = make(map[string]userCacheEntry)
	s.mu.Unlock()
}

// ApplyRevocationEvent updates the local cache immediately when auth-service
// publishes a revocation event.
func (s *RevocationStore) ApplyRevocationEvent(eventType, jti, subject string, revokedBefore int64) {
	now := time.Now()
	s.mu.Lock()
	defer s.mu.Unlock()
	switch eventType {
	case "jti":
		if jti != "" {
			if len(s.jtiCache) >= s.maxEntries && s.maxEntries > 0 {
				s.jtiCache = make(map[string]jtiCacheEntry)
			}
			// Keep negative/denied decision longer than normal TTL; Redis TTL bounds lifetime.
			s.jtiCache[jti] = jtiCacheEntry{denied: true, expiresAt: now.Add(15 * time.Minute)}
		}
	case "user":
		if subject != "" {
			if len(s.userCache) >= s.maxEntries && s.maxEntries > 0 {
				s.userCache = make(map[string]userCacheEntry)
			}
			prev, ok := s.userCache[subject]
			if ok && prev.hasMarker && prev.revokedBefore > revokedBefore {
				revokedBefore = prev.revokedBefore
			}
			s.userCache[subject] = userCacheEntry{
				hasMarker:     true,
				revokedBefore: revokedBefore,
				expiresAt:     now.Add(15 * time.Minute),
			}
		}
	default:
		s.jtiCache = make(map[string]jtiCacheEntry)
		s.userCache = make(map[string]userCacheEntry)
	}
}

func (s *RevocationStore) cacheEnabled() bool {
	return s.cacheTTL > 0 && s.pubsubReady.Load()
}

// IsRevoked reads both revocation facts in one round trip (or serves from the
// event-driven short-TTL cache while Pub/Sub invalidation is connected). Any
// read failure — including a marker that is not a Unix timestamp — fails closed.
func (s *RevocationStore) IsRevoked(ctx context.Context, subject, jti string, issuedAt time.Time) (bool, error) {
	useCache := s.cacheEnabled()
	if useCache {
		now := time.Now()
		s.mu.RLock()
		je, jOk := s.jtiCache[jti]
		ue, uOk := s.userCache[subject]
		s.mu.RUnlock()

		jFresh := jOk && now.Before(je.expiresAt)
		uFresh := uOk && now.Before(ue.expiresAt)
		if jFresh && je.denied {
			return true, nil
		}
		if uFresh && ue.hasMarker && issuedAt.Unix() <= ue.revokedBefore {
			return true, nil
		}
		if jFresh && uFresh {
			return false, nil
		}
	}

	ctx, cancel := context.WithTimeout(ctx, s.timeout)
	defer cancel()

	pipe := s.client.Pipeline()
	denied := pipe.Exists(ctx, s.keys.Denylist(jti))
	marker := pipe.Get(ctx, s.keys.RevokedBefore(subject))
	if _, err := pipe.Exec(ctx); err != nil && !errors.Is(err, goredis.Nil) {
		return false, fmt.Errorf("%w: redis: %v", domain.ErrDependencyUnavailable, err)
	}

	isDenied := denied.Val() > 0

	var hasMarker bool
	var revokedBefore int64
	raw, err := marker.Result()
	if errors.Is(err, goredis.Nil) {
		hasMarker = false
	} else if err != nil {
		if isDenied {
			return true, nil
		}
		return false, fmt.Errorf("%w: redis: %v", domain.ErrDependencyUnavailable, err)
	} else {
		parsed, parseErr := strconv.ParseInt(raw, 10, 64)
		if parseErr != nil {
			return false, fmt.Errorf("%w: malformed revoked_before marker", domain.ErrDependencyUnavailable)
		}
		hasMarker = true
		revokedBefore = parsed
	}

	if useCache && s.pubsubReady.Load() {
		exp := time.Now().Add(s.cacheTTL)
		s.mu.Lock()
		if len(s.jtiCache) >= s.maxEntries && s.maxEntries > 0 {
			s.jtiCache = make(map[string]jtiCacheEntry)
		}
		if len(s.userCache) >= s.maxEntries && s.maxEntries > 0 {
			s.userCache = make(map[string]userCacheEntry)
		}
		// Never overwrite a newer Pub/Sub revocation with a stale clean read.
		if prev, ok := s.jtiCache[jti]; !ok || !prev.denied || isDenied {
			s.jtiCache[jti] = jtiCacheEntry{denied: isDenied, expiresAt: exp}
		}
		if prev, ok := s.userCache[subject]; !ok || !prev.hasMarker || (hasMarker && revokedBefore >= prev.revokedBefore) {
			s.userCache[subject] = userCacheEntry{hasMarker: hasMarker, revokedBefore: revokedBefore, expiresAt: exp}
		}
		s.mu.Unlock()
	}

	if isDenied {
		return true, nil
	}
	if !hasMarker {
		return false, nil
	}
	// Contract: reject when iat is not newer than the marker, so a token minted
	// in the same second as the revocation does not survive it.
	return issuedAt.Unix() <= revokedBefore, nil
}

// Ping checks Redis reachability for the readiness probe.
func (s *RevocationStore) Ping(ctx context.Context) error {
	ctx, cancel := context.WithTimeout(ctx, s.timeout)
	defer cancel()
	return s.client.Ping(ctx).Err()
}

// Invalidator receives JWKS invalidation signals.
type Invalidator interface {
	Invalidate(eventType, kid string)
}

type invalidationEvent struct {
	Type      string `json:"type"`
	Kid       string `json:"kid"`
	Timestamp string `json:"timestamp"`
}

type revocationInvalidationEvent struct {
	Type          string `json:"type"`
	JTI           string `json:"jti"`
	Subject       string `json:"sub"`
	RevokedBefore int64  `json:"revoked_before"`
}

var knownEventTypes = map[string]bool{"key_rotation": true, "key_retirement": true, "all": true}

// SubscribeJWKSInvalidation forwards messages from channel to target until ctx
// ends, reconnecting after a dropped subscription. A message without a known
// `type` is logged and ignored — it is never read as "clear the cache".
func SubscribeJWKSInvalidation(ctx context.Context, client goredis.UniversalClient, channel string, target Invalidator, logger *zap.Logger) {
	for ctx.Err() == nil {
		pubsub := client.Subscribe(ctx, channel)
		for msg := range pubsub.Channel() {
			var event invalidationEvent
			if err := json.Unmarshal([]byte(msg.Payload), &event); err != nil || !knownEventTypes[event.Type] {
				logger.Warn("ignoring malformed JWKS invalidation message", zap.String("channel", channel))
				continue
			}
			target.Invalidate(event.Type, event.Kid)
			logger.Info("JWKS cache invalidated", zap.String("type", event.Type), zap.String("kid", event.Kid))
		}
		_ = pubsub.Close()
		select {
		case <-ctx.Done():
		case <-time.After(time.Second):
			logger.Warn("JWKS invalidation subscription dropped, reconnecting")
		}
	}
}

// SubscribeRevocationInvalidation listens for auth-service revocation events and
// keeps store's local cache synchronized. While disconnected, the store stays in
// fail-closed direct-Redis mode; on every connect/disconnect, the cache is flushed.
func SubscribeRevocationInvalidation(ctx context.Context, client goredis.UniversalClient, channel string, store *RevocationStore, logger *zap.Logger) {
	if store == nil || store.cacheTTL <= 0 || channel == "" {
		return
	}
	for ctx.Err() == nil {
		pubsub := client.Subscribe(ctx, channel)
		if _, err := pubsub.Receive(ctx); err != nil {
			store.SetPubSubReady(false)
			_ = pubsub.Close()
			select {
			case <-ctx.Done():
				return
			case <-time.After(time.Second):
				logger.Warn("revocation invalidation subscribe failed, staying in direct Redis mode", zap.Error(err))
			}
			continue
		}
		store.SetPubSubReady(true)
		logger.Info("revocation cache active via Redis Pub/Sub", zap.String("channel", channel), zap.Duration("ttl", store.cacheTTL))
		for msg := range pubsub.Channel() {
			var event revocationInvalidationEvent
			if err := json.Unmarshal([]byte(msg.Payload), &event); err != nil || (event.Type != "jti" && event.Type != "user") {
				logger.Warn("malformed revocation invalidation message; flushing local cache", zap.String("channel", channel))
				store.FlushCache()
				continue
			}
			store.ApplyRevocationEvent(event.Type, event.JTI, event.Subject, event.RevokedBefore)
		}
		store.SetPubSubReady(false)
		_ = pubsub.Close()
		select {
		case <-ctx.Done():
		case <-time.After(time.Second):
			logger.Warn("revocation invalidation subscription dropped; falling back to direct Redis")
		}
	}
}
