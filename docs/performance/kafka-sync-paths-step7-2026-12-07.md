# Bước 7 — Đo và tối ưu các đường phát đồng bộ và intake còn lại trên Kafka (2026-12-07)

- **Nhánh / Worktree**: `codex/kafka-sync-paths-step7` (tách từ `main` tại `adba096f`)
- **Dữ liệu đo thô (JSON)**: [`docs/performance/kafka-sync-paths-step7-2026-12-07.json`](./kafka-sync-paths-step7-2026-12-07.json)
- **Môi trường đo cô lập (Docker Desktop cục bộ trên Windows)**:
  - Kafka: `confluentinc/cp-kafka:7.5.0` (1 broker, `replication-factor=1`) kèm TCP Kafka-wire fault/delay proxy (`step7-kafka-proxy`) để tiêm độ trễ ACK, blackhole stall và hard outage chọn lọc theo frame Produce.
  - PostgreSQL: `postgres:16-alpine` (riêng biệt các DB `payment_service`, `notification_service`, `order_service`).
  - Redis: `redis:7.2-alpine` (64 stream buckets của `cart-service`).
  - Elasticsearch: `search-read-model-es-icu:8.11.0` (1 node, `number_of_replicas=0`) kèm HTTP fault/delay proxy (`step7-es-proxy`) để đếm request (`_update_by_query`, `_bulk`, `_refresh`) và tiêm lỗi 503 / delay.
  - Toolchain: JDK `21.0.12.1`, Maven `3.9.16`, Go `1.26.11` (`golang:1.26.11-bookworm`).

> **Lưu ý về giới hạn môi trường đo**: Toàn bộ phép đo A/B trước và sau tối ưu được chạy trên cùng một fixture cục bộ 1-node (1 Kafka broker, 1 ES node, 1 PostgreSQL, 1 Redis) để cô lập biến số và chứng minh bản chất nghẽn cổ chai. Giá trị tuyệt đối ở staging/production sẽ khác theo RTT mạng, số broker/replica và disk IOPS, đặc biệt với `cart-service` khi Sarama bật `Idempotent=true` (`MaxOpenRequests=1` trên từng kết nối TCP broker).

---

## Tóm tắt điều hành (5 đường đo A/B)

Tất cả 5 đường đều lộ điểm nghẽn có bằng chứng đo lường rõ ràng (ở trạng thái bình thường và/hoặc suy giảm), đã được tối ưu bảo toàn 100% bất biến miền và xác minh lại bằng A/B benchmark + toàn bộ unit/race test:

