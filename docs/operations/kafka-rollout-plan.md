# Kế hoạch Rollout Sản phẩm & Cổng Rollback — Kafka Event Pipeline (Bước 10)

Tài liệu này quy định lộ trình triển khai tuần tự **4 Wave** từ staging lên production cho toàn bộ cải tiến kiến trúc Kafka & Event Pipeline (Bước 1–9), kèm tiêu chí **Go/No-Go**, điều kiện **Stop-the-Line**, và quy trình **Rollback an toàn** cho từng Wave.

- **Chính sách GitOps & Expand-Contract đi kèm:** [kafka-gitops-policy.md](kafka-gitops-policy.md)
- **Runbook xử lý sự cố vận hành:** [kafka-runbooks.md](kafka-runbooks.md)
- **Chỉ mục bằng chứng Bước 1–10:** [kafka-roadmap-signoff.md](kafka-roadmap-signoff.md)

---

## 0. Cổng điều kiện tiên quyết (Pre-Rollout Staging Sign-off Gate)

Trước khi bắt đầu Wave 1 trên production, toàn bộ điều kiện sau phải đạt **PASS** và có bằng chứng lưu trữ:

| Hạng mục kiểm tra | Trạng thái hiện tại (Docker local) | Yêu cầu bắt buộc trên cụm Staging thật |
|---|---|---|
| **Unit & Integration Regression (9 services)** | PASS (`payment` 116, `search` 280, `order` 99, `inventory` 42, `product` 119, `promotion` 59, `notification` `-race`, `user`, `cart`) | PASS xanh trên CI `main` |
| **Prometheus Alert Rules** (`infra/observability/rules.yml`) | PASS (`promtool test rules` 100%) | Verify Alertmanager receiver thực tế (Slack/PagerDuty) |
| **Step 8 Governance & Hot-Key Partition Drill** | PASS 4/4 kịch bản ([báo cáo](../performance/kafka-step8-config-migration-2026-12-07.md)) | Chạy `KafkaInit MODE=drift-check` exit `0` trên cụm staging |
| **Step 9 Mixed-Workload & 6 Chaos Drills** | PASS Part A (`Drain=7.81s`, `Reserve p95=89.92ms`, `0x503`) + 6/6 Chaos Drills ([báo cáo](../performance/kafka-step9-staging-rehearsal-2026-12-07.md)) | Chạy lại bài **soak 30–60 phút** trên cụm staging đa node (ổ NVMe độc lập cho từng broker) để ký duyệt I/O đĩa & cross-AZ failover trước Wave 4 |
| **Static Governance CI Validator** | PASS (`scripts/ops/validate_kafka_governance.py`) | Bắt buộc xanh trên mọi PR & release candidate |

---

## 1. Tổng quan 4 Wave triển khai

```mermaid
flowchart LR
  W0["Pre-Rollout\nStaging Soak & Drift=0"] --> W1["Wave 1\nObservability, ACL/Config,\nExpand DB Migrations & Connect HA"]
  W1 -->|"Gate 1: 24h ổn định"| W2["Wave 2\nReliability & Sync-Path Code\n(Steps 2, 3, 7 - giữ nguyên partition)"]
  W2 -->|"Gate 2: 24–48h ổn định"| W3["Wave 3\nConsumer Concurrency & Coalesce\n(Steps 4–6 - trên partition hiện tại)"]
  W3 -->|"Gate 3: 48h ổn định + Staging Soak"| W4["Wave 4\nHot-Key Partition Expansion\n(Cửa sổ bảo trì - không được shrink)"]
```

**Nguyên tắc bất biến:**
1. **Không bao giờ trộn** thay đổi partition với thay đổi code/schema trong cùng một lần deploy.
2. **Wave 1–3 đều có thể rollback** bằng cách hạ image/env flag mà không mất dữ liệu (nhờ schema expand tương thích ngược và trigger bảo vệ ở DB).
3. **Wave 4 là thao tác một chiều (no-shrink):** Kafka cấm giảm số partition của topic hiện có; chỉ được chạy sau khi Wave 1–3 đã chạy ổn định trên production và có cửa sổ drain xác nhận lag = 0.

---

