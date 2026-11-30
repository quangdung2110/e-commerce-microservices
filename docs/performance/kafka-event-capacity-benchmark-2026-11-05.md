# Kết quả benchmark Kafka — 05/11/2026

Đợt đo đã dừng theo yêu cầu sau lượt 15 phút ở bậc 125. **Chưa xác nhận được ngưỡng duy trì dài hạn.** Với luồng Inventory → Search, 100 yêu cầu/s đạt trong 90 giây (99,90 event Kafka/s). Bậc 125 đạt trong 3 phút nhưng không đạt trong 15 phút. Kết quả chỉ áp dụng cho workload và cấu hình ghi bên dưới.

Phép đo được thực hiện trong Compose project `kafka-event-bench`, với Kafka 7.5.0 một broker, một partition, replication factor 1 và SCRAM-SHA-512/ACL. Docker Desktop có 16 vCPU và 14,87 GiB RAM; Kafka được giới hạn 2 CPU, 1 GiB RAM và heap 512 MiB. Dữ liệu, topic, network, volumes và credential là fixture tách biệt. Hai node của `ecommerce-mesh` được tạm dừng theo yêu cầu đã được chấp thuận trong lúc đo.

Mã benchmark và cách chạy lại: [harness](../../loadtest/kafka-bench/README.md). Kịch bản ban đầu: [benchmark plan](kafka-event-capacity-benchmark-plan.md).

## Kafka transport: 1 KiB, một producer, một group

Phát theo open-loop, `acks=all`, idempotence bật, không nén, `linger.ms=0`. Consumer kiểm sequence ID và CRC32 của mỗi record. Cửa sổ đo mỗi bậc 45 giây sau 15 giây warm-up. Gate p99 ACK ≤100 ms.

| Mục tiêu (record/s) | ACK trong cửa sổ (record/s) | p99 ACK | p99 publish → consumer đọc | Gate |
|---:|---:|---:|---:|---|
| 1.000 | 1.000,00 | 65 ms | 66 ms | Đạt |
| 4.000 | 3.999,82 | 17 ms | 19 ms | Đạt |
| 8.000 | 7.999,51 | 14 ms | 16 ms | Đạt |
| 16.000 | 15.998,82 | 1.874 ms | 1.874 ms | Không đạt p99 ACK |

8.000 record/s tương ứng khoảng 7,81 MiB/s payload. Ở 16.000 record/s, tất cả record được đối soát sau drain, không có retry hoặc bỏ lịch phát được ghi nhận; tỷ lệ ACK gần đủ không cứu được tail latency. Đây là khoảng quét ban đầu `[8.000 đạt, 16.000 không đạt]`. Snapshot CPU thưa chưa đủ để quy toàn bộ tail latency cho broker, GC, disk hoặc generator.

Evidence: [manifest transport](../../loadtest/kafka-bench/results/transport-pilot-suite.json) · [bậc 8.000](../../loadtest/kafka-bench/results/transport-pilot-screen-8000/summary.json) · [bậc 16.000](../../loadtest/kafka-bench/results/transport-pilot-screen-16000/summary.json).

### Chạy lại 16.000 record/giây để tìm nguyên nhân

Chạy bảy lượt trên broker riêng với một partition, payload 1 KiB, 15 giây warm-up và 45 giây đo. Giữ 2 CPU và heap JVM 512 MiB. Bốn lượt đầu đổi ngưỡng retention theo thứ tự 768 MiB, 2 GiB, 2 GiB, 768 MiB. Sau đó tăng giới hạn RAM container lên 2 GiB cho hai lượt ở retention 768 MiB, rồi hạ về 1 GiB cho lượt cuối. Các lượt dùng chung broker, mỗi lượt có topic riêng. Số đo bổ sung gồm JMX, Linux cgroup, log broker và Java Flight Recorder.

| Lượt | RAM broker | Retention mỗi partition | ACK/s | p99 ACK | Lịch bỏ qua trong cửa sổ đo |
|---|---:|---:|---:|---:|---:|
| A1 | 1 GiB | 768 MiB | 14.742,33 | 5.536 ms | 55.333 |
| B1 | 1 GiB | 2 GiB | 15.999,38 | 1.994 ms | 0 |
| B2 | 1 GiB | 2 GiB | 15.997,73 | 47 ms | 0 |
| A2 | 1 GiB | 768 MiB | 15.999,20 | 46 ms | 1 |
| C1 | 2 GiB | 768 MiB | 15.998,44 | 43 ms | 1 |
| C2 | 2 GiB | 768 MiB | 15.999,36 | 63 ms | 2 |
| Quay lại A | 1 GiB | 768 MiB | 15.999,36 | 92 ms | 0 |

