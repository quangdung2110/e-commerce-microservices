# Production Runbooks — Kafka & Event Pipeline (RB-01 → RB-07)

Bộ runbook xử lý sự cố vận hành chuẩn cho toàn bộ kiến trúc Kafka, Debezium CDC, Outbox/Receipt, DLQ và Sync-Path sau Steps 1–9. Mọi alert trong nhóm `kafka-event-pipeline-alerts` và `cdc-outbox` của [infra/observability/rules.yml](../../infra/observability/rules.yml) đều ánh xạ trực tiếp vào mục tương ứng bên dưới.

## Bảng ánh xạ nhanh Alert → Runbook

| Alert (`infra/observability/rules.yml`) | Mức độ | Owner | Runbook |
|---|---|---|---|
| `KafkaPartitionLagHigh`, `KafkaPartitionSkewDetected` | warning | backend | [RB-01](#rb-01--partition-lag-high--hot-key-skew) |
| `KafkaDlqPublishFailure` | **critical** | backend | [RB-02](#rb-02--dlq-publish-failure-offset-hold--manual-redrive) |
| `OutboxConnectorNotRunning`, `OutboxMonitorFailed` | **critical** | platform | [RB-03](#rb-03--kafka-connect-ha-worker-crash-failed-task--failover) |
| `KafkaOutboxReceiptLagHigh`, `OutboxVerifierFailed`, `OutboxRetentionPaused` | warning/critical | backend | [RB-04](#rb-04--cdc-replication-slot-loss-wal-bloat--outbox-replay) |
| `PaymentWebhookKafkaPublishSlow`, `PaymentWebhookKafkaPublishFailures` | warning/**critical** | backend | [RB-05](#rb-05--payment-webhook-kafka-timeout--http-503-storm) |
| `NotificationOutboxBacklogAge` | warning | backend | [RB-06](#rb-06--notification-outbox-backlog-stale-lease--cart-stream-relay) |
| `KafkaUnderReplicatedPartitions`, CronJob `kafka-drift-check` failed | **critical** | platform | [RB-07](#rb-07--kafka-broker-outage-under-replicated-partitions--drift-remediation) |

---

## RB-01 — Partition Lag High & Hot-Key Skew

- **Alerts:** `KafkaPartitionLagHigh` (`lag > 500` trong 5m), `KafkaPartitionSkewDetected` (`skew_ratio > 3` & `max_lag > 500` trong 10m)
- **Owner:** backend | **Severity:** warning

### 1. Chẩn đoán nhanh (< 2 phút)
```bash
# Kiểm tra lag chi tiết từng partition của consumer group đang cảnh báo
kubectl -n data exec -it deploy/kafka -- kafka-consumer-groups \
  --bootstrap-server kafka.data.svc.cluster.local:9092 \
  --command-config /etc/kafka/admin.properties \
  --describe --group <consumer-group>

# Xem tình trạng pod & log lỗi/retry của consumer tương ứng
kubectl -n ecommerce get pods -l app=<service-name>
kubectl -n ecommerce logs -l app=<service-name> --tail=100 | grep -E "ERROR|WARN|rebalance|timeout|lock"
```

### 2. Cây quyết định nguyên nhân
1. **Lag tăng đều trên mọi partition:**
   - Downstream đang chậm (Elasticsearch `_bulk` chậm, PostgreSQL CPU/lock cao, hoặc `search-service`/`order-service` thiếu replica).
   - Kiểm tra ES `_nodes/stats/indices` và PG `pg_stat_activity` (`wait_event_type = 'Lock'`).
   - Nếu `active_consumers < topic_partitions`, tăng `replicas` hoặc `CONCURRENCY` (giữ `replicas * concurrency <= partitions`).
2. **Lag chỉ dồn vào đúng 1 partition (`KafkaPartitionSkewDetected`):**
   - **Trường hợp A — Poison record / DLQ bị giữ offset:** Kiểm tra xem `KafkaDlqPublishFailure` có đang fire cùng lúc không → chuyển ngay sang [RB-02](#rb-02--dlq-publish-failure-offset-hold--manual-redrive).
   - **Trường hợp B — Row-lock nóng ở DB (ví dụ 1 `order_id` bị khóa):** Kiểm tra `pg_locks` / `pg_stat_activity` trên `order_service`; với Step 6 `concurrency=3`, các partition khác vẫn phải đang tiến bình thường (xem Drill 9.4).
   - **Trường hợp C — Hot-key tự nhiên (`product_id` trên `t.review.events` hoặc SKU flash-sale trên `t.inventory.stock.events.v1`):**
     - `t.review.events`: kiểm tra cơ chế batch-coalescing của `search-service` có đang hoạt động (`search_review_coalesced_total`). **KHÔNG** đổi partition key khỏi `product_id`.
     - Nếu hot-key duy trì vượt công suất partition trong nhiều ngày: lập kế hoạch mở rộng partition theo **Wave 4** ([kafka-rollout-plan.md](kafka-rollout-plan.md#wave-4--hot-key-partition-expansion-cửa-sổ-bảo-trì-có-kiểm-soát)).

### 3. Xác nhận đóng sự cố
- `kafka:consumergroup_lag_partition:max` giảm về `< 50` và xu hướng ổn định `0`.
- Inventory Reserve API `p95 <= 200ms`, `HTTP 503 == 0`.

---

## RB-02 — DLQ Publish Failure, Offset Hold & Manual Redrive

- **Alerts:** `KafkaDlqPublishFailure` (`rate(notification_kafka_dlq_publish_total{outcome="failed"}[5m]) > 0` hoặc `user_kafka_dlq_publish_total{outcome="failed"} > 0` trong 2m)
- **Owner:** backend | **Severity:** **critical**

### Cơ chế thiết kế (Step 2)
`user-service` và `notification-service` **cố ý giữ nguyên source offset** (không commit, không bỏ qua record lỗi) cho tới khi broker xác nhận (ACK) việc ghi vào topic `*.dlq`. Nhờ đó không bao giờ xảy ra mất event âm thầm, nhưng partition chứa poison record sẽ dừng lại cho tới khi DLQ hoạt động lại.

### 1. Chẩn đoán nhanh
```bash
# 1. Xem nguyên nhân từ chối DLQ trong log service (ACL, topic missing, broker unavailable, message too large)
kubectl -n ecommerce logs -l app=<user-service|notification-service> --tail=50 | grep -i "DLQ publish failed"

# 2. Chạy drift-check chỉ đọc để phát hiện thiếu topic DLQ hoặc thiếu Write ACL
kubectl -n data create job --from=cronjob/kafka-drift-check drift-triage-$(date +%s)
kubectl -n data logs job/drift-triage-...
```

### 2. Khắc phục việc chặn DLQ
- **Thiếu Write ACL hoặc thiếu topic `*.dlq`:** Kiểm tra [infra/kafka/acls.txt](../../infra/kafka/acls.txt) và chạy `KafkaInit MODE=apply` (`ALLOW_PARTITION_EXPANSION=false`) để khôi phục ACL/topic. Service sẽ tự động retry mỗi `5s` (`user-service`) / backoff (`notification-service`), đẩy poison record vào DLQ và tự xả các bản ghi hợp lệ đi sau trên cùng partition (đã kiểm chứng ở Drill 9.5).
- **Lỗi `RecordTooLargeException`:** Xác nhận `max.message.bytes >= 2097152` (2 MiB) trên topic `*.dlq` qua `topics.*.txt`.
- **Lỗi broker/ISR:** Xử lý theo [RB-07](#rb-07--kafka-broker-outage-under-replicated-partitions--drift-remediation) trước.

### 3. Kiểm tra & Manual Redrive bản ghi trong DLQ (sau khi đã sửa root-cause)
1. **Đọc mẫu record & header metadata** (bắt buộc kiểm tra `x-dead-letter-reason`, `x-dlq-source-topic`, `x-dlq-consumer-group`, `x-dlq-source-partition`, `x-dlq-source-offset`):
   ```bash
   kubectl -n data exec -it deploy/kafka -- kafka-console-consumer \
     --bootstrap-server kafka.data.svc.cluster.local:9092 \
     --consumer.config /etc/kafka/admin.properties \
     --topic <source-topic>.dlq --from-beginning --max-messages 10 \
     --property print.key=true --property print.headers=true --property print.offset=true
   ```
2. **Sửa nguyên nhân gốc** (schema/payload/bug downstream) và deploy bản sửa lỗi trước khi redrive.
3. **Redrive có kiểm soát:** Đẩy lại đúng bản ghi hợp lệ về `<source-topic>` **giữ nguyên key gốc** và **giữ các header `x-dlq-source-topic` + `x-dlq-consumer-group`** để consumer ghi nhận metric `*_kafka_dlq_redrive_total`.
4. **CẤM:**
   - **CẤM** tự ý `kafka-consumer-groups --reset-offsets --to-latest` để làm tắt alert khi chưa hiểu bản ghi bị bỏ qua là gì.
   - **CẤM** bật vòng lặp auto-redrive tự động từ DLQ về source topic (gây poison loop).

---

## RB-03 — Kafka Connect HA Worker Crash, Failed Task & Failover

- **Alerts:** `OutboxConnectorNotRunning` (`cdc_connector_running == 0` trong 1m), `OutboxMonitorFailed`
- **Owner:** platform | **Severity:** **critical**

### 1. Chẩn đoán nhanh
```bash
# Kiểm tra trạng thái tất cả pod Kafka Connect (HA yêu cầu >= 2 worker Ready)
kubectl -n data get pods -l app=kafka-connect -o wide

# Kiểm tra trạng thái toàn bộ connector và task qua REST API nội bộ
kubectl -n data exec -it deploy/kafka-connect -- sh -c \
  'for c in $(curl -sf http://127.0.0.1:8083/connectors | tr -d "[]\"" | tr "," " "); do echo "=== $c ==="; curl -sf http://127.0.0.1:8083/connectors/$c/status; echo; done'
```

### 2. Xử lý theo trạng thái
1. **1 trong 3 Connect pod bị Crash/Evicted:**
   - Nhờ `CONNECT_SCHEDULED_REBALANCE_MAX_DELAY_MS=15000` (từ Drill 9.2), task sẽ tự failover sang worker sống trong vòng **~5–20 giây**.
   - Nếu sau > 60 giây task chưa failover: kiểm tra xem `product-service-connect-{configs,offsets,status}` có `URP > 0` không ([RB-07](#rb-07--kafka-broker-outage-under-replicated-partitions--drift-remediation)), kiểm tra `CONNECT_REST_ADVERTISED_HOST_NAME=$(POD_IP)` và NetworkPolicy port `8083` giữa các pod Connect.
2. **Connector hoặc Task ở trạng thái `FAILED`:**
   - Đọc `trace` trong `/connectors/<name>/status` (thường là lỗi kết nối PG, lỗi slot bị drop, hoặc lỗi quyền SCRAM/ACL).
   - Nếu do mạng/PG chập chờn đã tự hồi phục: restart đúng task bị lỗi:
     ```bash
     kubectl -n data exec -it deploy/kafka-connect -- \
       curl -sf -X POST http://127.0.0.1:8083/connectors/<connector-name>/tasks/0/restart
     ```
   - Nếu báo `replication slot "<slot>" does not exist` hoặc `WAL segment has already been removed` → chuyển ngay sang [RB-04](#rb-04--cdc-replication-slot-loss-wal-bloat--outbox-replay).
3. **Lưu ý vận hành khi cần dừng connector để bảo trì PG slot:**
   - Trên Debezium 3.0 / Kafka Connect 3.5+, dùng **`PUT /connectors/<name>/stop`** (không dùng `/pause` vì `/pause` không đóng kết nối PostgreSQL replication slot — bài học thực tế từ Drill 9.6), sau đó dùng **`PUT /connectors/<name>/resume`** để khởi chạy lại.

### 3. Xác nhận đóng sự cố
- Tất cả connector & task `state == "RUNNING"`, `cdc_connector_running == 1`.
- Truy vấn `pg_replication_slots`: `active == true` và `confirmed_flush_lsn` tăng sau mỗi heartbeat.

---

## RB-04 — CDC Replication Slot Loss, WAL Bloat & Outbox Replay

- **Alerts:** `KafkaOutboxReceiptLagHigh`, `OutboxVerifierFailed`, `OutboxVerifierUnavailable`, `OutboxVerifierBootstrapHistoryMissing`, `OutboxRetentionPaused`, `pg_replication_slots_custom_unsafe == 1`
- **Owner:** backend + platform | **Severity:** warning / **critical**

### 1. Kiểm tra trạng thái WAL & Replication Slots trên PostgreSQL
```sql
SELECT slot_name, database, active, wal_status,
       pg_size_pretty(pg_wal_lsn_diff(pg_current_wal_lsn(), restart_lsn)) AS retained_wal,
       pg_size_pretty(pg_wal_lsn_diff(pg_current_wal_lsn(), confirmed_flush_lsn)) AS flush_lag
FROM pg_replication_slots
ORDER BY pg_wal_lsn_diff(pg_current_wal_lsn(), restart_lsn) DESC;
```

### 2. Quy trình phục hồi theo service

#### A. Payment (`payment_service`) và Promotion (`promotion_service`)
Chi tiết đầy đủ ở [docs/observability/outbox-receipt-recovery.md](../observability/outbox-receipt-recovery.md). Tóm tắt quy trình an toàn (đã diễn tập Drill 9.6):
1. Xác minh consumer receipt (`payment-outbox-receipts` / `promotion-outbox-receipts`) đang chạy và `lag == 0` (nếu `KafkaOutboxReceiptLagHigh`, kiểm tra ACL `Read` trên topic + `Describe` group và DB latency trước).
2. Khi mất slot và phải tạo lại `payment_outbox_slot` / `promotion_outbox_slot` (`snapshot.mode=no_data`):
   - Trigger `trg_protect_unobserved_outbox` ở DB **tự động giữ lại** mọi bản ghi outbox chưa có receipt (kể cả quá hạn 30–45 ngày).
   - Xác định danh sách `event_id` thiếu receipt nằm trong khoảng sự cố:
     ```sql
     SELECT o.event_id, o.aggregate_id, o.created_at
     FROM public.outbox_events o
     WHERE NOT EXISTS (SELECT 1 FROM public.outbox_delivery_receipts r WHERE r.event_id = o.event_id)
     ORDER BY o.created_at;
     ```
   - Phát lại có kiểm soát theo đúng thứ tự bằng `public.request_outbox_replay(event_id, request_id)` (lưu lại `request_id` để idempotent khi retry).
   - Xác minh `outbox_delivery_receipts` ghi nhận receipt mới và downstream (`order_consumed_events` hoặc Product) đã áp dụng event.

#### B. Inventory (`inventory_service` — `OutboxVerifier` & `InventoryOutboxRecovery.java`)
Chi tiết đầy đủ ở [docs/observability/runbook.md §Inventory outbox verification and replay](../observability/runbook.md#inventory-outbox-verification-and-replay):
1. Kiểm tra trạng thái verifier trong `inventory_service`:
   ```sql
   SELECT (SELECT coalesce(max(sequence), 0) FROM published_event) AS max_seq,
          (SELECT kafka_verified_sequence FROM export_retention WHERE id = 1) AS verified_seq,
          (SELECT count(*) FROM outbox_verification_checkpoint WHERE bootstrap_offset > 0) AS bootstrap_gaps,
          (SELECT failure_kind FROM outbox_verification_status WHERE id = 1) AS failure_kind;
   ```
2. Dùng `scripts/ops/InventoryOutboxRecovery.java` chạy trong image `debezium/connect:3.0.0.Final`:
   - Bước 1: `audit <THROUGH_SEQUENCE>` (chỉ đọc DB, xem số row chưa có bằng chứng).
   - Bước 2: Pause connector (`PUT /connectors/inventory-outbox-connector/stop`), xác nhận verifier bắt kịp, rồi chạy `replay <THROUGH_SEQUENCE> --coordinated-recovery`.
   - Chỉ khi lịch sử Kafka thực sự bị mất/truncate và đã ghi nhận đầy đủ phạm vi: dừng verifier (`INVENTORY_OUTBOX_VERIFIER_ENABLED=false`) rồi chạy `resume-after-history-loss --acknowledge-history-loss`.
3. **CẤM:**
   - **CẤM** tự ý `UPDATE export_retention SET kafka_verified_sequence = ...` để chế tạo bằng chứng giao nhận.
   - **CẤM** xóa tay `outbox_events` / `published_event` hoặc tắt trigger `trg_protect_unobserved_outbox`.
   - **CẤM** để `max_slot_wal_keep_size` vô hạn khi 1 slot chết quá lâu làm đầy ổ PG — theo dõi `retained_wal` và khôi phục/recreate slot theo đúng quy trình trên trước khi chạm ngưỡng đĩa.

#### C. Order (`order_service`)

Sau khi khôi phục `order_outbox_slot`, kiểm tra group `order-outbox-receipt-observer`
trên cả hai topic. Dùng [runbook replay Order](../observability/outbox-receipt-recovery.md#order)
để đối chiếu event theo `(event_id, destination_topic)` trước khi phát lại.

---

## RB-05 — Payment Webhook Kafka Timeout / HTTP 503 Storm

- **Alerts:** `PaymentWebhookKafkaPublishSlow` (`p99 > 1.5s` trong 5m), `PaymentWebhookKafkaPublishFailures` (`outcome != "ok"` trong 2m)
- **Owner:** backend | **Severity:** warning / **critical**

### Cơ chế thiết kế (Step 7)
`StripeWebhookController` xác thực chữ ký HMAC, ghi durable vào bảng `webhook_logs` trên PostgreSQL **trước**, sau đó publish sang `t.payment.webhooks.raw` với timeout giới hạn **3 giây** (`PAYMENT_WEBHOOK_PUBLISH_TIMEOUT_MS=3000`). Khi Kafka chậm/sập, API trả **`503 Retry-After`** nhanh để không làm cạn Tomcat threads, trong khi `WebhookRetryScanner` tiếp tục đối soát các bản ghi trong `webhook_logs` khi Kafka hồi phục.

### 1. Chẩn đoán nhanh
```bash
# Kiểm tra sức khỏe Kafka brokers & ISR của t.payment.webhooks.raw
kubectl -n data exec -it deploy/kafka -- kafka-topics \
  --bootstrap-server kafka.data.svc.cluster.local:9092 \
  --command-config /etc/kafka/admin.properties \
  --describe --topic t.payment.webhooks.raw

# Kiểm tra log payment-service (timeout, NotEnoughReplicas, Authorization)
kubectl -n ecommerce logs -l app=payment-service --tail=100 | grep -E "webhook|kafka|503|timeout"
```

### 2. Khắc phục
1. Nếu `t.payment.webhooks.raw` có `ISR < 2` (`NotEnoughReplicasException`): khôi phục broker theo [RB-07](#rb-07--kafka-broker-outage-under-replicated-partitions--drift-remediation).
2. Nếu broker bình thường nhưng ack p99 tăng cao: kiểm tra disk I/O broker, network latency và trạng thái `payment-webhook-processor` (`auto-offset-reset=earliest`).
3. Sau khi Kafka hồi phục, xác minh `WebhookRetryScanner` đẩy hết các bản ghi `webhook_logs` chưa terminal và `payment-webhook-processor` drain lag về `0`.

### 3. Xác nhận đóng sự cố
- `PaymentWebhookKafkaPublishFailures == 0`, `payment:webhook_kafka_publish_latency_seconds:p99_5m < 0.5s`.
- Không còn webhook `PENDING` tồn đọng trong `webhook_logs`.

---

## RB-06 — Notification Outbox Backlog, Stale Lease & Cart Stream Relay

- **Alerts:** `NotificationOutboxBacklogAge` (`oldest_age > 30s` trong 5m)
- **Owner:** backend | **Severity:** warning

### 1. Chẩn đoán Notification 3-Phase Lease Outbox (`notification_db`)
```sql
-- Kiểm tra tổng số row chưa publish, số lease đang giữ và tuổi row cũ nhất
SELECT count(*) FILTER (WHERE published_at IS NULL) AS unpublished,
       count(*) FILTER (WHERE published_at IS NULL AND claimed_by IS NOT NULL) AS leased,
       count(*) FILTER (WHERE published_at IS NULL AND claimed_until < now()) AS expired_leases,
       now() - min(created_at) FILTER (WHERE published_at IS NULL) AS oldest_age
FROM outbox;

-- Xác nhận KHÔNG có phiên idle in transaction giữ lâu > 500ms (hàng rào Step 7)
SELECT pid, state, now() - xact_start AS xact_age, left(query, 120)
FROM pg_stat_activity
WHERE datname = 'notification_db' AND state = 'idle in transaction'
  AND clock_timestamp() - xact_start > interval '500 milliseconds';
```
- **Nếu `unpublished > 0` và `expired_leases > 0` tăng dần:** Kiểm tra log `notification-service` (role `track`/outbox poller) xem có lỗi Kafka publish (`last_error` trong bảng `outbox`) hoặc pod crash trước khi confirm lease. Lease hết hạn (`claimed_until < now()`) sẽ được poller tự động reclaim ở chu kỳ kế tiếp sau khi Kafka khỏe lại.
- **Nếu xuất hiện `idle in transaction > 500ms`:** Dấu hiệu regression giữ TX qua network RPC → kiểm tra cấu hình `NOTIFICATION_OUTBOX_PUBLISHER=poller` và mở ticket P1 ngay.

### 2. Chẩn đoán Cart 8-Worker Redis Stream Relay (`cart-service`)
```bash
# Kiểm tra chiều dài stream chờ trên 64 bucket Redis (ví dụ kiểm tra 5 bucket mẫu)
kubectl -n data exec -it deploy/redis -- redis-cli -a "$REDIS_PASSWORD" XLEN cart:outbox:bucket:0
kubectl -n ecommerce logs -l app=cart-service --tail=100 | grep -E "relay|trimmer|ERROR|WARN"
```
- Xác nhận `CART_OUTBOX_RELAY_CONCURRENCY=8`, số partition `t.cart.events` ≥ 8, và `cart-service` có Write ACL vào `t.cart.events`.

---

## RB-07 — Kafka Broker Outage, Under-Replicated Partitions & Drift Remediation

- **Alerts:** `KafkaUnderReplicatedPartitions` (`URP > 0` quá 2m), hoặc CronJob `kafka-drift-check` thất bại (`KubeJobFailed`)
- **Owner:** platform | **Severity:** **critical**

### 1. Xử lý Under-Replicated Partitions (`URP > 0`)
```bash
# Liệt kê chính xác các partition đang under-replicated và broker offline
kubectl -n data exec -it deploy/kafka -- kafka-topics \
  --bootstrap-server kafka.data.svc.cluster.local:9092 \
  --command-config /etc/kafka/admin.properties \
  --describe --under-replicated-partitions

kubectl -n data get pods -l app=kafka -o wide
```
- **1/3 broker sập (`RF=3`, `min.ISR=2`):** Hệ thống vẫn **tiếp nhận ghi bình thường** (đã chứng minh ở Drill 9.1). Tập trung khôi phục broker bị sập (disk full, OOM, PVC mount, node reboot) **ngay lập tức** trước khi broker thứ 2 gặp sự cố (khi ISR < 2, producer `acks=all` sẽ từ chối ghi).
- **Nếu đĩa broker gần đầy (`> 80%`):** Kiểm tra dung lượng từng topic (`kafka-log-dirs --describe`), xác minh `retention.bytes` của `topics.production.txt` đã được áp dụng; **KHÔNG** tắt `unclean.leader.election.enable=false` (gây mất dữ liệu đã commit).
- Sau khi broker sống lại, chờ ISR tự đồng bộ về `URP == 0` (ở Drill 9.1 mất ~30–40s cho tải diễn tập; production phụ thuộc dung lượng backlog đĩa).

### 2. Xử lý khi CronJob `kafka-drift-check` báo lỗi (Drift Detected)
1. Đọc log Job `kafka-drift-check` bị lỗi để xem chính xác mục nào lệch (`MISSING TOPIC`, `PARTITION MISMATCH`, `CONFIG DRIFT`, `MISSING ACL`, `URP > 0`).
2. **Phân loại sai lệch:**
   - Nếu do ai đó sửa thủ công ngoài Git trên broker: khôi phục về trạng thái chuẩn bằng `KafkaInit MODE=apply` (`ALLOW_PARTITION_EXPANSION=false`).
   - Nếu do thay đổi hợp lệ trong sự cố P1: mở PR cập nhật `infra/kafka/topics.{staging,production}.txt` hoặc `infra/kafka/acls.txt` (qua CI `validate_kafka_governance.py`) rồi áp dụng qua GitOps.
   - Nếu là `PARTITION MISMATCH` mà mong muốn > thực tế: **KHÔNG** bật bừa `ALLOW_PARTITION_EXPANSION=true` — thực hiện đúng quy trình Drain 6 bước của [Wave 4](kafka-rollout-plan.md#wave-4--hot-key-partition-expansion-cửa-sổ-bảo-trì-có-kiểm-soát).
3. Chạy lại `kafka-drift-check` bằng tay và xác nhận exit **`0`** trước khi đóng sự cố.