## 2. Chi tiết từng Wave, Go/No-Go Gate & Rollback

### Wave 1 — Observability, Governance, Expand DB Migrations & Kafka Connect HA

**Mục tiêu:** Dựng đủ mắt thần (metrics/alerts), khóa hàng rào governance, chuẩn bị schema tương thích ngược và nâng Kafka Connect lên HA multi-worker **trước khi** chạm vào ứng dụng.

**Trình tự thực thi:**
1. **Observability & Alerting:**
   - Triển khai [rules.yml](../../infra/observability/rules.yml) (nhóm `kafka-event-pipeline-recording` và 8 alert `kafka-event-pipeline-alerts`).
   - Xác minh `kafka-exporter`, `cdc-monitor`, PostgreSQL exporter đều `up == 1` và các metric mới scrape được trên Prometheus.
2. **Kafka Governance & ACLs (chưa tăng partition):**
   - Chạy `KafkaInit` ở chế độ chỉ đọc `MODE=drift-check` (dùng admin credentials từ secret riêng) để ghi nhận sai lệch hiện tại so với [topics.staging.txt](../../infra/kafka/topics.staging.txt) / [topics.production.txt](../../infra/kafka/topics.production.txt) và [acls.txt](../../infra/kafka/acls.txt).
   - Chạy `KafkaInit` với `MODE=apply` và **`ALLOW_PARTITION_EXPANSION=false`** (mặc định an toàn) để cập nhật `retention.ms`, `retention.bytes`, `max.message.bytes`, `min.insync.replicas=2`, `unclean.leader.election.enable=false`, tạo 3 topic nội bộ Connect (`RF=3`, `compact`) và cấp đủ ACL (`payment-outbox-receipts`, `promotion-outbox-receipts`, `inventory-service` verifier Read/Describe, DLQ Write).
   - Xác minh lại `MODE=drift-check` thoát `0`.
   - Triển khai CronJob kiểm tra drift định kỳ [kafka-drift-check-cronjob.yaml](../../deploy/k8s/infra/kafka-drift-check-cronjob.yaml).
3. **Expand-Only DB Migrations (tương thích ngược với binary cũ):**
   - `inventory-service`: V3 (`export_retention.kafka_verified_sequence`), V6 (checkpoint/evidence/verifier status).
   - `payment-service` & `promotion-service`: V4 (`debezium_heartbeat`). Bằng chứng Kafka delivery nằm ở V5 của Payment và V6 của Promotion (`outbox_delivery_receipts`, `cdc_replay_request_id`, trigger `trg_protect_unobserved_outbox`, hàm `public.request_outbox_replay`).
   - `notification-service`: `006_outbox_lease.up.sql` (thêm cột nullable `claimed_by`, `claimed_until`, `publish_attempts`, `last_error`).
   - Xác minh service bản cũ vẫn đọc/ghi bình thường sau migration.
4. **Kafka Connect HA (3 replicas):**
   - Áp dụng [kafka-connect-ha.patch.yaml](../../deploy/k8s/infra/kafka-connect-ha.patch.yaml) (`replicas: 3`, `RF=3` internal topics, `CONNECT_PRODUCER_ENABLE_IDEMPOTENCE=true`, `CONNECT_SCHEDULED_REBALANCE_MAX_DELAY_MS=15000`).
   - Đăng ký lại connector config Debezium 3.0 mới (có `heartbeat.action.query` + `dropHeartbeat` SMT + `snapshot.mode=no_data`).

**Cổng Go/No-Go (soak tối thiểu 24 giờ):**
- `KafkaUnderReplicatedPartitions == 0`, `OutboxConnectorNotRunning == 0`, `OutboxMonitorFailed == 0`.
- `pg_replication_slots_custom_unsafe == 0`, tất cả slot đang `active = true` và `confirmed_flush_lsn` tiến đều.
- `KafkaInit MODE=drift-check` exit `0`.

**Rollback Wave 1:**
- Nếu Connect HA lỗi: hạ `replicas` về cấu hình trước (giữ nguyên internal topics `RF=3`).
- Không cần revert các cột/bảng expand DB (an toàn với binary cũ); chỉ gỡ alert mới nếu gây nhiễu sai cấu hình.

---

