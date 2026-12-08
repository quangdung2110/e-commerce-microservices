# Bước 8 — Chốt cấu hình Partition, Replication, Retention, Connect HA & Quản trị Drift Kafka (2026-12-07)

- **Nhánh / Worktree**: `codex/kafka-step8-config-drift` (tách từ nhánh tích hợp Bước 1–7 `codex/kafka-phase1-2-integrated` tại `e4c06920`)
- **Bằng chứng kiểm chứng cụm 3 broker (JSON)**: [`docs/performance/kafka-step8-config-migration-2026-12-07.json`](./kafka-step8-config-migration-2026-12-07.json)
- **Script diễn tập lặp lại được**: [`scripts/ops/tests/verify_step8_kafka_governance.py`](../../scripts/ops/tests/verify_step8_kafka_governance.py) & [`scripts/ops/tests/PartitionMigrationDrill.java`](../../scripts/ops/tests/PartitionMigrationDrill.java)

---

## 1. Bảng Sizing Topic theo môi trường (dựa trên số đo Bước 1–7)

| Nhóm Topic | Local (`RF=1`) | Staging (`RF=3`, `min.ISR=2`) | Production (`RF=3`, `min.ISR=2`) | Retention | Partition Key & Căn cứ từ Bước 1–7 |
|---|---:|---:|---:|---|---|
| `t.product.events` | 1 | **6** | **12** | 7 ngày | `product_id`/`sku_id`; khớp `search-service` `replicas × concurrency=3` (Bước 4) & `promotion` tombstone |
| `t.inventory.stock.events.v1` | 1 | **6** | **12** | **30 ngày** (`2592000000 ms`) | `sku_id`; khớp `docs/inventory/operations.md` (runway `OutboxVerifier`), 64 GiB/partition cap ở prod |
| `t.inventory.order.events.v1` | 1 | **6** | **6** | **30 ngày** (`2592000000 ms`) | `order_id`; khớp `order-inventory-{ship,return}-consumer` & 30 ngày `OutboxVerifier` |
| `t.payment.events.v2` | 1 | **6** | **12** | **15 ngày** (`1296000000 ms`) | `order_id`/`payment_id`; khớp Bước 7 (`order-service` 1 thread ≈ 57 rec/s, 3 threads = 173 rec/s, tránh HoL row-lock) + `payment-outbox-receipts` (Bước 3) |
| `t.payment.webhooks.raw` | 1 | **3** | **6** | 7 ngày | `STRIPE:<stripe_event_id>`; đã vá `auto-offset-reset: earliest` + `PAYMENT_KAFKA_LISTENER_CONCURRENCY` |
| `t.cart.events` | 1 | **8** | **16** | 7 ngày | `cart_id`; khớp 64 Redis buckets & `Concurrency=8` (Bước 7), phân tán leader qua nhiều broker để tránh nghẽn `MaxOpenRequests=1` của Sarama Idempotent |
| `t.review.events` | 1 | **3** | **6** | 7 ngày | **Bắt buộc `product_id`** để giữ cơ chế batch-coalescing + `_bulk` ở Bước 7 (184–982 ev/s, xóa livelock `_update_by_query`) |
| `t.order.events` | 1 | **6** | **12** | 14 ngày | `order_id`; khớp `review-order-sync`, `cart-order-consumer`, `order-outbox-receipt-observer` |
| `t.promotion.markdown.events` | 1 | **3** | **6** | 14 ngày | `product_id`; khớp `product-markdown-consumer` (`concurrency=3`, Bước 4) & `promotion-outbox-receipts` (Bước 3) |
| `t.notification.{critical,transactional,bulk,outcomes}.v1` | 1 | **3** | **6** | 7 ngày | `user_id`/`aggregate_id`; Bước 7 poller 3-phase lease đạt 2.418 row/s steady & 553 row/s khi ACK 50 ms |
| `t.catalog.control.events` | 1 | **1** | **1** | 7 ngày | Giữ **1 partition** để bảo toàn thứ tự toàn cục cho tín hiệu điều khiển reindex |
| 12 topic `*.dlq` | 1 | **3** | **3** | **30 ngày**, `max.message.bytes=2 MiB` | Đủ thời gian redrive và headroom cho header metadata nguồn `(group, topic, partition, offset)` từ Bước 2 |
| 6 topic `__debezium-heartbeat.*` | 1 | **1** | **1** | **3 ngày** (`259200000 ms`) | Tránh tích đĩa vô ích cho heartbeat |
| `product-service-connect-{configs,offsets,status}` | *(Connect tự tạo)* | **1 / 25 / 5** | **1 / 25 / 5** | `cleanup.policy=compact` | Bắt buộc `RF=3`, `min.ISR=2` cho cụm Kafka Connect đa worker (`replicas: 3`, [`kafka-connect-ha.patch.yaml`](../../deploy/k8s/infra/kafka-connect-ha.patch.yaml)) |

