package orderpaid

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"testing"
	"time"

	"github.com/IBM/sarama"
	"github.com/alicebob/miniredis/v2"
	"github.com/google/uuid"
	"github.com/redis/go-redis/v9"
	"go.uber.org/zap"

	"cart-service/internal/domain"
	"cart-service/internal/domain/port"
	"cart-service/internal/infrastructure/cartredis"
	"cart-service/internal/infrastructure/observability"
	"cart-service/internal/service"
)

type recordingStore struct {
	calls []port.RemoveCommand
	err   error
}

func (s *recordingStore) LoadItems(context.Context, domain.Identity) ([]domain.Item, error) {
	return nil, nil
}

func (s *recordingStore) Upsert(context.Context, port.UpsertCommand) (port.UpsertResult, error) {
	return port.UpsertResult{}, nil
}

func (s *recordingStore) Remove(_ context.Context, cmd port.RemoveCommand) (port.RemoveResult, error) {
	s.calls = append(s.calls, cmd)
	if s.err != nil {
		return port.RemoveResult{}, s.err
	}
	return port.RemoveResult{DeletedCount: len(cmd.SkuIDs)}, nil
}

func (s *recordingStore) MarkAbandoned(context.Context, port.MarkAbandonedCommand) (port.MarkAbandonedResult, error) {
	return port.MarkAbandonedResult{}, nil
}

func (s *recordingStore) PurgeCart(context.Context, domain.Identity) (port.PurgeResult, error) {
	return port.PurgeResult{}, nil
}

func (s *recordingStore) DueCarts(context.Context, int, time.Time, int) ([]port.DueCart, error) {
	return nil, nil
}

func (s *recordingStore) DropIndexMember(context.Context, int, string) error { return nil }
func (s *recordingStore) Ping(context.Context) error                         { return nil }

type nopCatalog struct{}

func (nopCatalog) GetSku(context.Context, string) (domain.ProductSnapshot, error) {
	return domain.ProductSnapshot{}, nil
}

func (nopCatalog) GetBatchSkus(context.Context, []string) (map[string]domain.ProductSnapshot, error) {
	return nil, nil
}

func (nopCatalog) Ready(context.Context) error { return nil }

func newTestHandler(store port.CartStore) *Handler {
	cartService := service.New(store, nopCatalog{}, service.Config{ProductValidationTTL: time.Minute})
	return NewHandler(cartService, observability.NewMetrics(), zap.NewNop())
}

func message(body string) *sarama.ConsumerMessage {
	return &sarama.ConsumerMessage{Topic: "t.order.events", Value: []byte(body)}
}

// The envelope is the one Order Service documents for t.order.events.
const orderPaidEvent = `{
  "specversion": "1.0",
  "id": "123e4567-e89b-12d3-a456-426614174001",
  "type": "com.ecommerce.order.paid.v1",
  "source": "/services/order",
  "subject": "orders/10001",
  "time": "2026-02-28T10:05:00Z",
  "datacontenttype": "application/json",
  "dataschema": "/contracts/events/order/v1/schemas/order-paid.schema.json",
  "sequence": 1,
  "data": {
    "order_id": "10001",
    "user_id": "550e8400-e29b-41d4-a716-446655440000",
    "sku_ids": ["sku-001", "sku-002"],
    "cart_line_revisions": {"sku-001": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "sku-002": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"}
  }
}`

