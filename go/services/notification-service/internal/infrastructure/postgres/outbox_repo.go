package postgres

import (
	"bytes"
	"context"
	"encoding/json"
	"slices"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"github.com/ecommerce/notification-service/internal/domain/entity"
	"github.com/ecommerce/notification-service/internal/domain/port"
)

var _ port.OutboxRepository = (*OutboxRepository)(nil)

// OutboxRepository is the Debezium-compatible outbox (09-data-model.md §8).
// Insert is always called inside the transaction that changes the delivery
// state so the CloudEvents id is committed exactly once (04-idempotency.md
// lớp D).
type OutboxRepository struct {
	q querier
}

const outboxColumns = `id, aggregatetype, aggregateid, type, payload, created_at, published_at`

func (r *OutboxRepository) Insert(ctx context.Context, ev *entity.OutboxEvent) error {
	const query = `
		INSERT INTO outbox (` + outboxColumns + `)
		VALUES ($1, $2, $3, $4, $5, COALESCE($6::timestamptz, now()), $7)`
	var createdAt *time.Time
	if !ev.CreatedAt.IsZero() {
		createdAt = &ev.CreatedAt
	}
	_, err := r.q.Exec(ctx, query, ev.ID, ev.AggregateType, ev.AggregateID, ev.Type,
		[]byte(ev.Payload), createdAt, ev.PublishedAt)
	return mapError(err)
}

// FetchUnpublished locks rows for the poller (outbox.publisher = poller). It
// is meant to run inside WithinTx: the locks are what keep two poller
// replicas from publishing the same row.
func (r *OutboxRepository) FetchUnpublished(ctx context.Context, limit int) ([]entity.OutboxEvent, error) {
	if limit <= 0 {
		limit = 100
	}
	rows, err := r.q.Query(ctx, `
		SELECT `+outboxColumns+`
		FROM   outbox
		WHERE  published_at IS NULL
		ORDER  BY created_at
		LIMIT  $1
		FOR UPDATE SKIP LOCKED`, limit)
	if err != nil {
		return nil, mapError(err)
	}
	return collect(rows, scanOutbox)
}

func (r *OutboxRepository) ClaimUnpublished(ctx context.Context, owner string, limit int, now time.Time, leaseTTL time.Duration) ([]entity.OutboxEvent, error) {
	if limit <= 0 {
		limit = 100
	}
	if leaseTTL <= 0 {
		leaseTTL = 30 * time.Second
	}
	until := now.Add(leaseTTL)
	rows, err := r.q.Query(ctx, `
		WITH candidates AS (
			SELECT o.id
			FROM   outbox o
			WHERE  o.published_at IS NULL
			  AND  (o.claimed_until IS NULL OR o.claimed_until <= $2)
			  AND  NOT EXISTS (
					SELECT 1
					FROM   outbox active
					WHERE  active.aggregateid = o.aggregateid
					  AND  active.published_at IS NULL
					  AND  active.claimed_until > $2
			  )
			ORDER  BY o.created_at, o.id
			LIMIT  $1
			FOR UPDATE SKIP LOCKED
		)
		UPDATE outbox o
		SET    claimed_by = $3,
		       claimed_until = $4
		FROM   candidates c
		WHERE  o.id = c.id
		RETURNING o.id, o.aggregatetype, o.aggregateid, o.type, o.payload, o.created_at, o.published_at`,
		limit, now, owner, until)
	if err != nil {
		return nil, mapError(err)
	}
	events, err := collect(rows, scanOutbox)
	if err != nil {
		return nil, err
	}
	// UPDATE ... FROM ... RETURNING does not guarantee candidate order; sort
	// chronologically so per-aggregate ordering is preserved during publish.
	slices.SortFunc(events, func(a, b entity.OutboxEvent) int {
		if a.CreatedAt.Before(b.CreatedAt) {
			return -1
		}
		if a.CreatedAt.After(b.CreatedAt) {
			return 1
		}
		return bytes.Compare(a.ID[:], b.ID[:])
	})
	return events, nil
}

func (r *OutboxRepository) ReleaseClaim(ctx context.Context, owner string, ids []uuid.UUID) error {
	if len(ids) == 0 {
		return nil
	}
	_, err := r.q.Exec(ctx, `
		UPDATE outbox
		SET    claimed_by = NULL,
		       claimed_until = NULL
		WHERE  id = ANY($1)
		  AND  published_at IS NULL
		  AND  claimed_by = $2`, ids, owner)
	return mapError(err)
}

func (r *OutboxRepository) MarkPublished(ctx context.Context, ids []uuid.UUID, at time.Time) error {
	if len(ids) == 0 {
		return nil
	}
	_, err := r.q.Exec(ctx, `
		UPDATE outbox
		SET    published_at = $2,
		       claimed_by = NULL,
		       claimed_until = NULL
		WHERE  id = ANY($1)
		  AND  published_at IS NULL`, ids, at)
	return mapError(err)
}

func (r *OutboxRepository) PurgePublished(ctx context.Context, before time.Time, limit int) (int64, error) {
	if limit <= 0 {
		limit = 10000
	}
	tag, err := r.q.Exec(ctx, `
		DELETE FROM outbox WHERE id IN (
			SELECT id FROM outbox WHERE published_at IS NOT NULL AND published_at < $1 LIMIT $2)`, before, limit)
	if err != nil {
		return 0, mapError(err)
	}
	return tag.RowsAffected(), nil
}

// Stats feeds outbox_unpublished_count / outbox_oldest_age_seconds.
func (r *OutboxRepository) Stats(ctx context.Context, now time.Time) (int64, time.Duration, error) {
	var (
		count  int64
		oldest *time.Time
	)
	err := r.q.QueryRow(ctx, `SELECT count(*), min(created_at) FROM outbox WHERE published_at IS NULL`).Scan(&count, &oldest)
	if err != nil {
		return 0, 0, mapError(err)
	}
	if oldest == nil {
		return count, 0, nil
	}
	return count, now.Sub(*oldest), nil
}

func scanOutbox(rows pgx.Rows) (entity.OutboxEvent, error) {
	var (
		ev      entity.OutboxEvent
		payload []byte
	)
	err := rows.Scan(&ev.ID, &ev.AggregateType, &ev.AggregateID, &ev.Type, &payload, &ev.CreatedAt, &ev.PublishedAt)
	if err != nil {
		return ev, err
	}
	ev.Payload = json.RawMessage(payload)
	return ev, nil
}