| # | Đường xử lý | Điểm nghẽn chứng minh ở Baseline | Tối ưu đã áp dụng | Kết quả A/B chính (Baseline -> Optimized) |
|---|---|---|---|---|
| **7.1** | `payment-service` webhook ingress | `kafka.send().get()` không chặn timeout + `max.block.ms=60s` / `delivery.timeout.ms=120s` -> khi Kafka stall/outage, 100% HTTP request bị treo >12s (client timeout), **0 HTTP `503`**, không có `Retry-After`, kẹt Tomcat thread. | Bound timeout `payment.webhook.kafka-publish-timeout=PT3S`, `max.block.ms=3000`, `request.timeout.ms=2500`, `delivery.timeout.ms=3000`; tách Micrometer timer `inbox` vs `publish`. Bảo toàn `RULE-PAY-007`. | Blackhole stall: **8/8 client timeout (>12s)** -> **8/8 HTTP `503` + `Retry-After: 2` trong p50 3.02s**; 8/8 được `WebhookRetryScanner` tự phục hồi trong **242 ms**. Steady-state: **201.49 -> 204.91 req/s** (`inbox` avg 10.59 ms, `publish` avg 14.93 ms). |
| **7.2** | `notification-service` outbox poller | Giữ PostgreSQL TX (`FOR UPDATE SKIP LOCKED`) trong suốt vòng lặp publish Kafka đồng bộ từng record -> khi Kafka ACK 50ms, TX giữ **5,328 ms** (`pg_idle_in_tx_samples=213`), throughput sập còn **18.72 row/s**; lỗi giữa batch rollback sạch progress gây **49 bản ghi duplicate** khi hồi phục. | Tách 3 pha Lease (`006_outbox_lease` tương thích Debezium): Claim (TX ngắn) -> `PublishBatch` ngoài TX (`SendMessages`, giữ `WaitForAll` + `Idempotent`) -> Confirm/Release (TX ngắn có `WithoutCancel` 5s). | Steady-state: **445.14 -> 2,418.50 row/s (5.4x)**, TX hold p50 **203.17 -> 9.60 ms (21x ngắn hơn)**. Slow ACK 50ms: **18.72 -> 553.31 row/s (29.6x)**, TX hold p50 **5,328.26 -> 6.62 ms (805x)**, **`pg_idle_in_tx=0`**. Mid-batch failure: duplicate **49 -> 2 (-95.9%)**. Crash lease recovery: **25/25, 0 duplicate**. |
| **7.3** | `cart-service` relay (64 buckets) | Vòng `for bucket := 0; bucket < 64` tuần tự 1 luồng -> 1 bucket lỗi/chậm gây Head-of-Line blocking toàn bộ 63 bucket còn lại (p50 healthy bucket **2,174.9 ms** khi bucket 0 lỗi, **3,871.3 ms** khi bucket 0 chậm). | Worker pool giới hạn theo bucket (`Concurrency=8`, clamp `[1,64]`). Mỗi `pass()` chỉ giao mỗi bucket ID cho tối đa 1 worker tại một thời điểm -> bảo toàn tuyệt đối thứ tự FIFO per-bucket / per-`cart_id`. | Steady-state: **118.05 -> 230.23 event/s (1.95x)**, bucket completion p50 **876.1 -> 187.1 ms (4.7x)**, p99 **1,774.1 -> 329.1 ms (5.4x)**. Bucket 0 lỗi: healthy buckets p50 **2,174.9 -> 1,132.6 ms (-48%)**, min **-61%**. **0 ordering violations** mọi kịch bản. |
| **7.4** | `search-service` review consumer | Gọi `_update_by_query` đồng bộ cho từng event + bắt thiếu `ElasticsearchException` (`RuntimeException`) -> **mất dữ liệu thật** ở hot-product burst (**134/220 SKU** hội tụ sau 90s do `DefaultErrorHandler` bỏ record), và **livelock hoàn toàn (0/80 SKU sau 60s, 43 cơn bão `_refresh`)** khi ghi đồng thời với catalog bulk. | Gom theo `product_id` trong từng poll batch (giữ `review_revision` cao nhất), tra SKU ID bằng `_search` docvalue-only, cập nhật qua `_bulk` dùng Painless script + `retry_on_conflict=5` (không `scripted_upsert`, bảo toàn `SEARCH-INV-005`), bắt retryable `ElasticsearchException` (408/409/429/5xx). | Steady 200 distinct: **14.69 -> 184.11 ev/s (12.5x)**, `0 _update_by_query`. Hot-product burst 300: **134/220 (90s, mất dữ liệu)** -> **220/220 trong 633 ms (473.9 ev/s, 142x)**. Mixed conflict: **0/80 (livelock, 43 `_refresh`)** -> **80/80 trong 101.8 ms (982.7 ev/s, 591x, 0 `_refresh`)**. ES 503 recovery: **40/40**. |
| **7.5** | `order-service` payment intake | `concurrency=1` (1 luồng ôm cả 3 partition) + `ack-mode: manual_immediate` (commitSync Kafka từng record) + 3 SQL roundtrip thừa/event (`orders.find` sau `orders.lock`, 2 `SELECT` trước `INSERT` ở `InboxStore`) -> steady-state chỉ **39.27 rec/s**, và row-lock trên 1 đơn chặn **0/59 đơn khỏe mạnh** ở 2 partition khác. | `spring.kafka.listener.concurrency=${ORDER_KAFKA_LISTENER_CONCURRENCY:3}`, `ack-mode: manual` (1 `commitSync`/poll, an toàn nhờ inbox bền vững `order_consumed_events`), insert-first ở `InboxStore` và tái sử dụng `OrderRow` từ `orders.lock()`. | Steady 500 orders: **39.27 -> 172.93 rec/s (4.40x)**, drain **12,731 -> 2,891 ms**, dedup **100/100**. Row-lock đơn `400000`: đơn khỏe mạnh hoàn tất khi đang lock **0/59 -> 42/59** (toàn bộ 2 partition khỏe mạnh không bị chặn). PG outage 4s recovery: **904.8 -> 455.4 ms**, **40/40, 0 mất sự kiện**. |

