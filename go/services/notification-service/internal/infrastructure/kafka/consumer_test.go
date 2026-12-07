package kafka

import (
	"context"
	"errors"
	"fmt"
	"testing"
	"time"

	"github.com/IBM/sarama"
	"github.com/prometheus/client_golang/prometheus"
	dto "github.com/prometheus/client_model/go"
	"github.com/stretchr/testify/require"
	"go.uber.org/zap"

	"github.com/ecommerce/notification-service/internal/common/config"
	apperr "github.com/ecommerce/notification-service/internal/common/errors"
	"github.com/ecommerce/notification-service/internal/infrastructure/cloudevents"
	"github.com/ecommerce/notification-service/internal/telemetry"
)

func TestFailureAction(t *testing.T) {
	boom := errors.New("pg down")
	cases := []struct {
		name    string
		err     error
		attempt int
		max     int
		ctxErr  error
		want    Action
		reason  string
	}{
		{"session ending → abort", boom, 1, 5, context.Canceled, ActionAbort, ""},
		{"invalid envelope → DLQ at once", fmt.Errorf("wrap: %w", cloudevents.ErrInvalidEnvelope), 1, 5, nil, ActionDeadLetter, ReasonInvalidEnvelope},
		{"permanent → DLQ with its code", apperr.NewPermanent("invalid_payload", boom), 1, 5, nil, ActionDeadLetter, "invalid_payload"},
		{"infra error first attempt → retry", boom, 1, 5, nil, ActionRetry, ""},
		{"infra error attempt 4 of 5 → retry", boom, 4, 5, nil, ActionRetry, ""},
		{"infra error attempt 5 of 5 → DLQ", boom, 5, 5, nil, ActionDeadLetter, ReasonMaxAttempts},
		{"retryable classified error still capped", apperr.NewRetryable(boom), 5, 5, nil, ActionDeadLetter, ReasonMaxAttempts},
		{"max attempts 0 means one attempt", boom, 1, 0, nil, ActionDeadLetter, ReasonMaxAttempts},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got, reason := FailureAction(tc.err, tc.attempt, tc.max, tc.ctxErr)
			if got != tc.want || reason != tc.reason {
				t.Fatalf("got %v/%q want %v/%q", got, reason, tc.want, tc.reason)
			}
		})
	}
}

func TestBackoff(t *testing.T) {
	min, max := 200*time.Millisecond, 5*time.Second
	if got := Backoff(1, min, max); got != 200*time.Millisecond {
		t.Fatalf("attempt 1 = %v", got)
	}
	if got := Backoff(3, min, max); got != 800*time.Millisecond {
		t.Fatalf("attempt 3 = %v", got)
	}
	if got := Backoff(10, min, max); got != max {
		t.Fatalf("attempt 10 = %v", got)
	}
	if got := Backoff(1, 0, 0); got != 200*time.Millisecond {
		t.Fatalf("default min = %v", got)
	}
}

func TestCopyHeaders(t *testing.T) {
	msg := &sarama.ConsumerMessage{Headers: []*sarama.RecordHeader{
		{Key: []byte("ce_id"), Value: []byte("1")}, nil, {Key: []byte("traceparent"), Value: []byte("00-a-b-01")},
	}}
	h := CopyHeaders(msg)
	if len(h) != 2 || h["ce_id"] != "1" || h["traceparent"] != "00-a-b-01" {
		t.Fatalf("headers %v", h)
	}
}

// fakeDLQ records dead letters.
type fakeDLQ struct {
	topic     string
	headers   map[string]string
	reason    string
	calls     int
	failure   error
	onPublish func()
}

func (f *fakeDLQ) PublishDeadLetter(_ context.Context, topic string, _, _ []byte, headers map[string]string, reason string) error {
	f.calls++
	f.topic, f.headers, f.reason = topic, headers, reason
	if f.onPublish != nil {
		f.onPublish()
	}
	return f.failure
}

