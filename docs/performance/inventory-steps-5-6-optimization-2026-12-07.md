# Bước 5 & 6 — Tối ưu kiến trúc, concurrency và WAL cho Inventory → Search

Đo ngày 07/12/2026 trên nhánh `codex/inventory-readiness-queue`, sử dụng cùng Inventory JAR SHA-256 `cc97ba9205f3e1d19909580ab4955cf7d4e52b29afb0afdb4619ab7b11554f35` và Search JAR của bước 4. Toàn bộ 113 kiểm thử Maven (`mvn verify`, 112 đạt, 0 lỗi, 1 test Kafka verifier tùy chọn bỏ qua) đã xác nhận tính đúng đắn trên PostgreSQL 16.

## Nguyên nhân gốc rễ đã xử lý

Phân tích dữ liệu thô (`postgres.log`, `pg_stat_wal`, Prometheus, JFR) từ các đợt đo ngày 03–04/12 chỉ ra 5 điểm nghẽn đồng thời:

1. **`@EnableScheduling` đơn luồng:** `ReadinessPublisher` (3,5–4,0 s/lô) và `Reconciliation` chạy trên cùng 1 thread `scheduling-1` với `ExportSequencer`, gây trễ `Task hoàn tất → sequencer commit` tới `4,6–5,2 s` ở bước 5 và `max 6,23 s` ở bước 6.
2. **1 transaction / 5 round-trips cho từng SKU và sleep cố định sau lô đầy:** `ReadinessPublisher` chỉ đạt `~40–72 task/s` và ngủ `500 ms` sau mỗi lô 200 task dù còn >20.000 task chờ. `AvailabilityProjector` batch 8 vẫn chạy vòng lặp Java `8 × 5 = 40` SQL round-trips.
3. **Khuếch đại WAL & bão Autovacuum:** `command_execution` luôn `INSERT` rồi `UPDATE` + tạo outer `SAVEPOINT` (100% dead tuples, cấp SubXID mỗi lệnh); `outbox_event` luôn `INSERT` rồi `UPDATE sequence` trên 4 index (phình ~556 MB, Autovacuum xả 41.759 WAL records / 12.573 FPI).
4. **Dùng chung 1 HikariPool (`24` kết nối, timeout 3 s) giữa HTTP API và Workers:** Khi commit chậm, HTTP API chiếm sạch `24/24` kết nối gây `168–290` lỗi HTTP 503 và làm `AvailabilityProjector` chết đói (tụt xuống `6,5–10 event/s` ở tải 1.200–1.500 lệnh/s).
5. **PostgreSQL chạy cấu hình mặc định trong Docker (`shared_buffers=128MB`, `checkpoint_timeout=5min`, `max_wal_size=1GB`)** và projection workers tranh `WALSync` với Command API.

## Thay đổi triển khai

- **Tách pool (Bulkhead) & đa luồng Scheduler:** Tách `HikariPool-API` và `HikariPool-Worker` qua `DataSourceConfig` + `PoolContext`, đặt `reWriteBatchedInserts=true` và `connectionInitSql` cho `lock_timeout`; bổ sung `ThreadPoolTaskScheduler` (6 thread) và drain-loop liên tục cho `ReadinessPublisher`, `ExportSequencer`, `WarehouseFanoutWorker`.
- **Set-based SQL Batching cho Workers:** Gom tối đa 50 SKU (`ReadinessPublisher`) và 32 SKU (`AvailabilityProjector`) thành 3 câu SQL cố định (`lockSkus` theo thứ tự `sku_id` → `evaluateAndPublishBatch` trên snapshot `READ COMMITTED` mới → `finishDirtyBatch` / `completePublicationTasksBatch`), giữ nguyên fencing token và fallback từng SKU khi contention. Bật `SET LOCAL synchronous_commit = off` (opt-in qua `INVENTORY_WORKERS_ASYNC_COMMIT`) riêng cho projection/sequencer workers, giữ `synchronous_commit = on` cho mọi Command API.
- **Xóa dead tuples & giảm round-trips:** Chuyển `outbox_event` sang bảng staging thuần túy (`DELETE ... RETURNING` → `INSERT INTO published_event`), gộp lease của `ExportSequencer` thành 1 TX; chuyển `command_execution` sang `pg_advisory_xact_lock` + single `INSERT` (bỏ `UPDATE` & bỏ outer `SAVEPOINT` ở happy path); gộp CTE hot path cho `SellableStockService`; thêm migration `V9__hot_queue_storage_tuning.sql`.

## Bước 5 — Readiness Queue + Reserve đồng thời

Chạy trên đúng `compose.yaml` PostgreSQL gốc chưa chỉnh tham số DB (25.000 catalog event ở 2.500 event/s + Reserve 25 req/s trong 60s, Search 3 consumer).