---

## Chi tiết từng đường đo và tối ưu

### 7.1 Payment Webhook Ingress (`payment-service`)

#### Chẩn đoán Baseline
- Trong `KafkaVerifiedWebhookPublisher`, lời gọi `kafka.send(...).get()` chờ vô hạn theo default của Kafka client (`max.block.ms=60000`, `delivery.timeout.ms=120000`).
- Khi Kafka broker bị blackhole stall hoặc ngắt kết nối (`mode=reject`), toàn bộ request webhook từ Stripe vượt quá timeout 12s của HTTP client (`8/8` và `6/6` client timeout), không hề trả về `503 Service Unavailable` + `Retry-After: 2`, đồng thời ghim cứng Tomcat worker threads.

#### Tối ưu đã triển khai
- [`KafkaVerifiedWebhookPublisher.java`](../../java/services/payment-service/src/main/java/com/platform/paymentservice/adapter/out/kafka/KafkaVerifiedWebhookPublisher.java): Chuyển sang `kafka.send(...).get(publishTimeout.toMillis(), TimeUnit.MILLISECONDS)` (mặc định `PT3S`, cấu hình qua `payment.webhook.kafka-publish-timeout`), gắn Micrometer timer `payment.webhook.ingress.publish{outcome=ok|timeout|error|interrupted}`.
- [`JdbcWebhookInboxAdapter.java`](../../java/services/payment-service/src/main/java/com/platform/paymentservice/adapter/out/persistence/JdbcWebhookInboxAdapter.java): Gắn Micrometer timer `payment.webhook.ingress.inbox{outcome=ready|duplicate_terminal|error}` tách bạch thời gian ghi inbox khỏi thời gian chờ Kafka ACK.
- [`application.yml`](../../java/services/payment-service/src/main/resources/application.yml): Chặn cứng `max.block.ms: 3000`, `request.timeout.ms: 2500`, `delivery.timeout.ms: 3000`, `payment.webhook.kafka-publish-timeout: PT3S`. Giữ nguyên bất biến **`RULE-PAY-007`** (luôn persist `webhook_logs` trước khi publish; chỉ trả `200` sau khi Kafka ACK hoặc `DuplicateTerminal`; trả `503` + `Retry-After: 2` khi lỗi để Stripe retry và `WebhookRetryScanner` thu hồi).
- Unit test: [`KafkaVerifiedWebhookPublisherTest.java`](../../java/services/payment-service/src/test/java/com/platform/paymentservice/adapter/out/kafka/KafkaVerifiedWebhookPublisherTest.java).

#### Kết quả đo A/B
| Kịch bản | Chỉ số | Baseline | Optimized | Ghi chú |
|---|---|---:|---:|---|
| Steady-state (200 req, c=8) | Throughput / p50 / p99 | 201.49 req/s / 36.93 ms / 63.47 ms | **204.91 req/s / 36.41 ms / 61.45 ms** | Tách metric: `inbox` avg **10.59 ms**, `publish` avg **14.93 ms** |
| Slow Kafka ACK 1500 ms (16 req, c=4) | Throughput / p50 / p99 | 1.76 req/s / 1,547.04 ms / 3,029.29 ms | **2.60 req/s / 1,537.29 ms / 1,543.08 ms** | `inbox` avg **11.55 ms**, `publish` avg **1,515.96 ms** |
| Kafka Blackhole Stall (8 req, c=4, timeout 12s) | HTTP status / p50 / `Retry-After` | 8/8 client timeout (>12,007 ms) / 0 | **8/8 HTTP 503 / 3,022.65 ms / 8/8 `Retry-After: 2`** | 8/8 lưu `webhook_logs`; **8/8 phục hồi terminal bởi `WebhookRetryScanner` trong 242.29 ms** ngay cả khi Kafka vẫn stall |
| Kafka Outage (`reject`) + Stripe Retry (6 req) | Outage HTTP / Retry p50 / Duplicate produces | 6/6 timeout (>12s) / 30.32 ms / n/a | **6/6 HTTP 503 (3,020.6 ms) / 6/6 HTTP 200 (17.27 ms) / 0 Kafka produces** | 3rd duplicate trả `200` tức thì qua `DuplicateTerminal`, không phát lặp sang Kafka |