type recordingSession struct {
	sarama.ConsumerGroupSession
	ctx    context.Context
	marked []int64
}

func (s *recordingSession) Context() context.Context { return s.ctx }
func (s *recordingSession) MarkMessage(message *sarama.ConsumerMessage, _ string) {
	s.marked = append(s.marked, message.Offset)
}

type recordClaim struct {
	sarama.ConsumerGroupClaim
	records <-chan *sarama.ConsumerMessage
}

func (c recordClaim) Messages() <-chan *sarama.ConsumerMessage { return c.records }
func (c recordClaim) HighWaterMarkOffset() int64               { return 23 }

func claimFor(messages ...*sarama.ConsumerMessage) recordClaim {
	ch := make(chan *sarama.ConsumerMessage, len(messages))
	for _, message := range messages {
		ch <- message
	}
	close(ch)
	return recordClaim{records: ch}
}

func TestDLQFailureKeepsSourceOffsetForNextSession(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	dlq := &fakeDLQ{failure: errors.New("broker did not acknowledge DLQ"), onPublish: cancel}
	metrics := telemetry.New()
	first := &sarama.ConsumerMessage{Topic: srcCfg().Topic, Offset: 20, Partition: 1}
	poison := &sarama.ConsumerMessage{Topic: srcCfg().Topic, Offset: 21, Partition: 1}
	later := &sarama.ConsumerMessage{Topic: srcCfg().Topic, Offset: 22, Partition: 1}
	var handled []int64
	h := &groupHandler{src: srcCfg(), dlq: dlq, maxAttempts: 1, metrics: metrics, logger: nopLogger(),
		handle: func(_ context.Context, msg *sarama.ConsumerMessage) error {
			handled = append(handled, msg.Offset)
			if msg.Offset == poison.Offset {
				return cloudevents.ErrInvalidEnvelope
			}
			return nil
		}}
	counterValue := func(counter prometheus.Counter) float64 {
		var value dto.Metric
		require.NoError(t, counter.Write(&value))
		return value.GetCounter().GetValue()
	}

	session := &recordingSession{ctx: ctx}
	require.NoError(t, h.ConsumeClaim(session, claimFor(first, poison, later)))
	require.Equal(t, []int64{first.Offset}, session.marked)
	require.Equal(t, []int64{first.Offset, poison.Offset}, handled)
	require.Equal(t, float64(0), counterValue(metrics.DeadLetterTotal.WithLabelValues(first.Topic, ReasonInvalidEnvelope)))

	dlq.failure, dlq.onPublish = nil, nil
	session = &recordingSession{ctx: context.Background()}
	require.NoError(t, h.ConsumeClaim(session, claimFor(poison, later)))
	require.Equal(t, []int64{poison.Offset, later.Offset}, session.marked)
	require.Equal(t, []int64{first.Offset, poison.Offset, poison.Offset, later.Offset}, handled)
	require.Equal(t, "1", dlq.headers[HeaderDLQPartition])
	require.Equal(t, "21", dlq.headers[HeaderDLQOffset])
	require.Equal(t, float64(2), counterValue(metrics.KafkaDLQPublishTotal.WithLabelValues(first.Topic, "attempted")))
	require.Equal(t, float64(1), counterValue(metrics.KafkaDLQPublishTotal.WithLabelValues(first.Topic, "failed")))
	require.Equal(t, float64(1), counterValue(metrics.KafkaDLQPublishTotal.WithLabelValues(first.Topic, "acknowledged")))
	require.Equal(t, float64(1), counterValue(metrics.DeadLetterTotal.WithLabelValues(first.Topic, ReasonInvalidEnvelope)))

	headers := []*sarama.RecordHeader{
		{Key: []byte(HeaderDLQTopic), Value: []byte(later.Topic)},
		{Key: []byte(HeaderDLQGroup), Value: []byte("another-group")},
	}
	later.Headers = headers
	require.NoError(t, h.processWithRetry(context.Background(), later))
	headers[1].Value = []byte(h.src.Group)
	require.NoError(t, h.processWithRetry(context.Background(), later))
	poison.Headers = headers
	require.NoError(t, h.processWithRetry(context.Background(), poison))
	require.Equal(t, float64(1), counterValue(metrics.KafkaDLQRedriveTotal.WithLabelValues(later.Topic)))
}

