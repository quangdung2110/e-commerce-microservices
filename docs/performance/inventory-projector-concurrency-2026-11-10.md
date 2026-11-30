# Thử nghiệm concurrency của Inventory Projector — 10/11/2026

Tách lịch chạy `ExportSequencer` giảm p99 đến Elasticsearch từ **22,42 xuống 15,27 giây** trong lượt 15 phút ở 125 lệnh/s. Cả hai cấu hình vẫn vượt ngưỡng p99 5 giây. Bản thử hai worker nhận việc theo slot chậm hơn bản tách lịch trong lượt sàng lọc, đồng thời phát sinh nhiều giao dịch nhận SKU hơn.

## Cấu hình và phạm vi

- Mỗi lượt dùng stack Compose `kafka-event-bench` và dữ liệu mới. Generator đổi tồn kho `0 ↔ 1` trên 10.000 SKU, ở 125 lệnh/s với 30 giây warm-up. Đường đo đi qua Inventory, PostgreSQL, Debezium, Kafka, Search và realtime GET của Elasticsearch. Đây là bài đo local của đường điều chỉnh tồn, không bao gồm truy vấn storefront hay Reserve. [Harness](../../loadtest/kafka-bench/README.md)
- Giới hạn Inventory là 2 CPU/1 GiB, PostgreSQL 3 CPU/2 GiB, Search 2 CPU/1 GiB và Elasticsearch 4 CPU/2 GiB. Baseline chạy JAR khớp mã nguồn `f3565f077132879d51d2e87125218cd4d80fe143`. Các lượt thử dùng JAR riêng, SHA-256 `dabc4ec171ef9609efcb01068624a023c302df2f2415eb4342254a0d397bef47`.
- **Tách lịch** giữ một projector xử lý tuần tự theo batch và chạy sequencer trên scheduler riêng. **Hai worker** giữ sequencer riêng và chỉ nhận tối đa số SKU tương ứng với số slot projector còn rảnh. Cả hai bản thử dùng cùng code kiểm tra quyền sở hữu lease khi hoàn tất và cùng bổ sung timer. Bản thử được recreate sau khi stack sẵn sàng, nên các dependency có thêm một khoảng chờ trước khi phát tải.

## Sàng lọc trong 2 phút

| Cấu hình | p95 / p99 đến Elasticsearch | Đỉnh hàng đợi dirty | HTTP 503 | Đỉnh CPU PostgreSQL lấy mẫu | Kết quả |
|---|---:|---:|---:|---:|---|
| Baseline | 46,39 / 47,40 s | 4.923 SKU | 351 | 143,14% | Không đạt |
| Tách lịch | 18,63 / 19,57 s | 2.524 SKU | 56 | 182,67% | Không đạt |
| Hai worker | 23,98 / 24,34 s | 2.992 SKU | 76 | 273,78% | Không đạt |

Timer ghi **229 lần nhận việc cho 18.294 lượt tính lại** ở bản tách lịch và **18.526 lần nhận việc cho 18.308 lượt tính lại** ở bản hai worker. Timer đếm cả lần nhận việc không lấy được SKU. Dispatcher thường chỉ thấy một slot vừa rảnh, nên chạy thêm một giao dịch nhận việc cho gần như mỗi SKU. Điều này làm mất lợi thế gom nhiều SKU trong một lần nhận việc. CPU PostgreSQL lấy mẫu ở bản hai worker đạt 273,78% trên hạn mức 300%. Theo ngưỡng 270% đặt trước khi đo, cấu hình bốn worker được bỏ qua. [Baseline](../../loadtest/kafka-bench/results/inventory-workers-20261110-screen-baseline/summary.json) · [Tách lịch](../../loadtest/kafka-bench/results/inventory-workers-20261110-screen-split/inventory-metrics-end.prom) · [Hai worker](../../loadtest/kafka-bench/results/inventory-workers-20261110-screen-rolling-2/inventory-metrics-end.prom) · [Tài nguyên hai worker](../../loadtest/kafka-bench/results/inventory-workers-20261110-screen-rolling-2/resources.jsonl)

## Xác nhận trong 15 phút