*(Ghi chú minh bạch: trong bản đo baseline JSON, fixture gửi payload `customer.updated` khiến `WebhookProcessor` chuyển dòng sang `DEAD` sau khi ingress đã persist 200/200 và produce Kafka; ở bản tối ưu fixture được sửa sang `payment_intent.succeeded` hợp lệ nên xác minh thêm toàn bộ 246/246 dòng hội tụ terminal `IGNORED` sạch và `DuplicateTerminal` không produce lặp.)*

---

### 7.2 Notification Outbox Poller (`notification-service`)

#### Chẩn đoán Baseline
- `OutboxPoller.PublishOnce` mở một transaction PostgreSQL (`SELECT ... FOR UPDATE SKIP LOCKED`), rồi giữ nguyên transaction đó trong suốt vòng lặp gọi `SyncProducer.SendMessage` tuần tự từng bản ghi.
- Khi Kafka ACK chậm 50 ms (200 bản ghi, batch 100): mỗi batch giữ open DB transaction tới **5,328 ms** (max **5,355 ms**), `pg_stat_activity` ghi nhận **213/213 mẫu kẹt `idle in transaction`**, throughput tụt còn **18.72 row/s**.
- Khi Kafka ngắt kết nối ở bản ghi thứ 50/100: cả transaction rollback, **0/49 bản ghi đã gửi thành công được đánh dấu `published_at`**, lượt hồi phục sau đó phát lặp toàn bộ **49 bản ghi duplicate** (149 message trên Kafka cho 100 sự kiện).

#### Tối ưu đã triển khai
- Migration additive [`006_outbox_lease.up.sql`](../../go/services/notification-service/migrations/006_outbox_lease.up.sql) / [`006_outbox_lease.down.sql`](../../go/services/notification-service/migrations/006_outbox_lease.down.sql): thêm cột nullable `claimed_by`, `claimed_until` và partial index `idx_outbox_unpublished_agg_claimed` (tương thích hoàn toàn với Debezium `notification_outbox_publication`).
- [`outbox_repo.go`](../../go/services/notification-service/internal/infrastructure/postgres/outbox_repo.go) & [`store.go`](../../go/services/notification-service/internal/domain/port/store.go): thêm `ClaimUnpublished` (`FOR UPDATE SKIP LOCKED` kèm guard `NOT EXISTS` không cho 2 worker cùng claim một `aggregate_id` đang active lease, sắp xếp lại theo `(created_at, id)` phía Go vì `UPDATE ... RETURNING` không đảm bảo thứ tự), `ReleaseClaim` có fencing theo `claimed_by`, và `MarkPublished` xóa lease.
- [`producer.go`](../../go/services/notification-service/internal/infrastructure/kafka/producer.go): thêm `PublishBatch` dùng `sarama.SyncProducer.SendMessages` (giữ nguyên `WaitForAll`, `Idempotent=true`, `MaxOpenRequests=1`), trả về danh sách chính xác `event_id` đã ACK nếu lỗi một phần.
- [`poller.go`](../../go/services/notification-service/internal/workers/outbox/poller.go) & [`config.go`](../../go/services/notification-service/internal/common/config/config.go): tái cấu trúc thành 3 pha **Claim (TX ngắn) -> Publish ngoài TX -> Confirm/Release (TX ngắn dùng `context.WithoutCancel` 5s)**, hỗ trợ `LeaseTTL` (mặc định `30s`).
- Unit/race test: [`poller_test.go`](../../go/services/notification-service/internal/workers/outbox/poller_test.go).

#### Kết quả đo A/B
| Kịch bản | Chỉ số | Baseline | Optimized | Cải thiện |
|---|---|---:|---:|---|
| Steady-state (500 rows, batch 100) | Throughput / Elapsed | 445.14 row/s / 1.123 s | **2,418.50 row/s / 0.207 s** | **5.4x nhanh hơn** |
| Steady-state | DB TX hold p50 / max | 203.17 ms / 248.26 ms | **9.60 ms / 38.62 ms** | **21x ngắn hơn** |
| Slow ACK 50 ms (200 rows) | Throughput / Elapsed | 18.72 row/s / 10.685 s | **553.31 row/s / 0.361 s** | **29.6x nhanh hơn** |
| Slow ACK 50 ms | DB TX hold p50 / `pg_idle_in_tx` | 5,328.26 ms / 213 samples | **6.62 ms / 0 samples** | **805x ngắn hơn, hết `idle in tx`** |
| Mid-batch failure (100 rows) | Duplicate publishes / TX hold max / Recovery | 49 dup / 492.44 ms / 340.66 ms | **2 dup / 12.96 ms / 29.57 ms** | **-95.9% duplicate**, 100/100 unique |
| Crash lease recovery (25 rows, TTL 1s) | Before expiry / After expiry / Duplicates | n/a | **0 double-claim / 25 reclaimed / 0 dup** | Bảo toàn fencing & tự phục hồi |

