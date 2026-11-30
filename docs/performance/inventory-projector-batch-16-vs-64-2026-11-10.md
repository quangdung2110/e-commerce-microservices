# Inventory Projector với batch 16 và 64 — 10/11/2026

Trong cặp đo này, batch 64 giảm p99 từ lúc phát lệnh đến Elasticsearch từ **27,55 xuống 15,96 giây**, khoảng **42%**. Đổi lại, SKU đã được nhận phải chờ lâu hơn để có worker rảnh. Cả hai cấu hình vẫn vượt ngưỡng p99 5 giây.

## Phương pháp

Cả hai cấu hình dùng cùng JAR thử nghiệm SHA-256 `b6f8fe23b5f47e1417f030d3d92f5f25cd09bc26450ce7b2fbc01dda828c4235`, cùng **2 worker**, cùng scheduler riêng cho sequencer. Dispatcher nhận tối đa số SKU cấu hình và đợi cả nhóm xong trước khi lấy nhóm tiếp theo. Tham số thay đổi là `inventory.workers.trial-batch-size`. Metric xác nhận cả hai cấu hình có lúc xử lý 2 SKU đồng thời. [Cấu hình batch 16](../../loadtest/kafka-bench/results/inventory-batch-size-ab-20261110-b16-2w/trial-config.json) · [Cấu hình batch 64](../../loadtest/kafka-bench/results/inventory-batch-size-ab-20261110-b64-2w/trial-config.json)

Mỗi lượt dùng stack Compose và dữ liệu mới, 30 giây warm-up và **15 phút ở 125 lệnh/giây**, đổi tồn `0 ↔ 1` trên 10.000 SKU. Hai lượt có cùng image ID, giới hạn tài nguyên và driver. Inventory có 2 CPU/1 GiB, PostgreSQL có 3 CPU/2 GiB. Batch 64 chạy trước. Lần khởi động đầu tiên của batch 16 dừng trước khi phát tải do broker Kafka thoát. Batch 16 sau đó chạy đủ 15 phút trên stack mới. [Harness](../../loadtest/kafka-bench/README.md) · [Môi trường batch 16](../../loadtest/kafka-bench/results/inventory-batch-size-ab-20261110-b16-2w/environment.json) · [Môi trường batch 64](../../loadtest/kafka-bench/results/inventory-batch-size-ab-20261110-b64-2w/environment.json)

## Kết quả

| Chỉ số | Batch 16 | Batch 64 |
|---|---:|---:|
| Chờ được nhận vào batch, trung bình | 2,42 s | 1,24 s |
| Chờ từ lúc nhận batch đến khi worker bắt đầu, trung bình | 19,2 ms | 62,0 ms |
| Chờ từ lúc đánh dấu SKU đến khi worker bắt đầu, trung bình | 2,44 s | 1,31 s |
| p95 đến Elasticsearch, mục tiêu ≤ 2 s | 12,68 s | 6,55 s |
| p99 đến Elasticsearch, mục tiêu ≤ 5 s | 27,55 s | 15,96 s |
| p99 phản hồi API thành công | 629 ms | 269 ms |
| Đỉnh số SKU dirty lấy mẫu trong cửa sổ đo | 3.648 | 2.463 |
| Lần gọi nhận việc, gồm lần trả về 0 SKU | 33.417 | 32.952 |
| HTTP 503 cả lượt | 175 | 86 |
| Lịch phát bị bỏ trong cửa sổ đo | 175 | 7 |
| Lệnh đã chấp nhận khớp sự kiện Kafka sau drain | 115.394 / 115.394 | 115.626 / 115.626 |

Độ trễ đến Elasticsearch đo từ lúc phát lệnh đến lúc realtime GET quan sát đúng cập nhật. Metric chờ của projector bao gồm warm-up và drain. Cả hai lượt đối soát đúng ID event giữa PostgreSQL và Kafka, không có sai lệch tồn kho hay projection trên đủ 10.000 SKU. [Batch 16 summary](../../loadtest/kafka-bench/results/inventory-batch-size-ab-20261110-b16-2w/summary.json) · [Batch 64 summary](../../loadtest/kafka-bench/results/inventory-batch-size-ab-20261110-b64-2w/summary.json) · [Batch 16 đối soát](../../loadtest/kafka-bench/results/inventory-batch-size-ab-20261110-b16-2w/reconciliation.json) · [Batch 64 đối soát](../../loadtest/kafka-bench/results/inventory-batch-size-ab-20261110-b64-2w/reconciliation.json)

## Diễn giải

- **Batch 64 giảm thời gian đợi trong hàng PostgreSQL trong cặp đo này.** Phần chờ bên trong batch tăng khoảng 43 ms trung bình, nhưng mức tăng đó nhỏ hơn mức giảm trước khi nhận việc. Tổng thời gian từ lúc đánh dấu đến lúc worker bắt đầu giảm khoảng 46%. [Metric batch 16](../../loadtest/kafka-bench/results/inventory-batch-size-ab-20261110-b16-2w/inventory-metrics-end.prom) · [Metric batch 64](../../loadtest/kafka-bench/results/inventory-batch-size-ab-20261110-b64-2w/inventory-metrics-end.prom)
- **Lượt nhận việc chỉ giảm khoảng 1,4%.** Batch 64 là giới hạn trên và nhiều lần lấy việc nhận ít hơn giới hạn. Số liệu chưa đủ để quy toàn bộ cải thiện p99 cho việc giảm giao dịch nhận SKU.
- **Kết quả batch 16 biến động giữa các lượt.** Lượt batch 16 hôm nay phát sinh thêm 88 lỗi API trong cửa sổ đo, tập trung quanh giây 898–900 kể từ lúc bắt đầu warm-up. Toàn bộ 86 lỗi của batch 64 được quan sát trong warm-up. Lượt batch 16 trước đó với cùng JAR, image, giới hạn và driver đạt p99 **15,73 giây**, gần mức **15,96 giây** của batch 64. Vì vậy 64 thắng cặp đo này, còn lợi thế ổn định chưa được xác nhận. [Timeline batch 16](../../loadtest/kafka-bench/results/inventory-batch-size-ab-20261110-b16-2w/timeline.jsonl) · [Timeline batch 64](../../loadtest/kafka-bench/results/inventory-batch-size-ab-20261110-b64-2w/timeline.jsonl) · [Lượt batch 16 trước](./inventory-projector-batch-ab-2026-11-10.md)

Batch 64 được áp dụng trong stack thử riêng. Stack đã được dọn, hai node kind đã chạy lại và đều **Ready** lúc khoảng 15:42 (UTC+7).