### Wave 2 — Reliability & Sync-Path Decoupling (Steps 2, 3, 7 — Giữ nguyên số Partition)

**Mục tiêu:** Loại bỏ mọi điểm mất dữ liệu âm thầm (DLQ fail, trimmer xóa sớm) và cắt đứt nghẽn cổ chai trên đường đồng bộ (PG TX giữ qua Kafka, webhook treo vô hạn, Cart relay tuần tự).

**Trình tự rollout từng service (canary/rolling từng nhóm, theo dõi 30–60 phút giữa mỗi nhóm):**
1. **Nhóm 2A — DLQ Offset Hold (Step 2):**
   - `user-service` & `notification-service` (bản mới có `user_kafka_dlq_publish_total` / `notification_kafka_dlq_publish_total`, giữ source offset khi DLQ fail, gắn đủ header `x-dlq-source-*`).
2. **Nhóm 2B — CDC Evidence & Retention Guards (Step 3):**
   - `inventory-service` với `INVENTORY_OUTBOX_VERIFIER_ENABLED=true`: chờ `OutboxVerifier` bootstrap xong lịch sử còn giữ trên Kafka và `kafka_verified_sequence` bắt kịp `max(published_event.sequence)`.
   - `payment-service` & `promotion-service`: bật `OutboxReceiptListener` (`auto-offset-reset=earliest`, `payment-outbox-receipts` / `promotion-outbox-receipts`) để ghi receipt vào `outbox_delivery_receipts` trước khi trimmer dọn bản ghi cũ.
3. **Nhóm 2C — Sync-Path Decoupling (Step 7):**
   - `notification-service`: bật 3-phase lease outbox poller (`NOTIFICATION_OUTBOX_PUBLISHER=poller`, không còn giữ PG transaction qua lời gọi Kafka).
   - `payment-service`: bật timeout publish webhook 3s (`PAYMENT_WEBHOOK_PUBLISH_TIMEOUT_MS=3000`, trả `503 Retry-After` nhanh khi Kafka trục trặc trong khi vẫn lưu durable `webhook_logs` cho `WebhookRetryScanner`).
   - `cart-service`: bật `CART_OUTBOX_RELAY_CONCURRENCY=8` (per-bucket worker pool, giữ nguyên thứ tự theo key).
   - `inventory-service`: giữ nguyên cô lập đường Reserve API khỏi CDC/outbox.

**Cổng Go/No-Go (soak 24–48 giờ):**
- `KafkaDlqPublishFailure == 0`, `OutboxVerifierFailed == 0`, `OutboxVerifierUnavailable == 0`, `KafkaOutboxReceiptLagHigh == 0`.
- `PaymentWebhookKafkaPublishFailures == 0`, `payment:webhook_kafka_publish_latency_seconds:p99_5m < 1.0s`.
- `NotificationOutboxBacklogAge == 0` và `pg_stat_activity` trên `notification_db` không có phiên `idle in transaction > 500ms`.
- Inventory Reserve API: `p95 ≤ 200ms`, `p99 ≤ 500ms`, `HTTP 503 == 0`.

**Rollback Wave 2:**
- Rollback Deployment image từng service về tag trước đó (thứ tự ngược: 2C → 2B → 2A).
- Trigger `trg_protect_unobserved_outbox` ở Wave 1 vẫn bảo vệ bản ghi outbox chưa có receipt ngay cả khi binary `payment-service`/`promotion-service` cũ chạy lại.
- Với `notification-service`: nếu rollback về bản cũ, chạy SQL dọn lease `UPDATE outbox SET claimed_by = NULL, claimed_until = NULL WHERE published_at IS NULL;` để không còn hàng bị khóa lease.

---

### Wave 3 — Consumer Concurrency & Search Throughput Scaling (Steps 4–6 — Trên Partition Hiện Tại)

**Mục tiêu:** Tăng thông lượng tiêu thụ và loại bỏ Head-of-Line blocking trên số partition hiện hữu trước khi chạm vào topology partition.