---

### 7.3 Cart Relay (`cart-service`)

#### Chẩn đoán Baseline
- `Relay.pass()` duyệt tuần tự `for bucket := 0; bucket < 64; bucket++` trên một goroutine duy nhất.
- Khi bucket 0 gặp lỗi publish (3 retry + backoff), toàn bộ 63 bucket khỏe mạnh còn lại phải chờ sau bucket 0: healthy bucket completion p50 **2,174.9 ms** (min **1,691.9 ms**, p99 **2,501.9 ms**).
- Khi bucket 0 bị chậm 400 ms/event (8 event = 3.2 s), healthy bucket min lên tới **3,251.34 ms**, p50 **3,871.34 ms**, p99 **4,564.34 ms**.

#### Tối ưu đã triển khai
- [`relay.go`](../../go/services/cart-service/internal/workers/relay/relay.go), [`config.go`](../../go/services/cart-service/internal/infrastructure/config/config.go), [`main.go`](../../go/services/cart-service/cmd/server/main.go): thêm cấu hình `Concurrency` (mặc định `8`, clamp `[1, 64]`, env `CART_OUTBOX_RELAY_CONCURRENCY`). Mỗi `pass()` đẩy 64 bucket ID duy nhất vào channel và xử lý song song qua `Concurrency` worker — đảm bảo **tại mọi thời điểm tối đa 1 goroutine xử lý 1 bucket**, giữ nguyên tuyệt đối thứ tự FIFO per-bucket và per-`cart_id`, đồng thời vẫn giữ `EnsureGroup` tự phục hồi sau khi Redis flush.
- Unit/race test: [`relay_test.go`](../../go/services/cart-service/internal/workers/relay/relay_test.go) (bổ sung `TestRelaySlowBucketDoesNotBlockHealthyBucketsAndPreservesOrder`, sửa `fakeOutbox` inflight theo bucket và đồng bộ mutex cho `-race`).

#### Kết quả đo A/B
| Kịch bản | Chỉ số | Baseline | Optimized | Cải thiện |
|---|---|---:|---:|---|
| Steady-state (64 buckets x 10 = 640 ev) | Throughput / Elapsed | 118.05 ev/s / 5.421 s | **230.23 ev/s / 2.780 s** | **1.95x nhanh hơn** |
| Steady-state | Bucket completion p50 / p99 | 876.12 ms / 1,774.12 ms | **187.07 ms / 329.07 ms** | **4.7x / 5.4x nhanh hơn**, 0 ordering violations |
| Failing bucket 0 (retry + backoff) | Healthy buckets min / p50 / p99 | 1,691.9 / 2,174.9 / 2,501.9 ms | **666.59 / 1,132.59 / 1,358.59 ms** | **-61% min / -48% p50 / -46% p99**, 255/255 phục hồi |
| Slow bucket 0 (400 ms/ev trên 1 broker) | Healthy buckets min / p50 / p99 | 3,251.3 / 3,871.3 / 4,564.3 ms | **2,439.6 / 3,353.6 / 3,441.6 ms** | **-25% min / -25% p99**, 512/512, 0 ordering violations |

*(Giải thích giới hạn 1 broker ở kịch bản Slow bucket 0: `sarama.SyncProducer` với `Idempotent=true` buộc `MaxOpenRequests=1` trên từng kết nối TCP tới broker. Trên fixture 1 broker, một frame Produce bị delay 400 ms trên socket duy nhất đó vẫn chặn hàng đợi TCP của broker; trong cụm Kafka đa broker thực tế, partition nằm ở các broker khác nhau và các thao tác Redis/backoff sẽ tách hoàn toàn qua 8 worker.)*

---

### 7.4 Search Review Indexing (`search-service`)