func TestHandlerClearsPurchasedSkus(t *testing.T) {
	store := &recordingStore{}

	if err := newTestHandler(store).Handle(context.Background(), message(orderPaidEvent)); err != nil {
		t.Fatalf("Handle: %v", err)
	}

	if len(store.calls) != 1 {
		t.Fatalf("store was called %d times, want 1", len(store.calls))
	}
	cmd := store.calls[0]
	if len(cmd.SkuIDs) != 2 {
		t.Fatalf("sku ids = %v", cmd.SkuIDs)
	}
	if cmd.TouchActivity {
		t.Fatal("order cleanup must not count as user activity")
	}
	if cmd.IdempotencyKey != "" {
		t.Fatalf("idempotency key = %q, want empty", cmd.IdempotencyKey)
	}
	if len(cmd.CheckoutRevisions) != 2 || cmd.CheckoutRevisions["sku-001"] != "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" {
		t.Fatalf("unexpected checkout revisions: %v", cmd.CheckoutRevisions)
	}

	// Cart derives the cart from user_id; it never reads a cart_id from the
	// event, so the routing rule lives in exactly one place.
	expected, err := domain.NewIdentity("550e8400-e29b-41d4-a716-446655440000")
	if err != nil {
		t.Fatalf("NewIdentity: %v", err)
	}
	if cmd.Identity.CartID != expected.CartID || cmd.Identity.Bucket != expected.Bucket {
		t.Fatalf("identity = %+v, want %+v", cmd.Identity, expected)
	}
}

// t.order.events carries both registered Order facts. Cart only acts on the
// paid milestone and must leave ORDER_COMPLETED alone.
func TestHandlerIgnoresOtherOrderEvents(t *testing.T) {
	store := &recordingStore{}
	body := `{"specversion":"1.0","type":"com.ecommerce.order.completed.v1","data":{}}`

	if err := newTestHandler(store).Handle(context.Background(), message(body)); err != nil {
		t.Fatalf("Handle: %v", err)
	}
	if len(store.calls) != 0 {
		t.Fatal("cart was modified by a non-ORDER_PAID event")
	}
}

// A message Cart cannot parse will never parse. Committing past it is the only
// way forward; blocking the partition forever is not.
func TestHandlerSkipsUnparseableMessages(t *testing.T) {
	store := &recordingStore{}

	if err := newTestHandler(store).Handle(context.Background(), message("{not json")); err != nil {
		t.Fatalf("an unparseable message must not block the partition: %v", err)
	}
	if len(store.calls) != 0 {
		t.Fatal("cart was modified by an unparseable message")
	}
}

func TestHandlerSkipsIncompletePayloads(t *testing.T) {
	store := &recordingStore{}
	cases := []string{
		`{"specversion":"1.0","id":"1","type":"com.ecommerce.order.paid.v1","source":"/services/order","subject":"orders/1","data":{"order_id":"1","user_id":"","sku_ids":["s"]}}`,
		`{"specversion":"1.0","id":"1","type":"com.ecommerce.order.paid.v1","source":"/services/order","subject":"orders/1","data":{"order_id":"1","user_id":"u","sku_ids":[]}}`,
		`{"specversion":"1.0","id":"1","type":"com.ecommerce.order.paid.v1","source":"/services/order","subject":"orders/01","data":{"order_id":"01","user_id":"u","sku_ids":["s"]}}`,
	}

	for _, body := range cases {
		if err := newTestHandler(store).Handle(context.Background(), message(body)); err != nil {
			t.Fatalf("Handle: %v", err)
		}
	}
	if len(store.calls) != 0 {
		t.Fatalf("cart was modified by an incomplete payload: %+v", store.calls)
	}
}

// A Redis outage must leave the offset uncommitted, so the cleanup replays
// rather than being silently skipped.
func TestHandlerReturnsAnErrorWhenTheStoreFails(t *testing.T) {
	store := &recordingStore{err: errors.New("redis is unavailable")}

	err := newTestHandler(store).Handle(context.Background(), message(orderPaidEvent))
	if err == nil {
		t.Fatal("a store failure must surface so the offset is not committed")
	}
}

func TestHandlerDeduplicatesSkuIDs(t *testing.T) {
	store := &recordingStore{}
	body := `{"specversion":"1.0","id":"123e4567-e89b-12d3-a456-426614174001","type":"com.ecommerce.order.paid.v1","source":"/services/order","subject":"orders/1","time":"2026-02-28T10:05:00Z","datacontenttype":"application/json","dataschema":"/contracts/events/order/v1/schemas/order-paid.schema.json","sequence":1,"data":{"order_id":"1","user_id":"550e8400-e29b-41d4-a716-446655440000","sku_ids":["a","a","","b"],"cart_line_revisions":{"a":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","b":"invalid","unbought":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"}}}`

	if err := newTestHandler(store).Handle(context.Background(), message(body)); err != nil {
		t.Fatalf("Handle: %v", err)
	}

	got := store.calls[0].SkuIDs
	if len(got) != 2 || got[0] != "a" || got[1] != "b" {
		t.Fatalf("sku ids = %v, want [a b]", got)
	}
	if got := store.calls[0].CheckoutRevisions; len(got) != 1 || got["a"] == "" {
		t.Fatalf("revisions must name a purchased SKU and be valid: %v", got)
	}
}