### Ước tính dung lượng đĩa cho Retention 30 ngày của Inventory
- Với tải duy trì 125–250 event/s × ~1 KiB/event: ~10,8–21,6 GiB/ngày (chưa nén) × `RF=3` ≈ 32–65 GiB/ngày → **~1–2 TiB** tổng cụm cho 30 ngày (hoặc **~350–700 GiB** sau nén LZ4 từ Connect producer).
- Manifest production ([`topics.production.txt`](../../infra/kafka/topics.production.txt)) đặt `retention.bytes` theo từng partition làm hàng rào bảo vệ đĩa khi xảy ra bất thường (ví dụ 64 GiB/partition × 12 partitions = 768 GiB raw headroom trên `t.inventory.stock.events.v1`).

---

## 2. Kiểm toán Consumer Offset Reset & An toàn Mở rộng Partition

| Service / Consumer | Cấu hình Offset Reset | Phản ứng khi tăng Partition | Ghi chú Bước 8 |
|---|---|---|---|
| `payment-service` (`payment-webhook-processor`) | **Đã vá → `earliest`** (`application.yml`) | An toàn; partition mới đọc từ offset 0, hỗ trợ `PAYMENT_KAFKA_LISTENER_CONCURRENCY` | Trước Bước 8 thiếu `auto-offset-reset` (mặc định Kafka là `latest`, rủi ro bỏ sót webhook trên partition mới) |
| `payment-service` (`payment-outbox-receipts`) | `earliest` (`OutboxReceiptListener.java`) | An toàn; batch commit sau DB insert | Đã kiểm chứng ACL trong `acls.txt` |
| `promotion-service` (`promotion-outbox-receipts`, tombstone) | `earliest` | An toàn | Đã kiểm chứng ACL trong `acls.txt` |
| `inventory-service` (`OutboxVerifier`) | `none` + manual assign (`starts.get(p)`) | **An toàn**: cứ 20s tự phát hiện partition mới (`!currentIds.keySet().equals(ids.keySet())`), thoát session & seek partition mới về offset 0, giữ nguyên checkpoint cũ (`ON CONFLICT DO NOTHING`, `bootstrap_offset=0`) | Không kích hoạt `OutboxVerifierFailed` hay `bootstrap_gaps` |
| `search-service` (`search-indexer`) | `earliest` | An toàn nhờ LWW revision fencing (`revision` / `review_revision`) | Nên drain ngắn trước khi mở rộng để giảm reordering |
| `order-service` (`order-payment-consumer`, `order-inventory-*`) | `earliest` | An toàn nhờ `order_consumed_events` + state machine | Drain ngắn khuyến nghị trước khi mở rộng |
| `product-service`, `review-service`, `user-service`, `notification-service`, `cart-service` | `earliest` / `sarama.OffsetOldest` (`initial_offset: "oldest"`) | An toàn; `cart-service` & `notification-service` nhạy FIFO nên drain ngắn trước khi đổi `N` | Không còn consumer nào mặc định `latest` |

