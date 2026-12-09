package middleware

import (
	"sync"
	"time"

	"github.com/gin-gonic/gin"

	"github.com/ecommerce/user-service/internal/api/httpx"
	apperr "github.com/ecommerce/user-service/internal/common/errors"
	"github.com/ecommerce/user-service/internal/domain/port"
)

// RateLimitByIdentity applies one fixed-window rule keyed by the authenticated
// caller, which is the right subject here: every route of this API belongs to
// one owner, and a shared egress IP would otherwise let one noisy client spend
// everybody's budget.
//
// It fails closed: when Redis cannot answer, the request is rejected rather
// than let through unlimited.
func RateLimitByIdentity(limiter port.RateLimiter, scope string, rule port.RateLimitRule) gin.HandlerFunc {
	if !rule.Enabled() {
		return func(c *gin.Context) { c.Next() }
	}

	return func(c *gin.Context) {
		identity, ok := IdentityFrom(c)
		if !ok {
			httpx.WriteProblem(c, apperr.ErrUnauthorized)
			return
		}

		result, err := limiter.Allow(c.Request.Context(), scope, identity.UserID.String(), rule)
		if err != nil {
			httpx.WriteProblem(c, err)
			return
		}
		if !result.Allowed {
			httpx.WriteProblem(c, apperr.ErrRateLimited.WithRetryAfter(result.RetryAfter))
			return
		}
		c.Next()
	}
}

type localWindow struct {
	count   int
	resetAt time.Time
}

const internalLimiterShards = 32

type localWindowShard struct {
	mu      sync.Mutex
	entries map[string]*localWindow
}

type localFixedWindowLimiter struct {
	shards [internalLimiterShards]localWindowShard
}

func newLocalFixedWindowLimiter() *localFixedWindowLimiter {
	l := &localFixedWindowLimiter{}
	for i := range l.shards {
		l.shards[i].entries = make(map[string]*localWindow)
	}
	return l
}

func (l *localFixedWindowLimiter) allow(subject string, rule port.RateLimitRule) (bool, time.Duration) {
	var h uint32 = 2166136261
	for i := 0; i < len(subject); i++ {
		h ^= uint32(subject[i])
		h *= 16777619
	}
	shard := &l.shards[h&(internalLimiterShards-1)]
	now := time.Now()
	shard.mu.Lock()
	defer shard.mu.Unlock()

	if len(shard.entries) > 2048 {
		for k, v := range shard.entries {
			if !now.Before(v.resetAt) {
				delete(shard.entries, k)
			}
		}
	}
	entry, ok := shard.entries[subject]
	if !ok || !now.Before(entry.resetAt) {
		shard.entries[subject] = &localWindow{count: 1, resetAt: now.Add(rule.Window)}
		return true, 0
	}
	if entry.count >= rule.Limit {
		retryAfter := entry.resetAt.Sub(now)
		if retryAfter < time.Second {
			retryAfter = time.Second
		}
		return false, retryAfter
	}
	entry.count++
	return true, 0
}

// RateLimitByServiceUser applies a rule to one (calling service, user) pair on
// the internal listener using a sharded in-memory fixed window (eliminating a
// fail-closed Redis Lua RTT from the internal Checkout Preview hot path while
// preserving per-(caller, user) abuse protection).
func RateLimitByServiceUser(_ port.RateLimiter, _ string, userParam string, rule port.RateLimitRule) gin.HandlerFunc {
	if !rule.Enabled() {
		return func(c *gin.Context) { c.Next() }
	}
	local := newLocalFixedWindowLimiter()

	return func(c *gin.Context) {
		caller, ok := ServiceIdentityFrom(c)
		if !ok {
			httpx.WriteProblem(c, apperr.ErrUnauthorized)
			return
		}

		subject := caller + ":" + c.Param(userParam)
		allowed, retryAfter := local.allow(subject, rule)
		if !allowed {
			httpx.WriteProblem(c, apperr.ErrRateLimited.WithRetryAfter(retryAfter))
			return
		}
		c.Next()
	}
}