func TestHandlerSkipsHistoricalEventWithNoCheckoutRevision(t *testing.T) {
	store := &recordingStore{}
	var event envelope
	if err := json.Unmarshal([]byte(orderPaidEvent), &event); err != nil {
		t.Fatal(err)
	}
	event.Data.CartLineRevisions = nil
	body, err := json.Marshal(event)
	if err != nil {
		t.Fatal(err)
	}
	if err := newTestHandler(store).Handle(context.Background(), message(string(body))); err != nil {
		t.Fatal(err)
	}
	if len(store.calls) != 0 {
		t.Fatal("historical payment must leave unverified cart lines intact")
	}
}

func TestHandlerRedeliveryKeepsAReaddedLine(t *testing.T) {
	ctx := context.Background()
	addr := os.Getenv("CART_TEST_REDIS_ADDR")
	if addr == "" {
		addr = miniredis.RunT(t).Addr()
	}
	client := redis.NewClient(&redis.Options{Addr: addr, DB: 1})
	t.Cleanup(func() { _ = client.Close() })
	store := cartredis.NewStore(client, cartredis.Options{
		AbandonedAfter: time.Hour, ActiveTTL: 2 * time.Hour, IdempotencyTTL: time.Hour,
	})
	handler := newTestHandler(store)

	var event envelope
	if err := json.Unmarshal([]byte(orderPaidEvent), &event); err != nil {
		t.Fatal(err)
	}
	event.Data.UserID = uuid.NewString()
	identity, err := domain.NewIdentity(event.Data.UserID)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if _, err := store.PurgeCart(ctx, identity); err != nil {
			t.Error(err)
		}
	})
	skuID := event.Data.SkuIDs[0]
	now := time.Now()
	item := (domain.ProductSnapshot{
		SkuID: skuID, ProductID: "PRODUCT", ProductName: "Example",
		Price: domain.Money{AmountMinor: 1000, Currency: "VND"}, IsAvailable: true,
	}).ToStoredItem(domain.MillisOf(now), domain.MillisOf(now.Add(time.Hour)))
	add := func(key string, quantity int) {
		t.Helper()
		result, err := store.Upsert(ctx, port.UpsertCommand{
			Identity: identity, SkuID: skuID, Delta: quantity, Snapshot: &item, IdempotencyKey: key, Fingerprint: key,
		})
		if err != nil || result.Quantity != quantity {
			t.Fatalf("add SKU: %+v, %v", result, err)
		}
	}
	read := func() []domain.Item {
		t.Helper()
		items, err := store.LoadItems(ctx, identity)
		if err != nil {
			t.Fatal(err)
		}
		return items
	}

	add("initial-cart-add-001", 1)
	items := read()
	if len(items) != 1 || items[0].CheckoutRevision == "" {
		t.Fatalf("expected the purchased line and its revision: %+v", items)
	}
	event.Data.CartLineRevisions = map[string]string{skuID: items[0].CheckoutRevision}
	body, err := json.Marshal(event)
	if err != nil {
		t.Fatal(err)
	}
	msg := message(string(body))
	if err := handler.Handle(ctx, msg); err != nil {
		t.Fatal(err)
	}
	if got := read(); len(got) != 0 {
		t.Fatalf("first delivery should clear the purchased line: %+v", got)
	}

	add("repeated-cart-add-01", 2)
	if err := handler.Handle(ctx, msg); err != nil {
		t.Fatal(err)
	}
	if got := read(); len(got) != 1 || got[0].Quantity != 2 {
		t.Fatalf("redelivery must preserve the re-added line: %+v", got)
	}
}