---

## 3. Quản trị cấu hình & Chống sai lệch (Drift Detection)

[`infra/kafka/KafkaInit.java`](../../infra/kafka/KafkaInit.java) đã được nâng cấp (tương thích ngược 100% với Docker Compose & k8s local, giữ cú pháp Java 11 của `cp-kafka:7.5.0`):
1. **Đồng bộ cấu hình động cho topic đã tồn tại (`incrementalAlterConfigs`)**: Không còn bỏ qua topic đã tạo; tự động áp dụng thay đổi `retention.ms`, `retention.bytes`, `min.insync.replicas`, `max.message.bytes`, `unclean.leader.election.enable`.
2. **Tham số hóa theo môi trường**: Hỗ trợ `REPLICATION_FACTOR`, `DEFAULT_MIN_INSYNC_REPLICAS`, `DEFAULT_UNCLEAN_LEADER_ELECTION`, `SECURITY_PROTOCOL` (`SASL_PLAINTEXT` / `SASL_SSL`), và 3 manifest [`topics.txt`](../../infra/kafka/topics.txt) (local), [`topics.staging.txt`](../../infra/kafka/topics.staging.txt), [`topics.production.txt`](../../infra/kafka/topics.production.txt).
3. **Khóa an toàn mở rộng/thu hẹp partition**:
   - Từ chối tuyệt đối khi `desired < actual` (exit `2`, vì Kafka không hỗ trợ giảm partition).
   - Khi `desired > actual` và `ALLOW_PARTITION_EXPANSION=false` (mặc định): **từ chối tự động mở rộng** (exit `2`) để ngăn đổi `hash(key) % N` ngoài ý muốn. Chỉ chạy `createPartitions` khi operator đặt tường minh `ALLOW_PARTITION_EXPANSION=true` sau khi chốt kế hoạch drain/migration.
4. **Chế độ chỉ đọc `MODE=drift-check`**: Chỉ cần credential admin (không cần mật khẩu của 19 service principal), kiểm tra topic thiếu, lệch partition, lệch RF, under-replicated partitions, lệch cấu hình động và lệch ACL; trả exit `0` khi `drift=0`, exit `2` khi có sai lệch.

### Quy trình chuẩn áp dụng & kiểm tra drift
```bash
# 1. Kiểm tra drift trước deploy (CI/CD gate, chỉ đọc)
MODE=drift-check \
  TOPICS_FILE=/scripts/topics.staging.txt \
  ACLS_FILE=/scripts/acls.txt \
  REPLICATION_FACTOR=3 \
  DEFAULT_MIN_INSYNC_REPLICAS=2 \
  DEFAULT_UNCLEAN_LEADER_ELECTION=false \
  /scripts/init.sh

# 2. Áp dụng config-only (retention, min.ISR, ACL — KHÔNG mở rộng partition)
MODE=apply ALLOW_PARTITION_EXPANSION=false ... /scripts/init.sh

# 3. Mở rộng partition có kiểm soát (chỉ chạy sau khi xác nhận drain/fencing)
MODE=apply ALLOW_PARTITION_EXPANSION=true ... /scripts/init.sh
```

---

## 4. Observability & Alerting mới bổ sung

Đã bổ sung nhóm `kafka-event-pipeline-recording` và `kafka-event-pipeline-alerts` vào [`infra/observability/rules.yml`](../../infra/observability/rules.yml) kèm bộ test đơn vị trong [`infra/observability/rules-test.yml`](../../infra/observability/rules-test.yml) (đã kiểm chứng bằng `promtool test rules` → **SUCCESS**):
- **Theo partition & Hot-key skew**: `KafkaPartitionLagHigh` (`max lag/partition > 500` trong 5m) và `KafkaPartitionSkewDetected` (`max/avg > 3x` và `max > 500` trong 10m).
- **DLQ blocking (Bước 2)**: `KafkaDlqPublishFailure` (*critical*, `rate(notification_kafka_dlq_publish_total{outcome="failed"}[5m]) > 0` hoặc `user_kafka_dlq_publish_total{outcome="failed"}`).
- **Outbox receipt lag (Bước 3)**: `KafkaOutboxReceiptLagHigh` (`payment-outbox-receipts`, `promotion-outbox-receipts`).
- **Sync publish & Outbox age (Bước 7)**: `PaymentWebhookKafkaPublishSlow` (p99 > 1.5s), `PaymentWebhookKafkaPublishFailures` (*critical*), `NotificationOutboxBacklogAge` (> 30s).
- **Broker health**: `KafkaUnderReplicatedPartitions` (*critical*, `sum(kafka_topic_partition_under_replicated_partition) > 0`).

