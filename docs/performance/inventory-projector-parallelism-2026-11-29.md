# Benchmark Inventory AvailabilityProjector ngày 29/11/2026

Hai worker giảm **47% thời gian chờ trung bình sau khi SKU được claim**, từ 23,14 xuống 12,20 ms. p99 đến Elasticsearch chênh 10 ms và cả hai cấu hình đều vượt ngưỡng 5 giây. Lượt hai worker ghi nhận p99 API cao hơn và một mẫu có 80 luồng chờ connection Hikari. Cấu hình mặc định là **1 worker**. Biến `INVENTORY_WORKERS_PROJECTOR_PARALLELISM` nhận giá trị `1` hoặc `2`. [Cấu hình Inventory](../../java/services/inventory-service/src/main/resources/application.yml)

## Phương pháp

- Mỗi lượt dùng stack Docker Compose tách biệt, volume mới và 10.000 SKU tổng hợp. Driver phát lệnh điều chỉnh tồn `0 ↔ 1` với tải mở và gọi trực tiếp API admin của Inventory trong mạng benchmark. Đường đo đi qua Inventory, PostgreSQL, Debezium, Kafka, Search và kết thúc ở realtime GET quan sát đúng revision, trạng thái tồn và ID sự kiện trên Elasticsearch.
- Mỗi cấu hình chạy 60 giây ở 25 lệnh/s để làm nóng trước, 60 giây ở 125 lệnh/s để vào tải và 900 giây đo ở 125 lệnh/s. Hai lượt dùng cùng JAR cho từng service, cùng driver và batch 16. Tham số A/B là số worker. Lượt một worker đo từ 02:28 đến 02:43, lượt hai worker đo từ 02:49 đến 03:04 theo UTC+7.
- Giới hạn tài nguyên là Inventory và Search mỗi service 2 CPU/1 GiB, PostgreSQL 3 CPU/2 GiB, Elasticsearch 4 CPU/2 GiB, Debezium Connect 1 CPU/1 GiB và Kafka 2 CPU/1 GiB. Stack dùng Java 21, PostgreSQL 16, Kafka 7.5.0 với một partition cho topic tồn kho, Debezium 3.0.0.Final và Elasticsearch 8.11.0.
- Các percentile trong bảng tính trên lệnh phát trong cửa sổ đo. API có 112.500 mẫu phản hồi thành công và Elasticsearch có 18.750 mẫu mỗi lượt. Timer projector lấy chênh lệch bộ đếm trước và sau lượt chính, gồm 60 giây làm nóng ở 125 lệnh/s và thời gian xả hàng đợi. Số luồng chờ Hikari là đỉnh quan sát được qua lấy mẫu mỗi 5 giây.

## Kết quả A/B

| Chỉ số | 1 worker | 2 worker |
|---|---:|---:|
| Lệnh API hoàn thành trong cửa sổ đo | 124,999 lệnh/s | 124,999 lệnh/s |
| Lịch phát bị bỏ qua trong cửa sổ đo | 0 | 0 |
| p95 / p99 phản hồi API thành công | 14 / 74 ms | 16 / 123 ms |
| p99 từ phát lệnh đến Kafka tap | 4.996 ms | 4.976 ms |
| p50 / p95 / p99 từ phát lệnh đến Elasticsearch | 559 / 828 / **5.166 ms** | 543 / 831 / **5.156 ms** |
| Chờ trung bình trước khi claim | 157,17 ms | 167,30 ms |
| Chờ trung bình sau khi claim | **23,14 ms** | **12,20 ms** |
| Thời gian tính lại trung bình mỗi SKU | 4,72 ms | 5,29 ms |
| Số lần claim, gồm lần trả về rỗng | 28.837 | 36.070 |
| Số luồng chờ connection Hikari cao nhất lấy mẫu | 0 | 80 |
| HTTP 503 / timeout lấy connection | 0 / 0 | 0 / 0 |
| Số SKU xử lý đồng thời cao nhất | 1 | 2 |
| Batch lớn nhất ghi nhận | 16 | 16 |
| Lỗi projector / claim mất quyền | 0 / 0 | 0 / 0 |