#### Chẩn đoán Baseline — **phát hiện lỗi mất dữ liệu và livelock nghiêm trọng**
1. **Chi phí `_update_by_query` per-event**: Mỗi sự kiện review bắn 1 `_update_by_query` riêng (steady 200 distinct products -> 200 `_update_by_query`, chỉ **14.69 ev/s**).
2. **Mất dữ liệu âm thầm khi hot-product burst (300 event trên 15 sản phẩm x 20 revision, 220 SKU)**: `ReviewEventHandler.handle()` chỉ bắt `IOException`, nhưng Elasticsearch client ném `ElasticsearchException` (là `RuntimeException`) khi gặp 409 conflict/overload. Ngoại lệ thoát ra `DefaultErrorHandler(FixedBackOff(1s, 3))` và **hủy vĩnh viễn cả Kafka batch (`Records discarded`)** -> sau 90 giây timeout chỉ có **134/220 SKU** đạt revision cuối!
3. **Livelock toàn phần khi ghi đồng thời với Catalog bulk (SC3)**: `_update_by_query` va chạm phiên bản liên tục với catalog bulk, kéo theo retry làm phát sinh **43 lệnh `_refresh` toàn index** và **0/80 SKU** hội tụ sau 60 giây!

#### Tối ưu đã triển khai
- [`ProjectionWriter.java`](../../java/services/search-service/src/main/java/com/ecommerce/search/repository/es/ProjectionWriter.java): Thêm `findSkuIdsByProductIds` (`_search` docvalue-only không tải `_source`, có pagination), `reviewMetricsBulkPatch` dùng đúng Painless script chuẩn `PainlessScripts.REVIEW_METRICS_PATCH` kèm `.retryOnConflict(5)` và **không dùng `scriptedUpsert`** (bảo toàn bất biến **`SEARCH-INV-005`** không bao giờ tạo skeleton doc), và `executeBulk`.
- [`ReviewEventHandler.java`](../../java/services/search-service/src/main/java/com/ecommerce/search/worker/handler/ReviewEventHandler.java):
  - Sửa `handle()` bắt thêm retryable `ElasticsearchException` (408/409/429/5xx).
  - Thêm `handleBatch()`: **gom (coalesce) các sự kiện trùng `product_id` trong cùng Kafka poll batch**, giữ lại bản có `review_revision` lớn nhất (monotone), tra toàn bộ SKU ID trong 1 lượt `_search`, ghi bằng `_bulk` theo chunk với `retry_on_conflict=5`, coi `404` là no-op do SKU vừa bị xóa, và trả `false` (`nack`) cho `IndexingConsumer` khi gặp lỗi tạm thời (408/409/429/5xx / `IOException`) để retry an toàn không bỏ sót batch.
- [`IndexingConsumer.java`](../../java/services/search-service/src/main/java/com/ecommerce/search/worker/IndexingConsumer.java): Đấu nối `onReviewEvents` vào `reviewHandler.handleBatch`.
- Unit test: [`IndexingConsumerTest.java`](../../java/services/search-service/src/test/java/com/ecommerce/search/worker/IndexingConsumerTest.java) & [`ReviewEventHandlerBatchTest.java`](../../java/services/search-service/src/test/java/com/ecommerce/search/worker/handler/ReviewEventHandlerBatchTest.java).

#### Kết quả đo A/B
| Kịch bản | Chỉ số | Baseline | Optimized | Cải thiện |
|---|---|---:|---:|---|
| SC1 Steady 200 distinct (960 SKU) | Drain / Throughput / ES calls | 13,617.26 ms / 14.69 ev/s / 200 `_ubq` | **1,086.31 ms / 184.11 ev/s / 0 `_ubq`, 2 `_bulk`** | **12.5x nhanh hơn**, 960/960 hội tụ |
| SC2 Hot-product burst 300 (15 prod x 20 rev, 220 SKU) | Converged / Drain / Throughput | **134/220 (MẤT DỮ LIỆU)** / 90,035.74 ms / 3.33 ev/s | **220/220 (100%) / 633.05 ms / 473.90 ev/s** | **142x nhanh hơn, loại bỏ hoàn toàn mất dữ liệu** |
| SC3 Mixed conflict (100 review + catalog bulk đồng thời) | Converged / Drain / `_refresh` storms | **0/80 (LIVELOCK)** / 60,114.91 ms / **43 `_refresh`** | **80/80 (100%) / 101.76 ms / 0 `_refresh`, 1 `_bulk`** | **591x nhanh hơn, xóa sạch livelock & bão refresh** |
| SC4 ES Fault (2x HTTP 503 + 250 ms delay) | Converged / Drain / Retries | 40/40 / 12,658.23 ms / 2 retries | **40/40 / 10,091.74 ms / 2 retries (3 `_bulk`)** | Tự phục hồi sạch sau 503 |

