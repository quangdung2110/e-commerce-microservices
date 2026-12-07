# Chính sách GitOps, Expand-Contract & Quản trị Drift Kafka (Bước 10)

Tài liệu này định nghĩa chuẩn quản trị **Single Source of Truth (SSoT)** và quy tắc **Expand-Contract** cho mọi thay đổi liên quan tới Kafka topic, ACL, schema outbox/inbox và kết nối CDC trên môi trường dev, staging và production.

---

## 1. Nguồn sự thật duy nhất (Single Source of Truth)

Mọi cấu hình Kafka bắt buộc đi qua Git và được áp dụng duy nhất bằng [KafkaInit.java](../../infra/kafka/KafkaInit.java):

| Thành phần | File chuẩn trong Git | Môi trường áp dụng |
|---|---|---|
| **Topic local / Compose** | [infra/kafka/topics.txt](../../infra/kafka/topics.txt) | Local Dev (`RF=1`) |
| **Topic Staging** | [infra/kafka/topics.staging.txt](../../infra/kafka/topics.staging.txt) | Staging (`>= 3 brokers`, `RF=3`, `min.ISR=2`) |
| **Topic Production** | [infra/kafka/topics.production.txt](../../infra/kafka/topics.production.txt) | Production (`>= 3 brokers`, `RF=3`, `min.ISR=2`, có `retention.bytes`) |
| **SCRAM Principal & ACLs** | [infra/kafka/acls.txt](../../infra/kafka/acls.txt) | Toàn bộ môi trường |
| **Kafka Connect HA Overlay** | [deploy/k8s/infra/kafka-connect-ha.patch.yaml](../../deploy/k8s/infra/kafka-connect-ha.patch.yaml) | Staging & Production (`replicas >= 2`, `RF=3`, rebalance delay `15s`) |
| **Runtime Drift Detector** | [deploy/k8s/infra/kafka-drift-check-cronjob.yaml](../../deploy/k8s/infra/kafka-drift-check-cronjob.yaml) | Staging & Production (chạy chỉ đọc mỗi 6 giờ) |
| **Static Policy CI Gate** | [scripts/ops/validate_kafka_governance.py](../../scripts/ops/validate_kafka_governance.py) | Mọi Pull Request & nhánh `main` (chạy trong `.github/workflows/ci.yml`) |

---

## 2. Các thao tác BỊ CẤM tuyệt đối (Hard Prohibitions)

Những hành động sau bị chặn bởi mã nguồn (`KafkaInit.java`), CI (`validate_kafka_governance.py`) hoặc quy trình review:

1. **Cấm sửa topic/ACL thủ công ngoài Git:** Không chạy trực tiếp `kafka-topics --alter`, `kafka-configs --alter`, hay `kafka-acls --add/--remove` trên staging/production trừ trường hợp xử lý sự cố P1 (sau đó bắt buộc đồng bộ lại vào Git và chạy `MODE=drift-check` exit `0` trong vòng 24 giờ).
2. **Cấm `auto.create.topics.enable=true`:** Broker phải tắt auto-create; mọi topic phải được khai báo tường minh trong `topics.*.txt`.
3. **Cấm thu nhỏ partition (Partition Shrink):** `KafkaInit.java` luôn từ chối và thoát mã lỗi **`2`** nếu số partition mong muốn nhỏ hơn số partition thực tế. CI validator cũng chặn nếu `production < staging` hoặc `staging < dev`.
4. **Cấm mở rộng partition âm thầm:** `ALLOW_PARTITION_EXPANSION` mặc định là **`false`**. Nếu số partition mong muốn lớn hơn thực tế khi cờ là `false`, `KafkaInit` thoát mã lỗi **`2`** để buộc thực thi đúng quy trình Wave 4 Drain.
5. **Cấm giảm độ bền dữ liệu (Durability Regression):** Trên staging & production, mọi topic bắt buộc có `RF >= 3`, `min.insync.replicas >= 2`, và `unclean.leader.election.enable=false`.
6. **Cấm thiếu hàng rào đĩa trên Production:** Mọi topic non-compact trong `topics.production.txt` bắt buộc khai báo `retention.bytes` để tránh sự cố bão ghi làm đầy ổ đĩa broker.
7. **Cấm DLQ ngắn hạn hoặc nhỏ hơn payload gốc:** Mọi topic `*.dlq` bắt buộc có `retention.ms >= 2592000000` (30 ngày) và `max.message.bytes >= 2097152` (2 MiB) để chứa thêm các header `x-dlq-source-*` của Bước 2.
8. **Cấm dùng `kafka-credentials` (full service passwords) cho Job drift-check:** CronJob `MODE=drift-check` chỉ đọc và chỉ được mount `SCRAM_ADMIN_USERNAME` / `SCRAM_ADMIN_PASSWORD` từ secret riêng (`kafka-admin-credentials`).