---

## 5. Kết quả kiểm chứng trên cụm 3 Kafka Broker thật (`cp-kafka:7.5.0`, SCRAM-SHA-512 + ACL)

Chạy `python scripts/ops/tests/verify_step8_kafka_governance.py` trên cụm 3 broker độc lập (`id: 1, 2, 3`, `RF=3`, `min.insync.replicas=2`, `offsets.topic.replication.factor=3`, `auto.create.topics.enable=false`):

| Kịch bản kiểm chứng | Kết quả | Bằng chứng đo được |
|---|---|---|
| **1. Provision 40 topic staging + 114 ACL** | **PASS** | Đủ 40 topic (`37` app/heartbeat + `3` Connect internal), `RF=3`, `ISR=3`, `min.ISR=2`; 2 topic Inventory `retention.ms=2592000000` (30 ngày); DLQ `retention.ms=2592000000` & `max.message.bytes=2097152`; Connect offsets 25 partitions `compact`. |
| **2. `MODE=drift-check` sạch (chỉ đọc)** | **PASS** | Exit `0`, chạy chỉ với admin credential (không cần mật khẩu 19 service), `0 sai lệch trên 40 topic`. |
| **3. Tiêm drift & tự vá (`incrementalAlterConfigs` + ACL)** | **PASS** | Sửa `t.inventory.stock.events.v1` về 7 ngày + xóa ACL `payment-outbox-receipts` → `drift-check` bắt đủ 2 lỗi (exit `2`) → `apply` vá cả 2 (exit `0`) → `drift-check` hậu kiểm trả exit `0`. |
| **4. Khóa mở rộng partition & diễn tập migration hot-key (1 → 6)** | **PASS** | `ALLOW_PARTITION_EXPANSION=false` chặn mở rộng (exit `2`); `ALLOW_PARTITION_EXPANSION=true` mở rộng 1 → 6 thành công (exit `0`); yêu cầu giảm 6 → 3 bị từ chối (exit `2`).<br/>• Phase A (1 partition): 1.000 produce / 1.000 consume & commit.<br/>• Phase B (6 partitions, Zipfian ~45% tải vào 3 hot key): 2.000 produce (`P0=341, P1=211, P2=440, P3=186, P4=237, P5=585`), **hot-key skew ratio `max/avg = 1.76`**.<br/>• Consumer resume: `P0` đọc tiếp từ offset **1000**, toàn bộ 5 partition mới `P1..P5` bắt đầu từ offset **0** (`earliest`); tổng cộng **3.000/3.000** bản ghi (0 mất), **50/50** key khớp revision cuối. |

### Kiểm thử hồi quy bổ sung
- `promtool test rules infra/observability/rules-test.yml` (`prom/prometheus:v2.55.1`): **SUCCESS**.
- `payment-service` (`mvn test -Dtest=!*IT` sau khi thêm `auto-offset-reset: earliest` & `concurrency`): **PASS** (116 tests, 0 failures, 0 errors).

### Giới hạn xác nhận
- Kiểm chứng cụm 3 broker chạy trên Docker local; cấu hình live của cụm staging/production thực tế vẫn cần chạy bước `MODE=drift-check` với endpoint & credential thật của môi trường trước khi áp dụng ở Bước 9–10.