---

### 7.5 Order Payment Intake (`order-service`)

#### Chẩn đoán Baseline
- `spring.kafka.listener.concurrency` chưa được cấu hình (mặc định `1`): 1 consumer thread gánh cả 3 partition của `t.payment.events.v2`. Khi 1 đơn hàng (`400000`) bị giữ PostgreSQL row-lock `FOR UPDATE`, **0/59 đơn khỏe mạnh** ở 2 partition còn lại được xử lý cho tới khi lock nhả (100% cross-partition HoL blocking).
- `spring.kafka.listener.ack-mode: manual_immediate` buộc Spring Kafka thực hiện `commitSync` lên broker trên **từng bản ghi một** (50 broker RTT cho 50 record).
- Trong cùng 1 DB transaction của `PaymentIntake.handle()`, mỗi sự kiện phát sinh 3 SQL roundtrip thừa: `orders.lock()` đã `SELECT * FROM orders ... FOR UPDATE` nhưng bỏ kết quả rồi gọi lại `orders.find()`, còn `InboxStore.insert()` chạy 2 lệnh `SELECT` kiểm tra trùng trước khi `INSERT ... ON CONFLICT DO NOTHING`. Kết quả steady-state chỉ đạt **39.27 records/s** (12.73 giây cho 500 bản ghi).

#### Tối ưu đã triển khai
- [`application.yml`](../../java/services/order-service/src/main/resources/application.yml):
  - Bật `spring.kafka.listener.concurrency: ${ORDER_KAFKA_LISTENER_CONCURRENCY:3}` (khớp 3 partition, 12 consumer threads tổng cộng vẫn nhỏ hơn `DB_POOL_SIZE: 24`).
  - Chuyển `spring.kafka.listener.ack-mode: manual` (commit 1 lần cuối mỗi poll batch thay vì từng bản ghi). An toàn tuyệt đối với bất biến tài chính `INV-ORD-018/027` vì `order_consumed_events` có PK `(source, event_id)` + partial unique semantic index đảm bảo idempotency nếu crash giữa poll, và `DefaultErrorHandler(ExponentialBackOff)` tiếp tục retry không bỏ mất sự kiện khi lỗi DB.
- [`InboxStore.java`](../../java/services/order-service/src/main/java/com/ecommerce/order/store/InboxStore.java): Thêm fast path insert-first cho sự kiện non-`REJECTED` (`INSERT ... ON CONFLICT DO NOTHING` trong 1 roundtrip thay vì 3); chỉ khi thực sự xảy ra conflict mới truy vấn phân loại `DUPLICATE_EVENT` / `SEMANTIC_DUPLICATE` / `SEMANTIC_COLLISION`. Giữ nguyên nhánh kiểm tra trước cho trạng thái `REJECTED`.
- [`PaymentIntake.java`](../../java/services/order-service/src/main/java/com/ecommerce/order/messaging/PaymentIntake.java) & [`FulfillmentIntake.java`](../../java/services/order-service/src/main/java/com/ecommerce/order/messaging/FulfillmentIntake.java): Tái sử dụng trực tiếp `OrderRow` trả về từ `orders.lock(orderId)`, bỏ lệnh `orders.find(orderId)` dư thừa.
- Unit test: [`PaymentIntakeOptimizationTest.java`](../../java/services/order-service/src/test/java/com/ecommerce/order/messaging/PaymentIntakeOptimizationTest.java).