---

## 3. Quy tắc Expand-Contract cho 3 loại thay đổi rủi ro cao

### 3.1. Thay đổi Topic & ACL
- **Pha Expand (PR 1 — trước khi deploy code mới):**
  1. Thêm topic mới hoặc cấp thêm quyền ACL (`Read`/`Write`/`Describe`) trong `topics*.txt` và `acls.txt`.
  2. Áp dụng qua `KafkaInit MODE=apply` (`ALLOW_PARTITION_EXPANSION=false`) và xác nhận `MODE=drift-check` exit `0`.
- **Pha Migrate (PR 2):** Deploy service mới sử dụng topic/ACL mới.
- **Pha Contract (PR 3 — sau khi toàn bộ pod cũ đã dừng hoàn toàn):** Thu hồi ACL thừa hoặc đánh dấu ngừng dùng topic cũ sau khi retention hết hạn và lag `= 0`.

### 3.2. Thay đổi Schema Outbox / Receipt / Lease trong PostgreSQL
- **Pha Expand:** Chỉ thêm bảng mới (`outbox_delivery_receipts`, `outbox_verification_checkpoint`), cột nullable (`claimed_by`, `claimed_until`, `cdc_replay_request_id`), hoặc trigger bảo vệ (`trg_protect_unobserved_outbox`). **Binary bản cũ phải chạy được 100% trên schema mới** (bắt buộc để Wave 2 rollback an toàn).
- **Pha Migrate:** Deploy service mới sử dụng bảng/cột mới (Step 3 receipt listener, Step 7 lease poller).
- **Pha Contract:** Chỉ được drop cột/bảng cũ hoặc bỏ fallback tương thích ngược ở release sau khi đã hoàn thành cửa sổ soak ≥ 7 ngày không cần rollback.

### 3.3. Quyết định Mở rộng Partition tại chỗ vs Cắt sang Topic V2 (Partition Cutover)

| Tiêu chí | Mở rộng Partition tại chỗ (Wave 4 In-Place Drain) | Tạo Topic V2 (`*.v2` Dual-Write / Cutover) |
|---|---|---|
| **Điều kiện áp dụng** | Có thể tạm dừng nguồn ghi/connector trong 2–5 phút để drain `lag == 0` cho toàn bộ consumer group | Không thể chấp nhận dừng nguồn ghi dù 1 phút **HOẶC** thay đổi partition key (ví dụ đổi key từ `sku_id` sang `product_id`) |
| **Độ an toàn thứ tự theo key** | An toàn tuyệt đối **nếu và chỉ nếu** `lag == 0` (và `OutboxVerifier` bắt kịp) trước khi bật `ALLOW_PARTITION_EXPANSION=true` | An toàn tuyệt đối không cần downtime vì consumer đọc xong topic v1 trước khi mở hoặc áp dụng revision/sequence guard giữa v1 và v2 |
| **Độ phức tạp vận hành** | Thấp — đã kiểm chứng bằng `PartitionMigrationDrill.java` ở Step 8 | Trung bình/Cao — cần PR Expand tạo `*.v2`, hỗ trợ đọc song song hoặc drain v1 → cutover producer → Contract v1 |
| **Áp dụng cho repo này** | `t.product.events`, `t.inventory.stock.events.v1`, `t.payment.events.v2`, `t.order.events`, `t.cart.events` | Bắt buộc dùng nếu sau này đổi **partition key** của bất kỳ topic nào (ví dụ `t.review.events` luôn giữ `key=product_id`) |