**Trình tự rollout:**
1. **`search-service`:**
   - Triển khai bản tích hợp Step 4/5/7 (hot-product batch coalescing cho `t.review.events`, revision CAS chống ghi đè ngược, chống skeleton doc).
   - Nâng dần `SEARCH_KAFKA_CONCURRENCY` (ví dụ `1 → 3` sao cho `replicas × concurrency ≤ partitions` của topic tương ứng).
2. **`order-service`:**
   - Triển khai bản tích hợp Step 6 (`ORDER_KAFKA_PAYMENT_CONCURRENCY=3`, manual ack `MANUAL_IMMEDIATE`, dedup `order_consumed_events`, xử lý song song các đơn độc lập tránh HoL row-lock).
3. **`payment-service`:**
   - Cấu hình `PAYMENT_KAFKA_LISTENER_CONCURRENCY` khớp với số partition `t.payment.webhooks.raw` (mặc định an toàn `1`, nâng lên `<= partitions / replicas`).

**Cổng Go/No-Go (soak 48 giờ bao phủ ít nhất 1 khung giờ cao điểm):**
- `KafkaPartitionLagHigh == 0`, `KafkaPartitionSkewDetected == 0`.
- Elasticsearch: `0` skeleton docs, không tăng `409 version_conflict` ngoài dự kiến, CPU/heap ES < 70%.
- PostgreSQL `order_service`: `deadlock_count == 0`, connection pool utilization < 75%.
- Kiểm tra tỷ lệ `replicas × concurrency <= topic_partitions` (không dư thừa consumer idle gây rebalance vô ích).

**Rollback Wave 3:**
- Rollback tức thì bằng cấu hình env (`SEARCH_KAFKA_CONCURRENCY=1`, `ORDER_KAFKA_PAYMENT_CONCURRENCY=1`, `PAYMENT_KAFKA_LISTENER_CONCURRENCY=1`) hoặc rollback Deployment tag — không ảnh hưởng dữ liệu hay offset.

---

### Wave 4 — Hot-Key Partition Expansion (Cửa sổ bảo trì có kiểm soát)

**Điều kiện kích hoạt:** Chỉ chạy khi Wave 1–3 đã ổn định ≥ 48h trên production **VÀ** bài soak staging đa node đã ký duyệt **VÀ** tải thực tế/dự báo cần nâng partition lên mức [topics.production.txt](../../infra/kafka/topics.production.txt) (ví dụ `t.product.events` 6→12, `t.inventory.stock.events.v1` 6→12, `t.payment.events.v2` 6→12, `t.order.events` 6→12, `t.cart.events` 8→16).

> [!CAUTION]
> **Thao tác một chiều (No-Shrink):** Kafka không cho phép giảm số partition sau khi mở rộng. Mở rộng partition làm thay đổi phép băm `hash(key) % N`, nên nếu không drain trước, hai event cùng key gửi ngay trước và sau thời điểm mở rộng có thể rơi vào 2 partition khác nhau và bị tiêu thụ lệch thứ tự.

**Quy trình 6 bước đã kiểm chứng thực tế ở Step 8 (`PartitionMigrationDrill.java`):**
1. **Chọn 1 topic nóng mỗi lần** (không mở rộng hàng loạt cùng lúc), thực hiện trong khung thấp điểm.
2. **Tạm dừng nguồn phát / Pause connector (hoặc bật chế độ bảo trì ngắn)** đối với topic mục tiêu.
3. **Drain hoàn toàn đến `lag == 0`** cho **tất cả** consumer group đọc topic đó (bao gồm consumer nghiệp vụ, receipt observer `*-outbox-receipts`, và `inventory-service` `OutboxVerifier` — xác nhận `kafka_verified_sequence == max(published_event.sequence)`).
4. **Chạy `KafkaInit` có chủ đích với tường minh cờ mở rộng:**
   - Cập nhật PR thay đổi số partition trong [topics.production.txt](../../infra/kafka/topics.production.txt).
   - Chạy Job `kafka-topics-init` một lần với `MODE=apply` và **`ALLOW_PARTITION_EXPANSION=true`**.
   - Ngay sau đó đưa mặc định manifest/Job về `ALLOW_PARTITION_EXPANSION=false` và chạy `MODE=drift-check` xác nhận exit `0`.