Trong lượt B1, producer tiếp tục phát khoảng 16.000 record/giây nhưng có những giây ACK về bằng 0. Broker ghi nhận `Produce LocalTimeMs` lên tới **2.080 ms** trong đợt khựng quanh giây 28–30 kể từ đầu lượt. Cgroup ghi khoảng **1,58 giây chờ I/O toàn phần** trong khoảng quan sát 2,57 giây quanh cùng đợt, với bộ đếm thời gian bị giới hạn CPU giữ nguyên trong các mẫu đó. Log không ghi lần dọn segment theo dung lượng nào trong lượt B1. Lượt C2 ghi nhận Kafka lên lịch và xóa file segment trong cửa sổ đo, với p99 **63 ms**. [Timeline B1](../../loadtest/kafka-bench/results/retention-rca-nov05-2048-2/timeline.jsonl) · [JMX](../../loadtest/kafka-bench/results/retention-rca-nov05/broker-jmx.csv) · [Cgroup](../../loadtest/kafka-bench/results/retention-rca-nov05/broker-cgroup.txt) · [Log segment C2](../../loadtest/kafka-bench/results/retention-mem2g-nov05-768-2/broker-events.log).

Nguyên nhân trực tiếp quan sát được trong lượt tái hiện là broker bị chậm trên đường xử lý ghi, đồng thời tiến trình bị chặn bởi I/O. Cú khựng có thể xảy ra khi topic còn dưới ngưỡng dọn segment. Lượt ban đầu thiếu số đo cùng thời điểm để truy ngược chính xác. Dữ liệu lượt chạy lại chưa định vị được nguồn chờ I/O sâu hơn, chẳng hạn đĩa ảo của Docker Desktop hay cơ chế ghi bộ đệm của hệ điều hành.

Biện pháp thử trên cấu hình này là tăng giới hạn container Kafka từ **1 GiB lên 2 GiB** và giữ heap JVM ở **512 MiB** để dành chỗ cho bộ đệm file. Cả hai lượt đạt ngưỡng p99 ACK ≤100 ms. Mỗi lượt bỏ qua một hoặc hai lịch phát nên vẫn trượt tiêu chí giữ tải của harness. Consumer đối soát đủ mọi record đã phát. Lượt quay về 1 GiB cũng đạt, vì vậy đây là biện pháp giảm rủi ro đã đo trong cửa sổ ngắn. Cần các lượt dài hơn ở 2 GiB để xác nhận tải 16.000 record/giây ổn định. [Lượt 2 GiB](../../loadtest/kafka-bench/results/retention-mem2g-nov05/runs.json) · [Lượt quay về 1 GiB](../../loadtest/kafka-bench/results/retention-revert1g-nov05/runs.json).

## Pipeline Search availability

Phát CloudEvent có SKU đã seed, revision tăng và ID mới vào `t.inventory.stock.events.v1`. Consumer Search, cơ chế bulk update, projector product cards và Elasticsearch chạy thật. Search: 2 CPU/1 GiB, heap 512 MiB. Elasticsearch: 4 CPU/2 GiB, heap 1 GiB. Mỗi mẫu latency xác minh đúng revision, boolean tồn kho và event ID bằng realtime GET. Gate p95 ≤1 s, p99 ≤3 s. Phép đo này không bao gồm Inventory API, CDC nguồn hoặc độ trễ storefront query thấy product card mới.

| Mục tiêu (event/s) | ACK (event/s) | p99 cập nhật | Committed lag lớn nhất được lấy mẫu | Gate |
|---:|---:|---:|---:|---|
| 100 | 100,00 | 362 ms | 27 | Đạt 45 s |
| 400 | 400,00 | 373 ms | 142 | Đạt 45 s |
| 1.000 | 1.000,00 | 268 ms | 114 | Đạt 45 s |
| 2.000 | 1.999,98 | 370 ms | 392 | Đạt 45 s |
| 3.000 | 2.999,87 | 926 ms | 2.343 | Đạt 45 s |
| 5.000 | 4.999,73 | 29.382 ms | 101.477 | Không đạt latency và backlog |