func TestProcessWithRetry(t *testing.T) {
	msg := &sarama.ConsumerMessage{Topic: "t.src", Partition: 1, Offset: 7, Headers: []*sarama.RecordHeader{{Key: []byte("ce_id"), Value: []byte("x")}}}

	t.Run("retries then succeeds, no DLQ", func(t *testing.T) {
		dlq := &fakeDLQ{}
		calls := 0
		h := &groupHandler{src: srcCfg(), dlq: dlq, maxAttempts: 3, minBackoff: time.Millisecond, maxBackoff: time.Millisecond,
			handle: func(context.Context, *sarama.ConsumerMessage) error {
				calls++
				if calls < 3 {
					return errors.New("transient")
				}
				return nil
			}}
		h.logger = nopLogger()
		if err := h.processWithRetry(context.Background(), msg); err != nil {
			t.Fatal(err)
		}
		if calls != 3 || dlq.calls != 0 {
			t.Fatalf("calls=%d dlq=%d", calls, dlq.calls)
		}
	})
	t.Run("exhausted → DLQ with headers copied and reason", func(t *testing.T) {
		dlq := &fakeDLQ{}
		h := &groupHandler{src: srcCfg(), dlq: dlq, maxAttempts: 2, minBackoff: time.Millisecond, maxBackoff: time.Millisecond,
			handle: func(context.Context, *sarama.ConsumerMessage) error { return errors.New("pg down") }}
		h.logger = nopLogger()
		if err := h.processWithRetry(context.Background(), msg); err != nil {
			t.Fatal(err)
		}
		if dlq.calls != 1 || dlq.topic != "t.src.dlq" || dlq.reason != ReasonMaxAttempts || dlq.headers["ce_id"] != "x" || dlq.headers[HeaderDLQTopic] != "t.src" || dlq.headers[HeaderDLQGroup] != srcCfg().Group {
			t.Fatalf("dlq %+v", dlq)
		}
	})
	t.Run("invalid envelope → DLQ on first attempt", func(t *testing.T) {
		dlq := &fakeDLQ{}
		calls := 0
		h := &groupHandler{src: srcCfg(), dlq: dlq, maxAttempts: 5,
			handle: func(context.Context, *sarama.ConsumerMessage) error {
				calls++
				return fmt.Errorf("%w: bad", cloudevents.ErrInvalidEnvelope)
			}}
		h.logger = nopLogger()
		_ = h.processWithRetry(context.Background(), msg)
		if calls != 1 || dlq.reason != ReasonInvalidEnvelope {
			t.Fatalf("calls=%d reason=%s", calls, dlq.reason)
		}
	})
	t.Run("cancelled session → abort without DLQ", func(t *testing.T) {
		dlq := &fakeDLQ{}
		ctx, cancel := context.WithCancel(context.Background())
		cancel()
		h := &groupHandler{src: srcCfg(), dlq: dlq, maxAttempts: 5,
			handle: func(context.Context, *sarama.ConsumerMessage) error { return errors.New("x") }}
		h.logger = nopLogger()
		if err := h.processWithRetry(ctx, msg); err == nil {
			t.Fatal("expected abort error")
		}
		if dlq.calls != 0 {
			t.Fatal("must not dead-letter on shutdown")
		}
	})
}

func srcCfg() config.KafkaSourceConfig {
	return config.KafkaSourceConfig{Enabled: true, Topic: "t.src", Group: "g", DLQ: "t.src.dlq"}
}

func nopLogger() *zap.Logger { return zap.NewNop() }