5. **Mở lại nguồn phát / Resume connector** và kiểm chứng `OutboxVerifier` tự động gán các partition mới với `bootstrap_gaps == 0` (đã chứng minh ở Step 8 Kịch bản 3).
6. **Scale `replicas × concurrency` của consumer** lên tương ứng số partition mới và giám sát 60 phút (`KafkaUnderReplicatedPartitions == 0`, `KafkaPartitionLagHigh == 0`, đối soát 3 tầng khớp 100%).

**Chiến lược xử lý nếu sự cố xảy ra sau Wave 4:**
- **KHÔNG** cố gắng xóa/tạo lại topic để thu nhỏ partition trên production.
- Nếu consumer gặp tải DB quá cao vì mở rộng concurrency sau khi tăng partition → hạ `concurrency` hoặc `replicas` xuống mức cũ (1 consumer thread vẫn đọc được nhiều partition an toàn).
- Nếu phát hiện vi phạm thứ tự nghiêm trọng trên một luồng nghiệp vụ chưa chịu được in-place expansion → chuyển sang chiến lược **V2 Topic Cutover** theo [kafka-gitops-policy.md §3](kafka-gitops-policy.md).

---

## 3. Ma trận Stop-the-Line & Tự động dừng Rollout

Bất kỳ điều kiện nào dưới đây xuất hiện trong giai đoạn rollout hoặc soak đều **DỪNG ROLLOUT NGAY LẬP TỨC** và thực thi Runbook tương ứng:

| Alert / Metric (`infra/observability/rules.yml`) | Ngưỡng Stop-the-Line | Hành động bắt buộc | Runbook |
|---|---|---|---|
| `KafkaUnderReplicatedPartitions` | `> 0` quá 2 phút | Dừng mọi thay đổi topic/broker; kiểm tra broker & đĩa | [RB-07](kafka-runbooks.md#rb-07--kafka-broker-outage-under-replicated-partitions--drift-remediation) |
| `OutboxConnectorNotRunning` | `== 0` (connector/task không RUNNING) | Dừng rollout Wave; kiểm tra Connect HA & PG slot | [RB-03](kafka-runbooks.md#rb-03--kafka-connect-ha-worker-crash-failed-task--failover) |
| `KafkaDlqPublishFailure` | `> 0` quá 2 phút | Dừng rollout; khôi phục DLQ topic/ACL trước khi chạm offset | [RB-02](kafka-runbooks.md#rb-02--dlq-publish-failure-offset-hold--manual-redrive) |
| `OutboxVerifierFailed` | `== 1` | Dừng rollout Inventory; **CẤM** reset checkpoint về latest | [RB-04](kafka-runbooks.md#rb-04--cdc-replication-slot-loss-wal-bloat--outbox-replay) |
| `PaymentWebhookKafkaPublishFailures` | `> 0` quá 2 phút | Kiểm tra broker ACK & `WebhookRetryScanner`; rollback nếu do cấu hình app | [RB-05](kafka-runbooks.md#rb-05--payment-webhook-kafka-timeout--http-503-storm) |
| `KafkaOutboxReceiptLagHigh` | `> 500` quá 10 phút | Kiểm tra ACL/assignment `*-outbox-receipts`; tạm hoãn Wave tiếp theo | [RB-04](kafka-runbooks.md#rb-04--cdc-replication-slot-loss-wal-bloat--outbox-replay) |
| `NotificationOutboxBacklogAge` | `> 30s` quá 5 phút | Kiểm tra lease poller & PG `idle in transaction`; rollback Wave 2C nếu tăng liên tục | [RB-06](kafka-runbooks.md#rb-06--notification-outbox-backlog-stale-lease--cart-stream-relay) |
| `KafkaPartitionLagHigh` / `KafkaPartitionSkewDetected` | `> 500` (5m) / skew `> 3x` (10m) | Triage hot-key hoặc consumer stall; hạ concurrency nếu DB nghẽn | [RB-01](kafka-runbooks.md#rb-01--partition-lag-high--hot-key-skew) |
| Inventory Reserve API SLO | `p95 > 200ms` hoặc `HTTP 503 > 0` | Rollback thay đổi đang triển khai ngay lập tức | [RB-01](kafka-runbooks.md#rb-01--partition-lag-high--hot-key-skew) |