Lượt setup trước đó ở 100/s bị loại: 300 event dùng lại revision của smoke test và được guard chống stale bỏ qua. Sau đó harness tự đọc revision cao nhất trước mỗi lượt và kiểm tra trạng thái cuối của tất cả SKU nhận event thành công. [Manifest Search](../../loadtest/kafka-bench/results/search-pilot-r2-suite.json).

Ở bậc 5.000, p99 Kafka ACK chỉ **18 ms** nhưng committed lag tăng mạnh. Sau drain, trạng thái cuối của các SKU vẫn đúng. Việc drain được không khiến bậc này đạt capacity duy trì. Khoảng quét cho pipeline này là `[3.000 đạt, 5.000 không đạt]` trong cửa sổ 45 giây.

## Inventory → PostgreSQL/outbox → Debezium → Kafka → Search

Generator đi vào API `stock-adjustments` ở mạng nội bộ benchmark với trusted admin headers. Mỗi lệnh đổi một SKU `0 ↔ 1`, lần lượt trên 10.000 SKU. Luồng gồm giao dịch Inventory, projector, sequencer, connector Debezium thật, Kafka và cập nhật Elasticsearch. Giới hạn Inventory 2 CPU/1 GiB, PostgreSQL 3 CPU/2 GiB, Connect 1 CPU/1 GiB. Gate p95 ≤2 s, p99 ≤5 s, không tích backlog và đối soát đủ sau drain.

| Mục tiêu (yêu cầu/s) | Record Kafka/s trong cửa sổ | p99 API → Elasticsearch | Gate |
|---:|---:|---:|---|
| 10 | 10,00 | 726 ms | Đạt smoke 25 s; 300/300 sau drain |
| 25 | 25,04 | 696 ms | Đạt quét 45 s |
| 50 | 49,76 | 840 ms | Đạt quét 45 s |
| 100 | 99,16 | 1.423 ms | Lượt hiệu chỉnh; bỏ 2 lịch phát lúc warm-up |

Ở lượt hiệu chỉnh 100/s, PostgreSQL có đúng 5.998 command được chấp nhận, 5.998 stock movement, 5.998 event; digest ID khớp với Kafka và 5.998 SKU cập nhật khớp ở Elasticsearch. Hai lịch chưa gửi trong warm-up làm kỳ vọng tính trên toàn bộ lịch cũ sai hai SKU. Harness sau hiệu chỉnh đối soát trạng thái dựa trên các lệnh thật sự thành công và vẫn loại mọi lịch bị bỏ qua trong cửa sổ đo.

Record/s trong bảng quét đầu được đếm theo producer record timestamp. Lượt sau hiệu chỉnh đếm theo thời điểm Kafka tap thực sự đọc được event, để producer timestamp không làm số trong cửa sổ cao giả tạo lúc CDC bị trễ. Không cộng event trong drain vào throughput steady. [Smoke summary](../../loadtest/kafka-bench/results/inventory-smoke-02/summary.json) · [đối soát smoke](../../loadtest/kafka-bench/results/inventory-smoke-02/reconciliation.json) · [manifest quét đầu](../../loadtest/kafka-bench/results/inventory-pilot-suite.json).

| Mục tiêu | Cửa sổ | API hoàn thành/s | Kafka tap event/s | p99 API → Elasticsearch | Gate |
|---:|---:|---:|---:|---:|---|
| 50/s | 90 s | 50,00 | 49,93 | 803 ms | Đạt |
| 100/s | 90 s | 99,97 | 99,90 | 1.238 ms | Đạt |
| 200/s | 90 s | 199,84 | 142,22 | 40.544 ms | Không đạt throughput, backlog, latency và 12 lịch bị bỏ qua trong steady |
| 150/s | 180 s | 149,99 | 149,09 | 5.401 ms | Không đạt latency; throughput và đối soát đạt |
| 125/s | 180 s | 124,99 | 125,16 | 2.003 ms | Đạt |
| 137/s | 180 s | 136,99 | 137,06 | 4.503 ms | Không đạt p95 ≤2 s; throughput và đối soát đạt |

