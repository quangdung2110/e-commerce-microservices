// Package outbox publishes outbox rows to Kafka when outbox.publisher =
// poller, and exports the outbox gauges in either mode (09-data-model.md §8,
// 04-idempotency.md lớp D: the CloudEvents id was generated at INSERT, so a
// republish after a crash carries the same id).
package outbox

import (
	"context"
	"fmt"
	"time"

	"github.com/google/uuid"
	"go.uber.org/zap"

	"github.com/ecommerce/notification-service/internal/common/clock"
	"github.com/ecommerce/notification-service/internal/common/config"
	"github.com/ecommerce/notification-service/internal/domain/entity"
	"github.com/ecommerce/notification-service/internal/domain/port"
	"github.com/ecommerce/notification-service/internal/telemetry"
)

// PublisherPoller is the outbox.publisher value that enables publishing here;
// PublisherDebezium leaves publishing to CDC.
const (
	PublisherPoller   = "poller"
	PublisherDebezium = "debezium"
)

// errorBackoff paces retries after a failed publish/commit.
const (
	errorBackoff    = time.Second
	defaultLeaseTTL = 30 * time.Second
	confirmTimeout  = 5 * time.Second
)

// batchEventPublisher is an optional fast path implemented by Kafka producers
// that can publish a batch synchronously and report exact ACKed event IDs.
type batchEventPublisher interface {
	PublishBatch(ctx context.Context, topic string, events []entity.OutboxEvent) ([]uuid.UUID, error)
}

// Worker drains the outbox (poller mode) and refreshes the gauges.
type Worker struct {
	cfg             config.OutboxConfig
	topic           string
	owner           string
	metricsInterval time.Duration
	store           port.Store
	publisher       port.EventPublisher
	clock           clock.Clock
	metrics         *telemetry.Metrics
	log             *zap.Logger
}

// New wires the worker. topic is cfg.Kafka.Outcomes.Topic; metricsInterval is
// cfg.Jobs.MetricsInterval. publisher may be nil in debezium mode.
func New(cfg config.OutboxConfig, topic string, metricsInterval time.Duration, store port.Store, publisher port.EventPublisher, clk clock.Clock, m *telemetry.Metrics, log *zap.Logger) *Worker {
	if clk == nil {
		clk = clock.System{}
	}
	if log == nil {
		log = zap.NewNop()
	}
	if metricsInterval <= 0 {
		metricsInterval = 15 * time.Second
	}
	owner := "outbox-poller-" + uuid.NewString()
	return &Worker{
		cfg: cfg, topic: topic, owner: owner, metricsInterval: metricsInterval,
		store: store, publisher: publisher, clock: clk, metrics: m,
		log: log.With(zap.String("component", "outbox_worker"), zap.String("publisher", cfg.Publisher)),
	}
}

// PublishEnabled reports whether this process publishes outbox rows.
func (w *Worker) PublishEnabled() bool { return w.cfg.Publisher == PublisherPoller }

func (w *Worker) batch() int {
	if w.cfg.Batch <= 0 {
		return 100
	}
	return w.cfg.Batch
}

func (w *Worker) pollInterval() time.Duration {
	if w.cfg.PollInterval <= 0 {
		return 500 * time.Millisecond
	}
	return w.cfg.PollInterval
}

func (w *Worker) leaseTTL() time.Duration {
	if w.cfg.LeaseTTL <= 0 {
		return defaultLeaseTTL
	}
	return w.cfg.LeaseTTL
}

// Run loops until ctx is cancelled. In poller mode it publishes every
// poll_interval (immediately again after a full batch); in both modes it
// refreshes the gauges every metrics_interval. Returns ctx.Err().
func (w *Worker) Run(ctx context.Context) error {
	if w.PublishEnabled() && w.publisher == nil {
		return fmt.Errorf("outbox: publisher mode requires an EventPublisher")
	}
	w.log.Info("outbox worker started", zap.Bool("publishing", w.PublishEnabled()), zap.String("topic", w.topic))

	w.ExportStats(ctx)
	metricsTicker := time.NewTicker(w.metricsInterval)
	defer metricsTicker.Stop()

	var next <-chan time.Time
	if w.PublishEnabled() {
		next = time.After(0)
	}
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-metricsTicker.C:
			w.ExportStats(ctx)
		case <-next:
			n, err := w.PublishOnce(ctx)
			wait := w.pollInterval()
			switch {
			case err != nil:
				if ctx.Err() != nil {
					return ctx.Err()
				}
				w.log.Error("outbox publish batch failed; will retry", zap.Error(err))
				wait = errorBackoff
			case n >= w.batch():
				wait = 0
			}
			next = time.After(wait)
		}
	}
}

