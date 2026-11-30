# Inventory Projector với batch 16 SKU — 10/11/2026

Với cùng cách nhận việc và lịch riêng cho sequencer, tăng từ 1 lên 2 worker giảm **khoảng 30% p99 đến Elasticsearch** trong lượt 15 phút. Thời gian chờ trước khi nhận SKU giảm hơn một nửa. Cả hai cấu hình vẫn vượt ngưỡng p95 2 giây và p99 5 giây.

## Phép so sánh

Cả hai cấu hình dùng cùng JAR thử nghiệm SHA-256 `b6f8fe23b5f47e1417f030d3d92f5f25cd09bc26450ce7b2fbc01dda828c4235`. Dispatcher nhận tối đa 16 SKU, phân công cho pool và đợi nhóm xong trước khi lấy nhóm tiếp theo. Sequencer dùng scheduler riêng trong cả hai cấu hình. Chỉ tham số `inventory.workers.batch-workers` đổi giữa `1` và `2`. Metric số SKU đang xử lý đồng thời đạt đúng 1 và 2 tương ứng. [Cấu hình 1 worker](../../loadtest/kafka-bench/results/inventory-batch-ab-20261110-confirm-1w/trial-config.json) · [Cấu hình 2 worker](../../loadtest/kafka-bench/results/inventory-batch-ab-20261110-confirm-2w/trial-config.json)

Mỗi lượt bắt đầu từ stack Compose và bộ dữ liệu mới. Tải local là 125 lệnh điều chỉnh tồn/giây, đổi `0 ↔ 1` trên 10.000 SKU, với 30 giây warm-up. Inventory có 2 CPU/1 GiB, PostgreSQL có 3 CPU/2 GiB. Lượt 2 phút chạy theo thứ tự 1 rồi 2 worker. Lượt 15 phút đảo thứ tự. Độ trễ đến Elasticsearch tính từ lúc phát lệnh đến lúc realtime GET quan sát đúng bản cập nhật. Metric chờ trong projector tính trên tất cả SKU đã được xử lý, gồm warm-up và drain. [Harness](../../loadtest/kafka-bench/README.md)

## Kết quả 2 phút

| Chỉ số | 1 worker | 2 worker |
|---|---:|---:|
| Chờ trước khi nhận vào batch, trung bình | 24,50 s | 8,44 s |
| Chờ từ lúc nhận batch đến lúc worker bắt đầu, trung bình | 59,5 ms | 29,1 ms |
| p99 đến Elasticsearch | 36,61 s | 21,67 s |
| p99 phản hồi API thành công | 186 ms | 78 ms |
| HTTP 503 | 147 | 108 |

Hai worker giảm thời gian chờ và không phát sinh thêm lỗi API trong cửa sổ đo. Hai cấu hình đối soát thành công, nên cặp thử được đưa vào lượt 15 phút. [Summary 1 worker](../../loadtest/kafka-bench/results/inventory-batch-ab-20261110-screen-1w/summary.json) · [Summary 2 worker](../../loadtest/kafka-bench/results/inventory-batch-ab-20261110-screen-2w/summary.json)

## Kết quả 15 phút

| Chỉ số | 1 worker | 2 worker |
|---|---:|---:|
| Chờ trước khi nhận vào batch, trung bình | 2,62 s | 1,25 s |
| Chờ từ lúc nhận batch đến lúc worker bắt đầu, trung bình | 32,5 ms | 26,2 ms |
| p95 đến Elasticsearch, mục tiêu ≤ 2 s | 14,51 s | 6,29 s |
| p99 đến Elasticsearch, mục tiêu ≤ 5 s | 22,38 s | 15,73 s |
| Đỉnh hàng đợi dirty trong cửa sổ đo | 3.020 SKU | 2.343 SKU |
| p99 phản hồi API thành công | 382 ms | 198 ms |
| HTTP 503 cả lượt | 89 | 65 |
| Lịch phát bị bỏ trong cửa sổ đo | 714 | 91 |
| Lượt nhận việc, gồm lần lấy được 0 SKU | 28.662 | 45.050 |
| Lệnh chấp nhận khớp sự kiện Kafka sau drain | 115.067 / 115.067 | 115.613 / 115.613 |

Hai worker cải thiện cả hai khoảng chờ trung bình. Phần cải thiện lớn hơn nằm trước khi SKU được nhận vào batch, phù hợp với việc hàng đợi giảm. Phân bố thời gian chờ trong batch vẫn có lượt chậm. Cận trên của bucket chứa p99 tăng từ khoảng 179 lên 246 ms dù trung bình giảm. Cấu hình hai worker cũng gọi nhận việc nhiều hơn khoảng 57%, vì mỗi lần nhận tối đa 16 SKU và có thể lấy ít hơn khi hàng đợi thưa. CPU PostgreSQL lấy mẫu đạt đỉnh khoảng 234% với 1 worker và 232% với 2 worker, trên hạn mức 300%. [Metric 1 worker](../../loadtest/kafka-bench/results/inventory-batch-ab-20261110-confirm-1w/inventory-metrics-end.prom) · [Metric 2 worker](../../loadtest/kafka-bench/results/inventory-batch-ab-20261110-confirm-2w/inventory-metrics-end.prom) · [Dữ liệu tài nguyên 1 worker](../../loadtest/kafka-bench/results/inventory-batch-ab-20261110-confirm-1w/resources.jsonl) · [Dữ liệu tài nguyên 2 worker](../../loadtest/kafka-bench/results/inventory-batch-ab-20261110-confirm-2w/resources.jsonl)

Hai lượt dài đều vượt ngưỡng độ trễ, có HTTP 503 và có lịch phát bị bỏ. Sau drain, mỗi lượt khớp ID sự kiện PostgreSQL–Kafka và đối soát tồn kho, projection Elasticsearch của đủ 10.000 SKU. Kết quả xác nhận lợi ích của 2 worker **trong cấu hình batch 16**. Bản chỉ tách lịch và nhận batch lớn của lần thử trước đạt p99 15,27 giây trong một lượt khác. Hai kết quả gần nhau và cần đo đối chứng trực tiếp trước khi chọn giữa hai cách cấp việc. [Summary 1 worker](../../loadtest/kafka-bench/results/inventory-batch-ab-20261110-confirm-1w/summary.json) · [Gate 1 worker](../../loadtest/kafka-bench/results/inventory-batch-ab-20261110-confirm-1w/gate.json) · [Đối soát 1 worker](../../loadtest/kafka-bench/results/inventory-batch-ab-20261110-confirm-1w/reconciliation.json) · [Summary 2 worker](../../loadtest/kafka-bench/results/inventory-batch-ab-20261110-confirm-2w/summary.json) · [Gate 2 worker](../../loadtest/kafka-bench/results/inventory-batch-ab-20261110-confirm-2w/gate.json) · [Đối soát 2 worker](../../loadtest/kafka-bench/results/inventory-batch-ab-20261110-confirm-2w/reconciliation.json) · [Bài đo lần trước](./inventory-projector-concurrency-2026-11-10.md)

Bản thử nằm ở `.tools/inventory-projector-batch-ab-20261110/` và qua 64/64 kiểm thử Inventory. Stack benchmark đã được dọn. Hai node kind `ecommerce-mesh-control-plane` và `ecommerce-mesh-worker` đã chạy lại và được xác nhận **Ready** lúc khoảng 14:38 (UTC+7).
