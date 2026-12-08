# Observability local

Compose chính là cấu hình dùng cho toàn bộ backend. Các file Compose gateway riêng phục vụ môi trường legacy, không phải entrypoint của stack observability này.

## Khởi động và truy cập

```powershell
# Khi chạy cả Payment và Notification, đặt dòng này vào .env để giữ lựa chọn qua các lần chạy:
# OBSERVABILITY_OPTIONAL_SERVICES=payment,notification
$env:OBSERVABILITY_OPTIONAL_SERVICES = 'payment,notification'
docker compose --profile payment --profile notification up -d
```

Để trống `OBSERVABILITY_OPTIONAL_SERVICES` nếu không bật hai profile. Giá trị này xác định các target mong đợi: service đã bật nhưng dừng/crash vẫn phải báo mất scrape; không tự xóa target chỉ vì container ngừng chạy. Tránh dùng Docker discovery để quyết định service nào cần được cảnh báo.

| Giao diện | Địa chỉ local |
|---|---|
| Grafana | http://localhost:3001/d/backend-observability |
| Prometheus targets | http://localhost:9090/targets |
| Prometheus alerts | http://localhost:9090/alerts |
| Alertmanager | http://localhost:9093 |
| Jaeger | http://localhost:16686 |

Grafana mặc định dùng `admin` / `local-observability`; có thể đặt `GRAFANA_ADMIN_USER`, `GRAFANA_ADMIN_PASSWORD` trước lần tạo volume đầu tiên. Cổng 3001 tránh trùng frontend 3000. UIs chỉ bind loopback. Backend metrics, exporter và OTLP ở mạng nội bộ; không tạo router metrics trên gateway.

## Luồng dữ liệu

```mermaid
flowchart LR
  Backend[Backend và Traefik] -->|HTTP scrape| Prometheus
  Backend -->|OTLP traces| Collector[Alloy / OTel Collector]
  Docker[Docker stdout/stderr] --> Collector
  Collector -->|OTLP gRPC| Jaeger
  Collector -->|Loki push| Loki
  Prometheus --> Alertmanager
  Prometheus --> Grafana
  Jaeger --> Grafana
  Loki --> Grafana
  Alertmanager --> Grafana
```

Alloy ở service `otel-collector` nhận traces và đọc log backend qua Docker API, gắn `service_name` từ Compose metadata. Không cần truy cập đường dẫn log nội bộ của Docker Desktop. Log ứng dụng là JSON; request/trace ID nằm trong log, không là label metric hoặc label index Loki. Các stream thuộc backend, gateway và stack observability được thu thập; log database/Kafka không nằm trong danh sách thu log mặc định, nhưng có exporter hạ tầng.

Prometheus scrape 9 Java service tại `/actuator/prometheus`, 5 Go service tại `/metrics`, Traefik 8090, hai Redis exporter, PostgreSQL exporter, Kafka exporter và chính các thành phần observability. Target Payment/Notification được init từ cấu hình profile mong đợi. Optional targets dùng file discovery; các target bắt buộc dùng cấu hình static.

Prometheus, Loki và Jaeger lưu dữ liệu 7 ngày trên named volume. Jaeger dùng Badger cho local một node. Collector lưu read positions trên volume; log Docker cũ hơn retention bị loại trước khi gửi Loki. Init service cấp quyền volume cho UID Jaeger 10001. Không dùng `docker compose down -v` nếu muốn giữ evidence.