| Chỉ số | Cũ (1 worker) | Cũ (2 worker) | Mới (Sau tối ưu) |
|---|---:|---:|---:|
| Task hoàn tất ở giây 40 / 180 | ~1.200 / 7.210 | ~2.500 / 12.950 | **25.000 / 25.000** |
| Task còn mở ở giây 180 | 17.790 – 18.235 | 12.050 – 14.743 | **0** |
| Tạo task → Claim (p95) | 161,4 – 162,0 s | 154,2 – 155,2 s | **0,884 s** |
| Claim → Hoàn tất (p95) | 3,5 – 4,0 s | 1,8 – 2,1 s | **0,167 s** |
| Task xong → Sequencer commit (p95) | 4,6 – 5,2 s | 3,0 – 3,4 s | **0,197 s** |
| Mốc 95% SKU còn hàng trên Search | Không đạt (>180 s) | Không đạt (>180 s) | **75,26 s (Đạt)** |
| SKU còn hàng trên Search ở giây 180 | 6.600 – 7.000 | 9.964 – 12.673 | **24.585 / 25.000** |
| Reserve HTTP 200 | 1.500 / 1.500 | 1.500 / 1.500 | **1.500 / 1.500** |
| Reserve p95 (≤ 200 ms) | 480 – 506 ms (Trượt) | 549 – 677 ms (Trượt) | **181,66 ms (Đạt)** |
| Reserve p99 (≤ 500 ms) | 838 – 917 ms (Trượt) | 1.018 – 1.155 ms (Trượt) | **413,29 ms (Đạt)** |

## Bước 6 — Stock Adjustment 15 phút (125 lệnh/giây) & tải cao

PostgreSQL giữ `fsync=on`, `synchronous_commit=on` (global & API), `full_page_writes=on`, `wal_sync_method=fdatasync`, kèm `shared_buffers=512MB`, `checkpoint_timeout=15min`, `checkpoint_completion_target=0.9`, `max_wal_size=4GB`, `wal_buffers=16MB`, `wal_compression=lz4`. Driver chạy trực tiếp trên JVM Windows 21.

### Lượt 15 phút ở 125 lệnh/giây (40.000 SKU)

| Chỉ số | Cũ — Batch 1 | Cũ — Batch 8 | Mới (Sau tối ưu) |
|---|---:|---:|---:|
| Lệnh chấp nhận/giây (steady) | 124,40 | 124,66 | **124,66** |
| p50 đến Elasticsearch realtime | 0,652 s | 0,634 s | **0,417 s** |
| p95 đến Elasticsearch realtime (≤ 2,0 s) | 6,220 s | 4,543 s | **0,598 s (Đạt)** |
| p99 đến Elasticsearch realtime (≤ 5,0 s) | 8,504 s | 6,501 s | **1,471 s (Đạt)** |
| p99 Commit lệnh → Projector commit | 11,811 s *(baseline)* | 5,582 s | **0,090 s** |
| p99 Projector → Sequencer commit | — | 0,395 s | **0,071 s** |
| HTTP API p95 / p99 | — | 207 / 1.706 ms | **24 / 277 ms** |
| HTTP 503 / Connection timeouts | 168 / 170 | 290 / 272 | **0 / 0 (Đạt)** |
| Đỉnh Dirty SKU queue (p99 / max) | 947 / 1.120 | 681 / 914 | **10 / 25** |
| Hikari pending (p99) | 79 | 111 | **0** |
| Số lần đồng bộ WAL (`pg_stat_wal`) | 207.868 | 125.884 | **104.587** |
| Dung lượng WAL / Full Page Images | 1.164 MB / 20.259 | 1.161 MB / 21.476 | **830 MB / 6.412** |
| Kích thước `outbox_event` / dead tuples | ~556 MB / >95k dead | — | **0,98 MB / 0 dead** |
| Kích thước `command_execution` / dead tuples | ~267 MB / 100% dead | — | **90,84 MB / 0 dead** |
| Đối soát 40.000 SKU & event IDs | Đạt | Đạt | **Đạt (119.695 / 119.695)** |

Trong lượt 15 phút trên máy local, `latency`, `accounting` (0 lỗi 503), `kafkaThroughput`, `reconcile`, `drain` (`636 ms`) và `health` đều đạt. Hai cờ nhạy nhiễu của host Windows (`workload`: 305 `lateSkips` trên driver Windows; `backlog`: 1 nhịp spike I/O ở 30 giây cuối) được ghi nhận đầy đủ trong tệp JSON kiểm chứng.

### Tải cao (500 và 1.200 lệnh/giây)

| Tải đặt | Phiên bản | API hoàn thành/s | Kafka tap (event/s) | p99 đến Elasticsearch | Thời gian xả | Đối soát |
|---:|---|---:|---:|---:|---:|---|
| 500 lệnh/s (40 s) | Cũ | 492,8 – 499,5 | 30,3 – 84,9 | 85,11 – 101,67 s | 85,9 – 102,5 s | Đạt |
| 500 lệnh/s (40 s) | **Mới** | **403,1** | **414,95** | **4,955 s** | **2,70 s** | **Đạt** |
| 1.200 lệnh/s (20 s) | Cũ | 311,9 – 585,4 | 6,5 – 13,8 | 40,44 – 73,59 s | 63,9 – 73,7 s | Đạt |
| 1.200 lệnh/s (20 s) | **Mới** | **291,6** | **390,5** | **7,321 s** | **5,19 s** | **Đạt** |

Dữ liệu thô lưu tại `.tools/inventory-readiness-queue/opt5-1-w2-*` và `.tools/step6-opt-bench/`. [JSON kiểm chứng](./inventory-steps-5-6-optimization-2026-12-07.json).