| Chỉ số | Baseline | Tách lịch |
|---|---:|---:|
| API hoàn thành trong cửa sổ đo | 124,87 lệnh/s | 124,98 lệnh/s |
| p99 phản hồi API thành công | 35 ms | 320 ms |
| p99 từ phát lệnh đến Kafka tap | 22,22 s | 15,21 s |
| p95 đến Elasticsearch (mục tiêu ≤ 2 s) | 16,96 s | 8,78 s |
| p99 đến Elasticsearch (mục tiêu ≤ 5 s) | 22,42 s | 15,27 s |
| Đỉnh hàng đợi dirty trong cửa sổ đo | 2.814 SKU | 2.156 SKU |
| Tuổi dirty lớn nhất lấy mẫu trong cửa sổ đo | 22,35 s | 17,55 s |
| HTTP 503 trong warm-up | 153 | 61 |
| Lịch phát bị bỏ qua trong cửa sổ đo | 117 | 8 |
| Lệnh chấp nhận khớp event duy nhất sau drain | 115.432 / 115.432 | 115.833 / 115.833 |

Tách lịch giảm khoảng **32% p99 đến Elasticsearch**, nhưng p99 API thành công tăng từ 35 lên 320 ms. Hai lượt đều trượt ngưỡng độ trễ, có lỗi lúc warm-up và bỏ lịch phát trong cửa sổ đo. Cả hai khớp ID sự kiện PostgreSQL–Kafka, không có sai lệch tồn hoặc projection trên 10.000 SKU và hàng đợi về 0 sau drain. [Baseline summary](../../loadtest/kafka-bench/results/inventory-workers-20261110-confirm-r2-baseline/summary.json) · [Baseline gate](../../loadtest/kafka-bench/results/inventory-workers-20261110-confirm-r2-baseline/gate.json) · [Baseline đối soát](../../loadtest/kafka-bench/results/inventory-workers-20261110-confirm-r2-baseline/reconciliation.json) · [Tách lịch summary](../../loadtest/kafka-bench/results/inventory-workers-20261110-confirm-r2-split/summary.json) · [Tách lịch gate](../../loadtest/kafka-bench/results/inventory-workers-20261110-confirm-r2-split/gate.json) · [Tách lịch đối soát](../../loadtest/kafka-bench/results/inventory-workers-20261110-confirm-r2-split/reconciliation.json)

Log baseline xác nhận có request đợi connection quá 3 giây khi pool Hikari đã có đủ 24 connection và có 63 thread chờ. Cuối hai lượt, Hikari ghi lần lượt 155 và 64 lần timeout lấy connection. Số liệu này định vị một vấn đề trong warm-up. Cần lấy thêm thời gian giữ connection, chờ khóa và chạy SQL để giải thích vì sao pool hết chỗ. [Metric baseline](../../loadtest/kafka-bench/results/inventory-workers-20261110-confirm-r2-baseline/inventory-metrics-end.prom) · [Metric tách lịch](../../loadtest/kafka-bench/results/inventory-workers-20261110-confirm-r2-split/inventory-metrics-end.prom)

## Kết luận và khôi phục

- Giữ tách lịch là ứng viên để thử tiếp. Nếu thử lại song song, nên giữ khả năng gom một nhóm SKU nhỏ mỗi lần nhận việc, giới hạn số SKU đã nhận và đo chi phí nhận việc cùng thời gian lấy connection. Kết quả hiện tại gồm một lượt đo dài mỗi cấu hình.
- Bản thử chạy qua **64/64 kiểm thử Inventory** trên PostgreSQL riêng, gồm hai ca mới về lease bị thay thế và dấu cập nhật mới. Thư mục thử nghiệm nằm ở `.tools/inventory-projector-bench-20261110/`.
- Lượt xác nhận đầu bị reset kết nối khi đọc metric Search trước khi phát tải. Cặp 15 phút báo cáo ở trên được chạy lại từ stack mới. Retry chỉ áp dụng cho các yêu cầu đọc kiểm tra từ host. Driver tải giữ nguyên cách phát và ghi lỗi.
- Hai node kind `ecommerce-mesh-control-plane` và `ecommerce-mesh-worker` đã được chạy lại. Kubernetes xác nhận cả hai **Ready** lúc khoảng **13:14 ngày 10/11/2026 (UTC+7)**. Container và volume của stack benchmark đã được dọn.