Jaeger được ghim ở 2.20.0. Bản 2.21 bỏ các endpoint HTTP v1 mà UI Jaeger không còn gọi (`/api/services`, `/api/operations`, tìm trace bằng `/api/traces?service=…`), nhưng datasource Jaeger của Grafana vẫn gọi chúng: health check, ô chọn service/operation và search đều trả 404, và chưa có cấu hình datasource nào thay được ([grafana-jaeger-datasource#87](https://github.com/grafana/grafana-jaeger-datasource/issues/87)). `/api/traces/<id>` vẫn còn ở 2.21+, nên `verify-observability.py` không phụ thuộc vào việc ghim này. Chỉ nâng Jaeger khi datasource đã chuyển sang `/api/v3`. Hạ từ 2.22 xuống 2.20 đọc được dữ liệu Badger sẵn có (kiểm tra 2026-10-21 trên volume `jaeger-data`).

Datasource Alertmanager là plugin core chỉ chạy ở frontend, không có health check phía backend: `GET /api/datasources/uid/alertmanager/health` luôn trả 500 `plugin.unavailable`, kể cả khi datasource hoạt động. Kiểm tra bằng `GET /api/alertmanager/alertmanager/api/v2/status` (API alerting của Grafana) hoặc nút Save & test trên UI; cả hai phải 200.

Trong Compose, sampling trace mặc định 1.0 để tái hiện được các case local; `TRACING_SAMPLING_PROBABILITY` điều chỉnh nó. Cấu hình application Java ngoài Compose mặc định 0.1. Go chỉ bật export khi có endpoint OTLP và dùng parent-based sampling. Trace cha có quyết định sampling vẫn được tôn trọng. Collector loại URL đầy đủ, path/query thô khỏi trace attributes, giữ route template, method, status và dependency; access log Traefik cũng bỏ path/query và header ngoài request ID.

HTTP Java sử dụng Micrometer bridge + OTLP exporter. Các HTTP client custom của Order/Search/Promotion được gắn ObservationRegistry; các WebClient BFF dùng instrumentation của Spring. Checkout và Cart có gRPC client instrumentation, Product có gRPC server instrumentation. Request ID không bị thay qua hop đồng bộ; error response cũng echo ID. Tracing không thay thế business correlation/idempotency của outbox, Kafka hay Temporal.

## Kiểm tra sau thay đổi

```powershell
docker compose --profile payment --profile notification config --quiet

# Kiểm tra backend health, metrics, header và luồng đọc.
docker run --rm --network ecommerce-network -v "${PWD}:/repo" python:3.12-alpine `
  python /repo/scripts/observability-audit.py `
  --output /repo/docs/observability/fix-evidence-2026-10-18

# Kiểm tra ingestion Prometheus/Loki/Jaeger và provisioning Grafana. Grafana chỉ ở network
# observability (mesh ADR-004), gateway chỉ ở ecommerce-network: verifier cần cả hai.
docker create --name verify-observability --network ecommerce-network -v "${PWD}:/repo" python:3.12-alpine `
  python /repo/scripts/verify-observability.py `
  --evidence /repo/docs/observability/fix-evidence-2026-10-18
docker network connect observability verify-observability
docker start -a verify-observability; docker rm verify-observability
```

Các smoke read dùng fixture local `camera-luma-home`. Với bộ dữ liệu khác, đổi fixture trong hai script. Probe không tạo giao dịch hoặc gọi Stripe. Pipeline verifier chờ bounded để exporter flush, Prometheus scrape và log agent chuyển dữ liệu; nó kiểm tra trace thực tế gồm gateway, PDP, Product, Inventory và Review, không chỉ cổng OTLP mở.

Catalog cache PDP tải Product bằng subscription riêng để request khởi tạo bị hủy không làm hỏng các request chờ chung. Subscription này giữ observation của request khởi tạo. Cache hit không gọi Product nên không có Product span mới; verifier chờ hết TTL mặc định 10 giây trước khi kiểm tra đủ topology. Nếu đổi TTL, truyền `--catalog-cache-ttl` tương ứng.

Để kiểm tra alert delivery nội bộ mà không dừng backend:

```powershell
docker run --rm --network ecommerce-network -v "${PWD}:/repo" `
  -v e-commerce-microservices_prometheus-targets:/targets python:3.12-alpine `
  python /repo/scripts/verify-observability-alert.py `
  --output /repo/docs/observability/fix-evidence-2026-10-18/alert-pipeline.json
```

Script thêm một target thử ở cổng không tồn tại, chờ rule `for: 2m` firing và xác nhận Alertmanager nhận alert, rồi khôi phục file trong `finally`. Không chạy đồng thời với việc recreate `observability-init`. Nếu đổi Compose project name, đổi tên volume ở lệnh trên và giá trị `project` trong LogQL verifier.

Alertmanager local đã có route nhận và lưu alert để xem trong UI/Grafana; chưa cấu hình gửi email/Slack ra bên ngoài. Thêm receiver và thông tin đích khi cần kênh thông báo của môi trường triển khai.

## Build

Dockerfile của các service Go dùng context `go/` để bao gồm module chung `go/observability`:

```powershell
docker build -f go/services/auth-service/Dockerfile -t auth-service:local go
docker compose --profile payment --profile notification build
```

Trên máy đã có Maven cache volumes, có thể dùng `scripts/rebuild-java-observability.ps1` để package từ source trong Maven container rồi dựng image bằng chính runtime stage của Dockerfile. Script không chép JAR cũ: Maven phải package thành công, chỉ chấp nhận một application JAR, rồi mới build/tag image theo Compose project. Build Java mặc định bằng Compose vẫn được hỗ trợ.

## Xử lý alert

### TelemetryTargetDown

Owner: platform. Mở Prometheus Targets, đọc `lastError`, kiểm tra container liveness/readiness, port/path, DNS và exporter. `up=1` chỉ xác nhận scrape thành công; với Redis/Postgres cũng xem `redis_up`/`pg_up`. Nếu Payment/Notification được tắt có chủ đích, cập nhật `OBSERVABILITY_OPTIONAL_SERVICES` và chạy lại init. Không xóa target đang lỗi để làm alert biến mất.

### HighBackendErrorRate

Owner: backend. Dashboard so sánh tỷ lệ 5xx với request rate, rồi lọc route/status ở metrics và tìm log/trace tương ứng. Kiểm tra dependency 5xx/timeout, DB và business degradation. URL không tồn tại phải là 404; không gom lỗi routing vào 500. Ngưỡng local hiện là 5%, có tối thiểu 0.1 request/s trong 5 phút, kéo dài 5 phút.

### HighBackendLatency

Owner: backend. Xem p95 từ histogram và dependency timings, queue, CPU/heap. So sánh cùng route; không dùng thời gian startup có build/test song song làm latency baseline. Ngưỡng local là p95 > 2 giây trong 10 phút; thay bằng SLO của môi trường trước khi vận hành thực tế.

### DependencyFailures

Owner: backend. Xem outcome timeout, connect error, circuit open, bulkhead rejected. Với PDP, HTTP 200 vẫn có thể là degraded; xem `pdp_sku_unknown_total`, `pdp_review_unavailable_total` và dependency outcomes. Với Checkout, xác định preview/submit/recovery từ span use case trước khi quyết định retry.

### KafkaConsumerLag

Owner: backend. Kiểm tra consumer group, partition assignment, DLQ, handler errors và tốc độ xử lý. Kafka exporter cung cấp lag cho các group; Notification có thêm metrics lane/topic/partition của ứng dụng. Ngưỡng local 1000 message trong 10 phút cần được điều chỉnh theo SLA từng topic.

### TelemetryExportFailure

Owner: platform. Kiểm tra Collector, kết nối Loki/Jaeger, dung lượng volume, các counter exporter send-failed/dropped và queue. Kiểm tra read positions sau restart. Drop log nằm ngoài retention là chủ động và có counter reason riêng; không mở rộng retention chỉ để che lỗi delivery.

### InventoryReserveLatencySloBreach

Owner: backend (Inventory + Platform). Reserve vượt SLO (p95 > 200 ms hoặc p99 > 500 ms) trên đúng route
`POST /internal/inventory/v1/reservations`. Chỉ số này không bị lệnh đọc availability của PDP pha loãng
([Inventory ADR-032](../inventory/decisions/ADR-032-reserve-saturation-alerts.md)). Kiểm tra theo thứ tự:

1. Xem `InventoryDbPoolSaturated` có đang kêu không, và CPU của Inventory/PostgreSQL. Nếu pool đầy mà CPU còn dư thì
   nhiều khả năng là hàng khoá nóng. Nếu CPU chạm trần thì là thiếu năng lực chung.
2. Đếm số backend đang chờ khoá trên DB của Inventory:

   ```sql
   SELECT count(*) FILTER (WHERE wait_event_type = 'Lock') AS lock_waiters, count(*) AS backends
   FROM pg_stat_activity WHERE datname = 'inventory_service' AND backend_type = 'client backend';
   ```

3. Tìm SKU/kho đang nhận nhiều Reserve nhất trong 5 phút gần đây:

   ```sql
   SELECT l.sku_id, l.warehouse_id, count(*) AS reserves
   FROM reservation_line l JOIN order_reservation r USING (order_id)
   WHERE r.accepted_at > now() - interval '5 minutes'
   GROUP BY 1, 2 ORDER BY 3 DESC LIMIT 10;
   ```

Latency đo phía Inventory là cận dưới. Khi bão hoà, request còn chờ thread Tomcat trước khi bộ đếm bắt đầu tính giờ:
lượt kiểm chứng có p99 phía server 1,9 s trong khi client thấy p50 7 s. Muốn biết độ trễ thật thì xem metric phía Order.

Nếu số backend chờ khoá gần bằng kích thước pool (24), và một SKU chiếm phần lớn số Reserve, thì đó là hàng nóng. Thêm
replica Inventory **không** giúp, vì mọi replica cùng chờ một hàng. Không bỏ qua bước kiểm tra tồn kho, không sửa tay
`stock_position`. Báo Order/Product nếu đây là một đợt bán có chủ đích. Năng lực đo được của một hàng nóng nằm trong
[benchmark baseline](../performance/inventory-reserve-hot-sku-baseline-2026-10-19.md). Nếu không thấy hàng nóng thì
xem latency của primary, bloat/vacuum, và các worker (projector, sequencer) có giữ transaction lâu không.

### InventoryDbPoolSaturated

Owner: backend. Trung bình trên 10 request chờ connection Hikari kéo dài khoảng 5 phút trên một instance Inventory.
Đây là tín hiệu sớm, thường xuất hiện trước `InventoryReserveLatencySloBreach`. Chẩn đoán giống mục trên. Thêm một
khả năng nữa: primary chậm hoặc failover làm mọi câu lệnh chậm, khi đó số backend chờ `Lock` thấp. Không tăng
`DB_POOL_SIZE` để alert biến mất. Pool lớn hơn chỉ cho thêm transaction đứng chờ cùng một hàng khoá.

### InventoryCommandBusy

Owner: backend. Trên 1% command của Inventory kết thúc `503 INVENTORY_BUSY`, nghĩa là lock timeout, deadlock hoặc
serialization failure vẫn còn sau hai lần retry nội bộ. Kiểm tra `deadlocks` trong `pg_stat_database` của
`inventory_service` và log `INVENTORY_BUSY` theo operation. Deadlock thật nghĩa là thứ tự khoá bị vi phạm
([data.md](../inventory/data.md#required-lock-order)): đó là bug, không phải chuyện năng lực. Alert này ít khi kêu với
một replica, vì hàng đợi nằm ở pool (xem hai mục trên).

### OutboxRelaySlotInactive

Owner platform. Slot không có consumer trong 5 phút. Xem status connector và mọi task bằng
`GET /connectors/<name>/status`. Giữ slot và offset để relay có thể tiếp tục từ checkpoint cũ khi WAL còn đủ.
`active=true` chỉ cho biết có kết nối. Connector PAUSED vẫn có thể giữ kết nối này.

### OutboxRelaySlotsMissing

Owner platform. Không còn slot nào được exporter nhìn thấy. Kiểm tra exporter và danh sách connector.
`OutboxRelaySlotMissing` kiểm tra từng slot mong đợi, nên mất riêng Inventory vẫn được phát hiện khi năm slot khác
còn hoạt động. Giữ outbox và mốc `kafka_verified_sequence`. Slot mới không phục hồi được WAL đã mất.

### OutboxConnectorNotRunning

Owner platform. REST monitor báo connector hoặc task PAUSED, FAILED, UNASSIGNED hoặc MISSING trong một phút.
Kiểm tra lỗi Kafka/Connect, authentication và record quá lớn. `OutboxMonitorFailed` cho biết monitor không đọc được
REST hoặc filesystem. Khôi phục đường metric trước khi dùng sự vắng metric để kết luận hệ thống khỏe.

### OutboxWalRetainedWarning

Owner platform. WAL retained vượt 60% budget trong một phút. Budget dùng trần PostgreSQL hiện tại kể cả khi hạ
thấp hoặc bằng 0. Giá trị unlimited dùng budget vận hành 3 GiB. Xem slot tụt xa nhất và tốc độ sinh WAL cluster-wide.

```sql
SELECT slot_name, database, active, wal_status,
       pg_size_pretty(pg_wal_lsn_diff(pg_current_wal_lsn(), restart_lsn)) AS retained,
       pg_size_pretty(pg_wal_lsn_diff(pg_current_wal_lsn(), confirmed_flush_lsn)) AS unconfirmed,
       pg_size_pretty(safe_wal_size) AS safe
FROM pg_replication_slots ORDER BY restart_lsn NULLS LAST;
```

Drill ban đầu ghi nhận outbox idle giữ WAL dù connector RUNNING. Bản follow-up thêm bảng
`public.debezium_heartbeat` trong từng publication và `heartbeat.action.query` update row định kỳ.
Filter SMT bỏ record kỹ thuật trước EventRouter. Sau rollout, xác nhận `confirmed_flush_lsn` tiến lên ngay cả khi
không có event nghiệp vụ. Nếu không tiến, kiểm tra migration, quyền UPDATE và membership publication.

### OutboxWalRetainedCritical

Owner platform + Inventory. WAL retained vượt 80% budget trong 30 s. Giảm nguồn tạo WAL và khôi phục relay.
Nếu thời gian còn lại quá ngắn, bật `INVENTORY_WRITE_FREEZE=true` và rollout tất cả instance liên quan.
Các service khác và worker nền vẫn có thể ghi trên cùng PostgreSQL, nên tiếp tục kiểm tra dung lượng đĩa.
Chỉ mở lại khi slot usable, backlog giảm và đĩa có khoảng dự phòng.

### OutboxWalInvalidationSoon

Owner platform + Inventory. `safe_wal_size / rate(WAL)` dưới 10 phút, chờ 30 s trước khi page.
Khoảng chờ cũ 10/5 phút có thể dài hơn phần budget còn lại ở 2,5–3 MiB/s.

### OutboxRelaySlotUnsafe

Owner platform + Inventory. Slot unreserved hoặc lost báo ngay. Giữ published facts và đối chiếu prefix thiếu.
`safe_wal_size=NULL` không chứng minh an toàn vì NULL cũng xuất hiện ở slot đã lost.

### OutboxWalDiskExhaustionPredicted

Owner platform + Inventory. Monitor đọc dung lượng khả dụng thực qua statvfs trên volume PostgreSQL.
Rule báo khi còn dưới 10% hoặc xu hướng free bytes trong 15 phút dự báo hết chỗ trong 30 phút.
Bảng, index và các dữ liệu khác trên cùng filesystem đều được tính. Trên kind, PVC request 10 GiB có thể nằm trên
filesystem host lớn hơn mà không có quota tương ứng. Xác minh capacity thực sau rollout.

Giảm tải, khôi phục relay và freeze khi cần. `outbox:wal_projected_bytes_30m` chỉ là ước lượng sinh WAL trong trường
hợp không tái sử dụng, không được dùng riêng để suy ra dung lượng còn trống.

### OutboxBacklogAge

Owner Inventory + Platform. Outbox chưa được gán sequence quá 30 s trong 5 phút. Kiểm tra sequencer và lease.
Đây là backlog trước relay. Để đánh giá các row chưa được verifier chứng minh, xem thêm
`inventory_outbox_oldest_unverified_seconds` và `inventory_outbox_kafka_verified_sequence`.

### OutboxRetentionPaused

Owner backend. Published-event retention dừng khi probe lỗi, vắng slot, slot không an toàn, sample quá 15 s,
hoặc có row quá retention nhưng chưa nằm trong prefix đã kiểm chứng Kafka. Metric được cập nhật khi job retention
chạy nên không biểu thị chính xác thời điểm CDC bắt đầu chậm. Khôi phục relay và chạy verifier.
Các snapshot session hết hạn và job đã hoàn thành vẫn được cleanup độc lập. `OutboxRelayProbeStale` báo probe chưa xác định hoặc quá 15 s.

### Inventory outbox verification and replay

Migration V3 thêm `export_retention.kafka_verified_sequence`. Các row còn giữ sau rollout bắt đầu ở trạng thái
chưa kiểm chứng. Lịch sử đã purge được biểu diễn bởi retention floor cũ và không thể khôi phục chỉ bằng migration.
Verifier chạy liên tục trong Inventory khi `INVENTORY_OUTBOX_VERIFIER_ENABLED=true` (Compose và manifest
local đã bật). Nó có thread riêng, không chặn scheduler nghiệp vụ và không phụ thuộc `WORKERS_ENABLED`.
Migration V6 thêm checkpoint theo topic/partition, bằng chứng gọn cho event nằm sau một khoảng thiếu và trạng
thái verifier. Chỉ `published_event` và heartbeat nằm trong publication; không thêm các bảng kiểm chứng vào CDC.

Một owner UUID giữ lease PostgreSQL 30 giây, token tăng khi takeover. Owner tự assign mọi partition của hai topic
Inventory, các replica còn lại là standby; không dùng Kafka consumer-group rebalance. Mỗi transaction kiểm chứng
khóa lease và kiểm tra token trước khi ghi. Mạng Kafka chạy ngoài transaction. Checkpoint lưu **offset tiếp theo**,
định danh cluster/topic và bằng chứng được commit cùng watermark. Offset Kafka không phải event sequence.

Bootstrap bắt đầu từ earliest offset còn giữ và lưu tiến độ sau từng batch. Restart seek checkpoint đã commit,
không quét lại từ đầu. Consumer poll tối đa 500 record, fetch budget 8 MiB; source payload mỗi transaction tối đa
16 MiB. Kafka có thể trả record lớn hơn fetch budget; batch quá giới hạn bị từ chối, không bị tự bỏ qua.
Watermark đi qua các source row đã commit theo thứ tự, không yêu cầu mọi số nguyên sequence tồn tại. Bằng chứng
sau một khoảng thiếu được giữ; khi khoảng thiếu được xác minh, watermark tiến và bằng chứng đã gộp được xóa.

Cấu hình Kafka mặc định dùng `KAFKA_BROKERS` và `SPRING_KAFKA_SECURITY_PROTOCOL` (hoặc `SPRING_KAFKA_PROPERTIES_SECURITY_PROTOCOL`),
`SPRING_KAFKA_PROPERTIES_SASL_MECHANISM`, `SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG`. TLS/SASL bổ sung
có thể đặt trong Java properties được mount qua `INVENTORY_OUTBOX_VERIFIER_KAFKA_PROPERTIES` (ưu tiên hơn env).
Principal `inventory-service` chỉ có Read/Describe hai topic và Describe cluster, không có Write hay quyền group.
Sau cập nhật ACL phải chạy lại kafka-init/kafka-topics-init. Credentials của verifier và Kafka init phải khớp nhau.

Giám sát `inventory_outbox_verifier_enabled`, `inventory_outbox_verifier_success_age_seconds`,
`inventory_outbox_verifier_failed`, `inventory_outbox_verifier_lag_records`,
`inventory_outbox_verifier_bootstrap_gaps`, `inventory_outbox_verifier_records_total`, cùng tuổi event chưa xác minh.
`OutboxVerifierUnavailable` báo disabled/stale, `OutboxVerifierFailed` báo lỗi chặn kiểm chứng,
`OutboxVerifierBootstrapHistoryMissing` báo bootstrap thiếu lịch sử, `OutboxVerifierFallingBehind` báo backlog lớn.
Phạm vi source lúc bootstrap được lưu cố định; sau khi watermark vượt phạm vi này, record mới không bật lại cảnh báo
thiếu lịch sử cũ. `history_resets` và `last_history_reset_at` giữ dấu vết các lần operator xác nhận mất lịch sử.
`OutboxVerificationLag` vẫn cảnh báo source prefix chưa kiểm chứng quá một ngày. Các điều kiện tuổi và relay an toàn
của cleanup vẫn áp dụng; thiếu bằng chứng không được suy ra là đã giao chỉ vì slot đang hoạt động.

Tool `scripts/ops/InventoryOutboxRecovery.java` chạy bằng JDK source launcher trong image Debezium.
Env file bảo mật ngoài repository gồm `OUTBOX_JDBC_URL`, `OUTBOX_DB_USER`, `OUTBOX_DB_PASSWORD`,
`OUTBOX_KAFKA_PROPERTIES`. Properties Kafka chứa bootstrap.servers và TLS/SASL của operator. Principal chỉ audit
cần SELECT database; replay cần Read/Describe topic, Describe cluster và Write hai topic Inventory. Tool không tự
cập nhật watermark: consumer kiểm chứng độc lập là nơi xác minh và tăng mốc này.

Chọn `THROUGH_SEQUENCE` đã commit, phạm vi sau watermark tối đa 10.000 row và 16 MiB payload.

```sql
SELECT max(sequence) FROM (
  SELECT sequence FROM published_event
  WHERE sequence > (SELECT kafka_verified_sequence FROM export_retention WHERE id=1)
  ORDER BY sequence LIMIT 10000
) batch;
```

Ví dụ (thay đường dẫn bảo mật và sequence phù hợp):

```bash
docker run --rm --network ecommerce-network \
  --env-file /secure/recovery/recovery.env \
  --mount type=bind,source=/absolute/repo/scripts/ops,target=/ops,readonly \
  --mount type=bind,source=/secure/recovery,target=/run/recovery,readonly \
  --entrypoint java debezium/connect:3.0.0.Final -Xmx256m \
  -cp '/kafka/libs/*:/kafka/connect/debezium-connector-postgres/*' \
  /ops/InventoryOutboxRecovery.java audit 1234
```

- `audit 1234` tra source và bằng chứng trong database, không quét lịch sử Kafka; số chưa có bằng chứng chưa
  chắc là mất delivery, có thể verifier đang chậm.
- `verify 1234` chờ tối đa 120 giây để verifier đưa watermark đến mốc yêu cầu. Timeout không làm giả bằng chứng.
- `replay 1234 --coordinated-recovery` chỉ gửi source chưa có bằng chứng. Trước khi gửi, tool yêu cầu verifier
  khỏe trong 30 giây gần nhất, định danh topic khớp và checkpoint đã bắt kịp end offsets chụp lúc kiểm tra.
  Không quét lịch sử Kafka. Sau broker ACK, chờ consumer kiểm chứng xác minh và nâng watermark.

Trước replay, freeze nguồn tạo event và pause connector, ghi nhận checkpoint consumer nghiệp vụ, phối hợp
inbox/dedup của Order và revision guard của Search. Flag `--coordinated-recovery` xác nhận operator đã làm các bước
đó; tool không tự quản lý connector hay kiểm tra mọi producer khác đã dừng. Gửi theo source sequence không đảm bảo
thứ tự toàn cục giữa partition hoặc phục hồi thứ tự so với event đã xử lý. Giữ nguyên ID, key, payload, headers;
producer dùng acks=all/idempotence và Kafka timestamp mới, thời gian nghiệp vụ trong payload giữ nguyên.
Crash có thể gây gửi trùng; không được bỏ dedup của consumer.

Nếu checkpoint bị retention vượt qua, log bị truncate hoặc định danh topic đổi, verifier **dừng**, không auto reset
latest. Để phục hồi phần source chưa được xác minh:

1. Freeze nguồn ghi/pause connector và dừng mọi verifier instance (`INVENTORY_OUTBOX_VERIFIER_ENABLED=false`,
   rollout lại hoặc dừng process); chờ lease hết hạn hoặc được graceful shutdown giải phóng.
2. Ghi lại checkpoint, watermark, evidence và phạm vi lịch sử mất để điều tra. Chạy tool cùng cấu hình ở trên với
   `resume-after-history-loss --acknowledge-history-loss`. Role cần SELECT/UPDATE worker_lease,
   SELECT/INSERT/DELETE checkpoint và UPDATE verification_status. Tool từ chối nếu lease vẫn còn hiệu lực.
3. Lệnh này thay checkpoint bằng earliest offsets hiện còn giữ, tăng fencing token và ghi nhận thao tác.
   Nó **không đổi evidence hay watermark**, không tự nhận các event đã mất là được giao.
4. Bật verifier lại, để nó kiểm chứng phần Kafka còn giữ đến khi bắt kịp. Audit source chưa có bằng chứng rồi replay
   theo batch có giới hạn. Giữ đủ dung lượng database trong thời gian này.
5. Resume connector, kiểm tra consumer nghiệp vụ và slot tiến bình thường rồi mở lại nguồn ghi.

Bằng chứng nghĩa là event đã từng được quan sát đúng trên Kafka; không cam kết Kafka còn giữ nó mãi hoặc Order/Search
đã hoàn tất nghiệp vụ. Nếu topic bị mất/recreate và cần khôi phục cả event đã từng giao để rebuild consumer, phải chọn
phạm vi rebuild riêng từ source/archive còn giữ và checkpoint nghiệp vụ. Không dùng watermark giao nhận để kết luận
consumer đã xử lý xong. Source đã purge không thể phục hồi từ các bảng kiểm chứng gọn.

Chạy fixture thật (Docker, JDK 21, Maven; không đụng stack đang chạy):

```bash
python scripts/ops/tests/verify_incremental_outbox.py
python scripts/ops/tests/verify_incremental_outbox.py --million
```

Kết quả benchmark được ghi ở `java/services/inventory-service/target/outbox-verification-benchmark.json`.
Drill sáu connector ở cuối phần này cần build jar Inventory từ code hiện tại trước khi chạy.

Kubernetes chạy tool từ pod operator có quyền mạng, credentials và classpath tương đương. Metric mới của Connect
chỉ mở cho Prometheus. Compose bật cdc-monitor cùng Prometheus. Khi bật Payment profile, thêm payment vào
`CDC_EXPECTED_CONNECTORS`. Mesh bootstrap mặc định chỉ cài Redis exporter, nên cần triển khai lớp observability
đầy đủ để các alert được đánh giá.

Thứ tự rollout là áp dụng role/ownership PostgreSQL, chạy migration của cả sáu service, rồi đăng ký lại connector
bằng artifact mới. Sau đó rollout infra và observability, kiểm tra helper table trong publication và các metric
`pg_replication_slots_custom_unsafe`, `cdc_connector_running`, `cdc_filesystem_available_bytes`.
Trên Compose, chạy lại `observability-init` để tạo thêm file discovery cdc.json. Trên Kubernetes, init container
Prometheus tạo hai target riêng cho REST monitor và filesystem monitor. Xác nhận verifier bắt kịp prefix hiện còn giữ trước khi dựa vào cleanup định kỳ.

Drill độc lập được chạy bằng `python scripts/ops/tests/verify_outbox_relay.py`. Script tạo network/container riêng,
dùng sáu slot và consumer Kafka thật rồi tự dọn fixture. Order/Search runtime và thông lượng nghiệp vụ đồng thời
cần được xác nhận thêm trước production.

## Runbooks & Rollout Kafka Event Pipeline (Steps 8–10)

Các alert nhóm `kafka-event-pipeline-alerts` (partition lag/skew, DLQ offset hold, outbox receipt lag, Payment webhook timeout, Notification outbox backlog, broker URP) và quy trình rollout 4 Wave / GitOps drift-check được duy trì tập trung tại:

- **Incident Runbooks (RB-01 → RB-07):** [docs/operations/kafka-runbooks.md](../operations/kafka-runbooks.md)
- **4-Wave Production Rollout & Rollback Gates:** [docs/operations/kafka-rollout-plan.md](../operations/kafka-rollout-plan.md)
- **GitOps Expand-Contract & Drift Policy:** [docs/operations/kafka-gitops-policy.md](../operations/kafka-gitops-policy.md)

## Tài liệu nền

Spring Boot 3.3 cần bridge và exporter riêng cho OTLP; custom HTTP client phải dùng builder/registry được instrument: [Spring tracing](https://docs.spring.io/spring-boot/3.3/reference/actuator/tracing.html). Collector Docker log source dùng metadata và persisted positions: [Alloy Docker logs](https://grafana.com/docs/alloy/latest/reference/components/loki/loki.source.docker/). Badger phù hợp cấu hình Jaeger local một node có persistence: [Jaeger Badger](https://www.jaegertracing.io/docs/2.20/storage/badger/).