**Điểm nghẽn quan sát ở 200/s nằm trước Kafka.** p99 phản hồi API chỉ 48 ms, nhưng p99 từ phát lệnh đến tap Kafka là 40,30 s. Hàng đợi SKU cần tính availability đạt 6.446 mục và tuổi lâu nhất 37,18 s trong các mẫu; outbox chưa sequenced có tuổi lớn nhất 1,37 s. Lag Search không tăng kéo dài. Sau khoảng 40,24 s drain, toàn bộ 23.988 lệnh đã phát đều có movement, event ID khớp và trạng thái cuối đúng. Điều này định vị vùng cần phân tích là Inventory availability projector và các giao dịch của nó; chưa chứng minh một nguyên nhân chi tiết như thiếu CPU, DB locks hay scheduling.

Evidence: [bậc 100](../../loadtest/kafka-bench/results/inventory-capacity-screen-100/summary.json) · [bậc 200](../../loadtest/kafka-bench/results/inventory-capacity-screen-200/summary.json) · [tài nguyên và hàng đợi ở 200](../../loadtest/kafka-bench/results/inventory-capacity-screen-200/resources.jsonl) · [manifest quét và xác nhận](../../loadtest/kafka-bench/results/inventory-capacity-suite.json).

### Lượt xác nhận 15 phút ở bậc 125

| Chỉ số | Quét 3 phút | Xác nhận 15 phút |
|---|---:|---:|
| API hoàn thành trong cửa sổ (lệnh/s) | 124,99 | 123,51 |
| Kafka tap trong cửa sổ (event/s) | 125,16 | 120,43 |
| p95 API → Elasticsearch | 1,66 s | 19,56 s |
| p99 API → Elasticsearch | 2,00 s | 25,67 s |
| Lỗi ở bước gọi API | 0 | 171 (158 HTTP 503; 13 lỗi client không có mã HTTP) |
| Lịch phát bị bỏ qua trong cửa sổ đo | 0 | 1.156 |
| Lệnh được chấp nhận / event duy nhất, gồm warm-up và drain | 26.247 / 26.247 | 114.923 / 114.923 |
| Drain sau khi ngừng phát | 1,41 s | 24,22 s |
| Kết luận | Đạt | Không đạt |

Ở lượt dài, số lệnh đã được chấp nhận nhưng tap chưa thấy tăng từ trung bình khoảng 120 ở 30 giây đầu lên 2.186 ở 30 giây cuối; cực đại quan sát là 2.741. Hàng đợi availability có mẫu đạt 2.433 SKU, mục lâu nhất chờ 23,62 s. p99 từ phát lệnh đến Kafka tap là 25,45 s, so với 25,67 s đến Elasticsearch. Các số này định vị phần lớn thời gian chờ ở khâu Inventory trước Kafka.

Sau drain, 114.923 lệnh được chấp nhận khớp đúng 114.923 stock movement và 114.923 ID sự kiện giữa PostgreSQL và Kafka. Tất cả 10.000 SKU đối soát đúng trạng thái tồn và đúng projection cuối; hàng đợi dirty và outbox chưa sequenced đều về 0. Kết quả này không xóa lỗi ở bước gọi API hoặc biến tải 125/s thành mức đạt.

Harness tự bắt đầu warm-up của mức 100/s sau khi 125/s không đạt. Lượt đó được dừng theo yêu cầu trước cửa sổ đo và không tính vào kết quả. Không thực hiện lượt xác nhận dài tiếp theo, soak hoặc thu hẹp thêm ngưỡng transport. [Tổng hợp lượt 15 phút](../../loadtest/kafka-bench/results/inventory-capacity-confirm-1-125/summary.json) · [đối soát](../../loadtest/kafka-bench/results/inventory-capacity-confirm-1-125/reconciliation.json) · [timeline](../../loadtest/kafka-bench/results/inventory-capacity-confirm-1-125/timeline.jsonl) · [tài nguyên và hàng đợi](../../loadtest/kafka-bench/results/inventory-capacity-confirm-1-125/resources.jsonl).

Các số liệu chỉ áp dụng cho profile Kafka transport, Search availability và luồng cập nhật tồn kho đã đo. Checkout, Payment, Order, Notification, workload trộn và Kubernetes/mesh cần đo riêng để kết luận capacity của các luồng đó.

Đã dọn riêng container, network và volume của `kafka-event-bench`, giữ evidence trên workspace. Đã khởi động lại `ecommerce-mesh-control-plane` và `ecommerce-mesh-worker`; `kubectl get nodes` xác nhận cả hai node `Ready`. Bốn test gate của harness đều pass.