Hai lượt đều đạt ngưỡng p95 2 giây và vượt nhẹ ngưỡng p99 5 giây của benchmark local. Các tiêu chí giữ tải, thông lượng Kafka, đối soát, xả hàng đợi và sức khỏe pipeline đều đạt. Tại Kafka tap, p99 của cả hai lượt đã xấp xỉ 5 giây. Lượt hai worker thực hiện thêm khoảng 25% số lần claim, tính cả lần trả về rỗng.

## Kiểm chứng tính đúng đắn

| Đối soát sau khi xả hàng đợi | 1 worker | 2 worker |
|---|---:|---:|
| Lệnh chấp nhận, stock movement, sự kiện PostgreSQL và sự kiện Kafka | 119.991 ở mỗi tầng | 119.993 ở mỗi tầng |
| Digest của tập ID sự kiện khớp giữa PostgreSQL và Kafka | Có | Có |
| SKU có tồn kho và projection Elasticsearch khớp | 10.000 / 10.000 | 10.000 / 10.000 |
| Dòng dirty và outbox chưa được cấp sequence | 0 / 0 | 0 / 0 |

`mvn verify` đạt 86/86 test Inventory trên PostgreSQL 16.15. Bảy ca mới kiểm tra worker mất lease, rollback trạng thái và outbox, dấu cập nhật mới, lease còn lại từ trước migration, giới hạn batch và hai SKU được xử lý đồng thời. [Kiểm thử projector](../../java/services/inventory-service/src/test/java/com/ecommerce/inventory/worker/AvailabilityProjectorIT.java)

Lượt tải dài trên bản triển khai trung gian phát hiện `RejectedExecutionException` và hàng đợi tăng. Bản cuối dùng `MATERIALIZED` để PostgreSQL chốt danh sách SKU một lần trong câu claim và gửi tối đa một tác vụ xử lý cho mỗi worker. Hai lượt trong bảng chạy lại trên bản cuối và dùng tiền tố riêng cho lượt làm nóng để truy vấn đối soát đếm đúng phạm vi. [Truy vấn claim](../../java/services/inventory-service/src/main/java/com/ecommerce/inventory/store/AvailabilityStore.java) · [Worker runner](../../java/services/inventory-service/src/main/java/com/ecommerce/inventory/worker/AvailabilityProjectorRunner.java)

## Mốc lịch sử trước thay đổi

| Chỉ số ở 125 lệnh/s trong 15 phút | Baseline 10/11/2026 | Bản mới mặc định 1 worker |
|---|---:|---:|
| p95 / p99 đến Elasticsearch | 16,96 / 22,42 s | 0,828 / 5,166 s |
| p99 phản hồi API thành công | 35 ms | 74 ms |
| HTTP 503 trong warm-up | 153 | 0 |
| Lịch phát bị bỏ qua trong cửa sổ đo | 117 | 0 |

p99 đến Elasticsearch của bản mới thấp hơn khoảng 77% so với mốc lịch sử. Baseline ngày 10/11 chạy từ mã `f3565f077132879d51d2e87125218cd4d80fe143` với 30 giây làm nóng ở 125 lệnh/s. Chênh lệch phản ánh hai lượt có build và quy trình làm nóng khác nhau. Để định lượng tác động của toàn bộ bản sửa, cần cùng điều kiện đo cho bản trước sửa và bản mới mặc định một worker.

## Dữ liệu đo

- Tên hai lượt cuối là `projector-20261129-fixed-1w` và `projector-20261129-fixed-2w`. Mỗi lượt có `environment.json`, `summary.json`, `gate.json`, `reconciliation.json`, `projector-checks.json`, snapshot Prometheus và timeline trong `.tools/inventory-projector-validation-20261129/loadtest/kafka-bench/results` của workspace benchmark. Mốc lịch sử lấy từ báo cáo `inventory-projector-concurrency-2026-11-10.md`, lượt baseline `inventory-workers-20261110-confirm-r2-baseline`.
- SHA-256 JAR Inventory là `ae7f5426c56bd4b3810e4a970c20f98bbaffa023c0118e713a621833ff36cdb2`. SHA-256 JAR Search là `f3d47466db85f8fb7ff34e11f898c6df40b8b1a60213203b5ba8a441a4b7aeb6`.
