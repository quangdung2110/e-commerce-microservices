package redis

import (
	"context"
	"encoding/json"
	"strconv"
	"time"

	"github.com/google/uuid"
	"github.com/redis/go-redis/v9"

	"github.com/ecommerce/auth-service/internal/common/keybuilder"
	"github.com/ecommerce/auth-service/internal/domain/port"
)

var _ port.RevocationStore = (*RevocationStore)(nil)

type revocationEvent struct {
	Type          string `json:"type"`
	JTI           string `json:"jti,omitempty"`
	Subject       string `json:"sub,omitempty"`
	RevokedBefore int64  `json:"revoked_before,omitempty"`
}

// RevocationStore writes the two signals gateway-auth reads on every protected
// request. Auth owns the write side of the auth:revocation namespace; the
// gateway has read-only access to it.
type RevocationStore struct {
	store
}

// NewRevocationStore wires the revocation adapter.
func NewRevocationStore(client *redis.Client, keys *keybuilder.Builder) *RevocationStore {
	return &RevocationStore{store{client: client, keys: keys}}
}

// DenyAccessToken blocks one access token by its jti. The TTL must not outlive
// the token itself, so the caller passes the maximum access-token lifetime.
// Publishes an invalidation hint in the same Redis pipeline so gateway-auth
// short-TTL caches evict immediately.
func (s *RevocationStore) DenyAccessToken(ctx context.Context, jti string, ttl time.Duration) error {
	if ttl <= 0 {
		return nil
	}
	payload, _ := json.Marshal(revocationEvent{Type: "jti", JTI: jti})
	pipe := s.client.Pipeline()
	setCmd := pipe.Set(ctx, s.keys.Denylist(jti), "1", ttl)
	pipe.Publish(ctx, s.keys.RevocationChannel(), string(payload))
	_, _ = pipe.Exec(ctx)
	return mapError(setCmd.Err())
}

// RevokeIssuedBefore stores the user-wide revocation marker as Unix seconds in
// UTC. gateway-auth rejects any JWT whose iat is not newer than this value, so
// every token issued up to now stops working immediately.
func (s *RevocationStore) RevokeIssuedBefore(ctx context.Context, accountID uuid.UUID, issuedBefore time.Time, ttl time.Duration) error {
	if ttl <= 0 {
		return nil
	}
	unix := issuedBefore.UTC().Unix()
	value := strconv.FormatInt(unix, 10)
	payload, _ := json.Marshal(revocationEvent{Type: "user", Subject: accountID.String(), RevokedBefore: unix})
	pipe := s.client.Pipeline()
	setCmd := pipe.Set(ctx, s.keys.RevokedBefore(accountID.String()), value, ttl)
	pipe.Publish(ctx, s.keys.RevocationChannel(), string(payload))
	_, _ = pipe.Exec(ctx)
	return mapError(setCmd.Err())
}