---

## 4. Cổng kiểm tra tự động (2 tầng: Static CI + Runtime Drift CronJob)

### Tầng 1 — Static Policy Validator trên CI (mỗi PR)
Chạy tự động trong job `tooling` của [.github/workflows/ci.yml](../../.github/workflows/ci.yml) thông qua [test_kafka_governance.py](../../scripts/ops/tests/test_kafka_governance.py) và [validate_kafka_governance.py](../../scripts/ops/validate_kafka_governance.py):
- Kiểm tra tính đầy đủ & đơn điệu partition (`production >= staging >= dev`).
- Kiểm tra `retention.ms`, `retention.bytes` (production), `max.message.bytes >= 2 MiB` & `30d` retention trên mọi DLQ, `30d` retention trên 2 topic Inventory, `cleanup.policy=compact` trên 3 topic Connect nội bộ.
- Kiểm tra mọi topic cụ thể trong `acls.txt` đều có mặt trong `topics.txt` / `topics.staging.txt` / `topics.production.txt`.
- Kiểm tra `KafkaInit.java` giữ mặc định `ALLOW_PARTITION_EXPANSION=false` và `kafka-connect-ha.patch.yaml` giữ `replicas >= 2`, `RF = 3`, `CONNECT_SCHEDULED_REBALANCE_MAX_DELAY_MS <= 60000`.
- Kiểm tra `kafka-drift-check-cronjob.yaml` chạy `MODE=drift-check` và không mount full `kafka-credentials`.
- Kiểm tra 100% alert trong nhóm `kafka-event-pipeline-alerts` của `infra/observability/rules.yml` đều được map tới runbook tương ứng trong `docs/operations/kafka-runbooks.md`.

### Tầng 2 — Runtime Drift-Check CronJob trên Cụm Thật (Staging & Production)
Manifest [deploy/k8s/infra/kafka-drift-check-cronjob.yaml](../../deploy/k8s/infra/kafka-drift-check-cronjob.yaml) chạy 6 giờ/lần (`0 */6 * * *`) với `MODE=drift-check`:
- Kiểm tra live broker: topic thiếu, sai số partition, sai `RF`, `URP > 0`, sai dynamic config (`retention.ms`, `retention.bytes`, `min.insync.replicas`, `unclean.leader.election.enable`, `max.message.bytes`), và thiếu ACL.
- Khi phát hiện bất kỳ sai lệch nào, Job trả exit code khác `0` (Kubernetes Job failed → Alertmanager cảnh báo `KubeJobFailed` để vận hành chạy [RB-07](kafka-runbooks.md#rb-07--kafka-broker-outage-under-replicated-partitions--drift-remediation)).

---

## 5. Checklist duyệt Pull Request có đụng Kafka / CDC

Mọi PR sửa `infra/kafka/*`, `deploy/k8s/infra/kafka*`, `debezium-connector-*.json`, hoặc listener/outbox Kafka phải xác nhận:
- [ ] `python scripts/ops/validate_kafka_governance.py` trả về **0 lỗi**.
- [ ] `promtool test rules infra/observability/rules-test.yml` trả **SUCCESS** (nếu có chỉnh sửa alert/metrics).
- [ ] Nếu thay đổi số partition: có ghi rõ kế hoạch Wave 4 Drain trong mô tả PR, KHÔNG bật mặc định `ALLOW_PARTITION_EXPANSION=true` trong manifest lâu dài.
- [ ] Nếu thay đổi schema outbox/inbox: đảm bảo tương thích ngược pha Expand với bản service đang chạy.
- [ ] Nếu thêm topic hoặc consumer group mới: đã thêm đủ ACL tối thiểu trong `infra/kafka/acls.txt` và cập nhật runbook nếu thêm alert mới.