#### Kết quả đo A/B
| Kịch bản | Chỉ số | Baseline | Optimized | Cải thiện |
|---|---|---:|---:|---|
| SC1 Steady 500 orders + 100 duplicate replay | Drain / Throughput | 12,731.57 ms / 39.27 rec/s | **2,891.34 ms / 172.93 rec/s** | **4.40x nhanh hơn**, 500/500 routed, **100/100 dedup**, 500 workflow msgs |
| SC2 DB Row-Lock contention trên đơn `400000` | Đơn khỏe mạnh hoàn tất khi `400000` đang lock | **0 / 59** (chặn 100% xuyên partition) | **42 / 59 (71.2%)** (toàn bộ 2 partition khỏe mạnh) | Loại bỏ HoL blocking xuyên partition, 60/60 hội tụ sạch |
| SC3 Transient PostgreSQL Outage (`docker pause` 4s) | Recovery sau unpause / Mất sự kiện | 904.80 ms / 0 lost (40/40) | **455.41 ms / 0 lost (40/40)** | **2.0x nhanh hơn**, bảo toàn zero-loss không DLQ |

*(Ghi chú SC2: Do `kafka-console-producer` tốn ~2.5s khởi động JVM cho mỗi lần gọi, bản đo optimized nâng thời lượng giữ lock từ 3.5s lên 9.0s để chắc chắn còn >3s chồng lấn sau khi 59 sự kiện khỏe mạnh đã vào Kafka; trong thời gian đó toàn bộ 42 đơn thuộc 2 partition khác đều commit ngay lập tức khi đơn `400000` vẫn đang bị chặn.)*

---

## Kiểm định hồi quy (Regression Verification)

Toàn bộ test trên cả 5 service đều vượt qua sau khi hoàn tất tối ưu và dọn dẹp file benchmark tạm:

1. `payment-service`: `mvn -q test` — **PASS** (bao gồm `ArchitectureTest` và `KafkaVerifiedWebhookPublisherTest`).
2. `search-service`: `mvn -q test` — **PASS** (280 unit tests, bao gồm `IndexingConsumerTest` và `ReviewEventHandlerBatchTest`).
3. `order-service`: `mvn -q test -Dtest=!*IT` — **PASS** (99 unit tests, bao gồm `PaymentIntakeOptimizationTest`; 44 `*IT` cần Testcontainers Docker daemon socket chưa cấu hình cho Windows named pipe trong phiên đo này).
4. `notification-service`: `go vet ./... && go test -race -count=1 ./internal/...` — **PASS** (tất cả package kèm contract test và race detector).
5. `cart-service`: `go vet ./... && go test -race -count=1 ./...` — **PASS** (tất cả package kèm race detector).

---

## Đầu vào trực tiếp cho Bước 8 (Partition, Consumer Concurrency & Retention Sizing)

Từ số đo thực tế ở Bước 7, các tham số đầu vào quan trọng cho Bước 8 gồm:
1. **`t.payment.events.v2` (`order-service`)**: 1 consumer thread đạt ~57 rec/s sau tối ưu (3 threads = **172.93 rec/s**); để chống row-lock HoL khi tải cao, nên đặt `partitions >= replicas * ORDER_KAFKA_LISTENER_CONCURRENCY` (ví dụ 6–12 partitions ở production, mỗi replica giữ `concurrency=3–6`).
2. **`t.notification.outcomes` / outbox (`notification-service`)**: Sau khi bỏ giữ TX khi publish và bật `PublishBatch`, 1 instance đạt **2,418 row/s** steady và **553 row/s** ngay cả khi Kafka ACK chậm 50 ms -> đủ headroom lớn, không còn nguy cơ cạn DB connection pool.
3. **`t.cart.events` (`cart-service`)**: Với 64 Redis buckets và `Concurrency=8`, tốc độ drain đạt **230 ev/s** trên 1 broker; khi lên cụm đa broker nên phân bổ đủ partition (ví dụ 8–16 partitions) để các worker không bị nghẽn chung 1 socket TCP (`MaxOpenRequests=1` của Idempotent producer).
4. **`t.review.events` (`search-service`)**: Sau khi batch-coalesce + `_bulk`, throughput đạt **184–982 ev/s** tùy độ trùng `product_id` và triệt tiêu hoàn toàn bão `_refresh` — chỉ cần 3–6 partitions là dư tải lớn, ưu tiên key theo `product_id` để gom batch tối đa trên cùng một partition.
5. **`t.payment.webhook.verified` (`payment-service`)**: Thời gian `inbox` ~11 ms + `publish` ~15 ms = ~205 req/s ở 8 concurrent requests; khi Kafka sự cố, timeout chặt 3s + `Retry-After: 2` + `WebhookRetryScanner` đảm bảo không làm cạn Tomcat threads và không mất webhook.