// PublishOnce executes a 3-phase crash-recoverable publish cycle without
// holding a PostgreSQL transaction across Kafka network I/O:
//  1. Claim a batch with a bounded lease in a short DB transaction.
//  2. Publish claimed rows to Kafka outside any DB transaction.
//  3. Mark ACKed rows published and release claims on any unpublished rows in
//     a second short DB transaction (preserving partial progress on mid-batch
//     failure). If the worker crashes before phase 3, expired leases are
//     reclaimed automatically and republished with the same CloudEvents id.
func (w *Worker) PublishOnce(ctx context.Context) (int, error) {
	var rows []entity.OutboxEvent
	err := w.store.WithinTx(ctx, func(ctx context.Context, tx port.Tx) error {
		claimed, err := tx.Outbox().ClaimUnpublished(ctx, w.owner, w.batch(), w.clock.Now(), w.leaseTTL())
		if err != nil {
			return err
		}
		rows = claimed
		return nil
	})
	if err != nil {
		return 0, err
	}
	if len(rows) == 0 {
		return 0, nil
	}

	var (
		publishedIDs []uuid.UUID
		pubErr       error
	)
	if bp, ok := w.publisher.(batchEventPublisher); ok {
		publishedIDs, pubErr = bp.PublishBatch(ctx, w.topic, rows)
	} else {
		publishedIDs = make([]uuid.UUID, 0, len(rows))
		for i := range rows {
			ev := &rows[i]
			if err := w.publisher.Publish(ctx, w.topic, ev.AggregateID, ev); err != nil {
				pubErr = fmt.Errorf("publish outbox %s (%s): %w", ev.ID, ev.Type, err)
				break
			}
			publishedIDs = append(publishedIDs, ev.ID)
		}
	}

	publishedSet := make(map[uuid.UUID]struct{}, len(publishedIDs))
	for _, id := range publishedIDs {
		publishedSet[id] = struct{}{}
	}
	releaseIDs := make([]uuid.UUID, 0, len(rows)-len(publishedIDs))
	for i := range rows {
		if _, ok := publishedSet[rows[i].ID]; !ok {
			releaseIDs = append(releaseIDs, rows[i].ID)
		}
	}

	confirmCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), confirmTimeout)
	defer cancel()
	confirmErr := w.store.WithinTx(confirmCtx, func(ctx context.Context, tx port.Tx) error {
		if len(publishedIDs) > 0 {
			if err := tx.Outbox().MarkPublished(ctx, publishedIDs, w.clock.Now()); err != nil {
				return err
			}
		}
		if len(releaseIDs) > 0 {
			if err := tx.Outbox().ReleaseClaim(ctx, w.owner, releaseIDs); err != nil {
				return err
			}
		}
		return nil
	})
	if confirmErr != nil {
		if pubErr != nil {
			return 0, fmt.Errorf("%w (confirm failed: %v)", pubErr, confirmErr)
		}
		return 0, confirmErr
	}
	if len(publishedIDs) > 0 {
		w.log.Debug("outbox rows published", zap.Int("count", len(publishedIDs)))
	}
	if pubErr != nil {
		return len(publishedIDs), pubErr
	}
	return len(publishedIDs), nil
}

// ExportStats refreshes outbox_unpublished_count and outbox_oldest_age_seconds.
func (w *Worker) ExportStats(ctx context.Context) {
	if w.metrics == nil || ctx.Err() != nil {
		return
	}
	count, oldest, err := w.store.Outbox().Stats(ctx, w.clock.Now())
	if err != nil {
		w.log.Debug("outbox stats query failed", zap.Error(err))
		return
	}
	w.metrics.OutboxUnpublished.Set(float64(count))
	w.metrics.OutboxOldestAge.Set(oldest.Seconds())
}
