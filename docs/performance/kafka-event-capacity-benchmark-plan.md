# Kế hoạch benchmark Kafka event capacity

Ngày lập: 05/11/2026. Xem [kết quả đợt đo Kafka, Search và Inventory](kafka-event-capacity-benchmark-2026-11-05.md). Đợt đo đã dừng sau lượt 15 phút ở bậc 125; chưa xác nhận ngưỡng duy trì dài hạn.

## 1. Câu hỏi cần trả lời

Đo mức event/giây cao nhất **đã xác nhận duy trì ổn định**, với cấu hình, workload và SLO được cố định trước mỗi loạt chạy. Báo riêng ba kết quả:

| Phép đo | Đường đi | Ý nghĩa |
|---|---|---|
| A — Kafka transport | Generator → Kafka → consumer kiểm đếm | Khả năng nhận/truyền record với payload, partition và fan-out cụ thể |
| B — từng pipeline | Event hợp lệ → Kafka → consumer thật → trạng thái đích | Capacity của một pipeline, gồm DB/Elasticsearch hoặc hàng đợi tiếp theo |
| C — hệ thống tích hợp | API/nghiệp vụ → DB/outbox → Debezium → Kafka → consumer → kết quả nghiệp vụ | Capacity toàn hệ thống với workload cụ thể |

Kết quả chính để trả lời “hệ thống chịu được bao nhiêu event/s” là C. A và B giải thích giới hạn nằm ở đâu. Nếu chỉ thực hiện A, chỉ kết luận về Kafka transport.

## 2. Căn cứ từ repository

- `docker-compose.yml`: Kafka `confluentinc/cp-kafka:7.5.0`, một broker local, SCRAM-SHA-512/ACL, auto-create topic tắt.
- `infra/kafka/topics.txt`: các topic được khai báo có một partition; cần describe lại trạng thái runtime vì init không sửa topic đã tồn tại.
- `deploy/k8s/infra/kafka.yaml`: một replica, heap 512 MiB, memory limit 1 GiB, PVC yêu cầu 5 GiB. Đây là cấu hình khai báo, chưa xác nhận môi trường đang chạy.
- `infra/kafka/acls.txt`: phần lớn topic nghiệp vụ chỉ cho principal Debezium sở hữu ghi; không dùng credential service khác để phát tải giả.
- Order phát outbox qua Debezium đến `t.order.events` và `t.notification.transactional.v1`. Receipt observer chứng minh record đã được đọc lại, chưa chứng minh mọi consumer đã hoàn thành nghiệp vụ.
- `order-payment-consumer` nhận `t.payment.events.v2`, ACK sau durable inbox; cần đo tiếp quá trình xử lý workflow đến trạng thái đích.
- Search nhận catalog, inventory stock, review và control events. Consumer có thể ACK khi event không thuộc allowlist hoặc bị phân loại không khôi phục được. Riêng rating dùng update-by-query, khác chi phí catalog bulk.
- Payment nhận verified webhook ở `t.payment.webhooks.raw`; dữ liệu cần đúng envelope, key, subject, hash và trạng thái liên quan.
- `infra/observability/prometheus.yml` đã scrape Kafka exporter và nhiều service. Cần kiểm tra target Payment/Notification tùy profile, cùng metric nghiệp vụ còn thiếu trước khi chạy.
- Benchmark Submit → PAID trước đây đo CCU/completion, không chứng nhận Kafka EPS. Không chuyển đổi thành EPS bằng một hệ số event/đơn giả định.

## 3. Môi trường và preflight

Mặc định triển khai đầu tiên trên một Compose project benchmark riêng, network/database/volume riêng; dùng cùng version và cơ chế bảo mật của cấu hình cần đánh giá. Nếu mục tiêu là Kubernetes/mesh, phải chạy lại ở đó với đúng đường truyền thực tế.

Trước mỗi loạt chạy, lưu manifest gồm commit/source hash, image digest, CPU/RAM/heap, host/Docker VM limits, disk/storage class, số broker, partition/replication/min.insync.replicas, retention, consumer replica/thread, producer acks/idempotence/compression/batch/linger và connector config. Không nâng tài nguyên hoặc sửa timeout trong một loạt rồi gộp kết quả.

Describe topic và consumer assignment đang chạy; kiểm tra các connector/task RUNNING, lag thấp và DB/ES khỏe. Với một partition, một consumer group chỉ có tối đa một consumer được gán partition đó; thêm replica không tự chia nhỏ tải của partition. Nhiều topic và nhiều group vẫn có thể chạy song song.

Generator chạy trực tiếp trên Docker/Kubernetes network. Nếu chạy qua localhost/port-forward, ghi rõ đó là đường truyền được đo. Đo generator CPU, event-loop/scheduler delay và số phát trễ; có thể cần máy phát tải riêng để tránh tranh chấp cùng host.

Không tắt auth/ACL, validation, idempotency, limiter hoặc dependency thật chỉ để tăng số đo C. Provider thanh toán/email dùng simulator có latency/error profile cố định, không phát giao dịch hay email ra ngoài.

Tính dung lượng trước khi chọn thời lượng: 5.000 record/s × 1 KiB × 1.800 s ≈ 8,6 GiB payload trước overhead, replication và record phát sinh. PVC 5 GiB không đủ nếu giữ toàn bộ lượng này. Chuẩn bị storage/retention cho stack riêng, tính cả WAL/DB và tích lũy qua nhiều lượt; không chờ disk đầy mới dừng.

## 4. Workload

### A. Kafka transport

- Tạo topic riêng `bench.<run_id>.*` và benchmark principal/group riêng. Dùng một partition trước để đối chiếu baseline. Không ghi payload benchmark vào topic nghiệp vụ của stack dùng chung.
- Đo producer-only, sau đó producer + một consumer group, rồi nhiều group để đo fan-out. Consumer kiểm đếm ID/hash, không gọi nghiệp vụ; ghi rõ chế độ này.
- Payload ban đầu 1 KiB và 4 KiB là profile thăm dò, sau đó thay bằng phân bố kích thước đo được từ event thật. Nội dung có entropy gần dữ liệu thật, tránh chỉ lặp một chuỗi dễ nén.
- Baseline giữ acks/idempotence/compression/batch/linger như producer thực tế; nếu các producer khác nhau, ghi thành profile riêng. Có thể thêm profile `acks=all`, idempotence bật để so sánh, không gọi đó là cấu hình hiện tại nếu chưa xác minh.
- Công cụ Kafka producer/consumer perf phù hợp thăm dò transport. Khi cần event ID, phân bố key và đối soát, dùng generator có kiểm soát các trường này.
- Với một broker và replication factor 1, `acks=all` không tạo khả năng chịu mất một broker; kết quả không chứng nhận HA.

### B. Pipeline có consumer thật

Đo từng pipeline trước; mỗi pipeline có fixture và điều kiện hoàn thành riêng. Direct publish chỉ dùng trong stack riêng, qua principal benchmark được cấp quyền rõ ràng; giữ nguyên schema/key/header/ordering của event nguồn. Đây là phép đo bỏ qua producer/outbox nguồn.

| Pipeline | Đầu vào | Điều kiện hoàn thành |
|---|---|---|
| Search availability | `t.inventory.stock.events.v1` | SKU đã seed có revision/availability mong đợi trong read model; đo thêm thời gian query thấy được |
| Search catalog/rating | `t.product.events`, `t.review.events` | Catalog/rating thực sự cập nhật; đo riêng hai loại vì bulk và update-by-query khác nhau |
| Notification | `t.notification.transactional.v1` | Command được lưu và đạt trạng thái đích đã chọn: in-app khả dụng hoặc provider simulator chấp nhận; báo từng channel |
| Payment → Order | `t.payment.events.v2` | Có order/payment fixture hợp lệ, Order đạt trạng thái dự kiến và công việc liên quan được đối soát |

Search availability là bài khởi đầu dễ kiểm soát: seed đủ product/SKU hợp lệ, thay revision tăng dần và luân phiên trạng thái có thay đổi. Không replay cùng event ID hoặc gửi vào SKU không tồn tại để tạo số throughput no-op.

Chạy profile key phân bố đều trước, rồi profile hot-key: ví dụ 80% event vào 20% aggregate. Đây là giả định kiểm thử cần ghi rõ; thay bằng phân bố thật nếu có. Giữ thứ tự trên mỗi aggregate và không tạo chuyển trạng thái nghiệp vụ vô lý. Với một partition, profile này vẫn kiểm tra contention ở ứng dụng; tác động skew giữa partition chỉ đo được khi có nhiều partition.

Nếu một consumer coalesce nhiều revision thành trạng thái cuối, đối soát trạng thái/revision cuối và báo cả số event nhận lẫn số mutation thực hiện. Không bắt buộc số mutation bằng số event khi semantics cho phép coalescing.

Không đưa catalog control/reindex vào traffic bình thường trừ khi đó là workload cần đo. Tách duplicate, malformed, out-of-order và dependency failure thành các scenario riêng để không trộn fast-path bỏ qua với happy-path capacity.

### C. Hệ thống tích hợp — kết quả chính

Lấy workload qua các hành động nghiệp vụ thật: cập nhật catalog/tồn kho, checkout/thanh toán qua provider simulator và phát notification theo luồng hiện có. Dùng đủ fixture user/order/SKU/payment, ID mới và version đúng. Không tự phát một payment fact giả nếu dữ liệu nguồn tương ứng chưa tồn tại.

Nếu chưa có traffic thực tế, chạy các profile riêng (catalog/stock, checkout/payment, notification), sau đó chạy mixed profile. Tỷ lệ của mixed profile tính trên **hành động nguồn**, được chọn và ghi rõ trước chạy; tỷ lệ record Kafka là kết quả quan sát vì một hành động có thể sinh nhiều event. Không ghép tổng cực đại của từng profile thành capacity của hệ thống.

Đầu vào được điều khiển theo arrival rate của API/hành động nguồn. Đo thực tế record/s trên tập topic nghiệp vụ cố định và đếm logical event duy nhất theo `(event_id, destination_topic)` nếu contract có ID. Báo cả source action/s và Kafka record/s; không gán trước “một order = N event”.

Đối soát mọi consumer liên quan. Ví dụ checkout phải đạt client-visible PAID, Order inbox/workflow không tích lũy vô hạn, Cart/Review hoàn thành phần việc được contract yêu cầu và Notification đạt trạng thái riêng. PAID không chứng nhận toàn bộ fulfillment đã hoàn tất; chỉ include fulfillment nếu workload có delivery/return fixtures và terminal state tương ứng.

## 5. Cách tăng tải

Generator dùng **open-loop**: lên lịch độc lập với thời gian hoàn thành của event trước. Ghi scheduled, attempted, broker-acknowledged, failed, late và completed. Nếu không phát kịp, đánh dấu lượt không đủ tải, không tự giảm rate rồi gọi đó là một mức pass. Tránh gom toàn bộ event trễ thành burst bù.

| Giai đoạn | Tải và thời gian | Mục đích |
|---|---|---|
| Smoke | 1–10 event/s hoặc action/s, 2 phút | Kiểm tra hợp đồng, fixture, metric và đối soát |
| Warm-up | Tải thấp đã pass, 5 phút | Ổn định JVM/cache/connection/connector |
| Quét thô | B: 10 → 25 → 50 → 100 → 200 → 400 → 800… event/s; A có thể bắt đầu 100 → 500 → 1.000 → 2.000… | Mỗi bậc 1 phút ổn định + 3 phút đo; dừng tăng tại mức fail đầu |
| Thu hẹp | Giữa mức pass cuối và fail đầu, chia đôi đến khoảng cách ≤10% | Mỗi candidate 2 phút ổn định + 10 phút đo |
| Xác nhận | Candidate cao nhất pass, 3 lượt độc lập × 15 phút đo | Tìm mức cao nhất lặp lại được |
| Soak | 30–60 phút tại mức xác nhận, nếu đủ storage | Phát hiện backlog chậm, GC, leak, WAL và tail latency |
| Spike/recovery | 60% candidate trong 5 phút → 150% trong 60 giây → 60% trong 10 phút | Đo khả năng hồi phục; báo riêng capacity duy trì |

Các dãy trên là mức tải đề xuất, không phải dự báo năng lực. Với C, quét source action/s từ thấp, quan sát Kafka EPS thực tế; không dùng trực tiếp dãy event/s như thể mỗi action sinh một record.

Giữa các candidate, ngừng phát và drain đến baseline. Mặc định drain deadline 120 giây cho pipeline ngắn, cấu hình riêng cho workflow dài trước chạy; quá deadline là fail. Các lượt xác nhận dùng fixture/run ID mới và cùng điều kiện warm-state. Candidate fail thì giảm tải và xác nhận lại, không lấy lần pass đơn lẻ cao nhất.

## 6. Metric và cách đếm

Thu thập service/host metric mỗi 5–15 giây; giữ raw counter và timestamp. Histogram và event samples phải đủ để đo tail latency; báo đầy đủ timeout/chưa hoàn tất, không chỉ latency của event thành công.

| Lớp | Chỉ số bắt buộc |
|---|---|
| Generator/producer | Target/attempted/ACK rate, byte/s, unique IDs, final errors, retries, send latency p95/p99, scheduler lateness |
| Kafka | Record/byte in-out theo topic, ACK/request latency, partition/group lag và tuổi event cũ nhất, CPU/GC/disk/network, auth/quota errors, ISR nếu replication >1 |
| Debezium/Connect | Task status, source-to-Kafka delay, queue utilization, emitted rate, replication slot/WAL retained bytes |
| Consumer | Fetched/handled/applied/skipped/invalid/retried/DLQ rate, commit rate, rebalance, handler latency, business completion latency |
| Hàng đợi sau Kafka | Inbox pending/oldest age, workflow/outbox pending, notification delivery backlog và retry backlog |
| Dependency | DB CPU/locks/IO/connection pending, Elasticsearch indexing/update-by-query/refresh pressure, Redis/Temporal/provider latency |

Kafka exporter hiện có giúp xem offset/lag; cần bổ sung/kiểm tra broker JMX nếu muốn request latency và broker-specific metrics. Không giả định exporter này có toàn bộ JMX hoặc histogram p99. Kiểm tra metric thực tế trước khi viết PromQL.

`records-consumed-rate` là tốc độ đọc record, không chứng minh ghi DB/ES hay workflow hoàn tất. `records-lag-max` phía client cũng không thay cho committed lag của từng group và backlog nghiệp vụ.

Quy ước báo cáo:

- Kafka physical EPS = số record broker nhận thành công trong cửa sổ / thời lượng cửa sổ. Chốt allowlist topic nghiệp vụ; loại heartbeat, internal, DLQ/retry khỏi số chính và báo riêng. Không dùng tổng bytes network làm payload throughput.
- Unique published EPS = số cặp `(event_id, destination_topic)` mới được xác nhận publish / thời lượng; cùng ID trên hai destination là hai delivery dự kiến. Producer retry có thể làm physical và unique count khác nhau.
- Completion EPS theo pipeline/group = số logical event hoặc action đạt điều kiện hoàn thành trong cửa sổ / thời lượng. Với C, báo thêm action completion/s.
- Một event có nhiều consumer group tạo nhiều delivery. Đối soát theo `(event_id, destination_topic, consumer_group)` và expected action; không yêu cầu tổng completed của tất cả group bằng tổng produced.
- Giữ cohort những event/action bắt đầu trong cửa sổ, chờ drain để kiểm tra đầy đủ. Báo throughput trong cửa sổ và số hoàn thành sau cửa sổ riêng; không cộng drain vào numerator rồi chia cho thời gian phát tải.
- Tách thời gian commit nguồn → ACK Kafka, ACK Kafka → durable intake, intake → trạng thái nghiệp vụ và read-model visibility. Đồng bộ clock khi lấy timestamp giữa máy; dùng monotonic clock cho duration nội bộ.
- Không lấy chênh lệch offset hoặc số row còn trong outbox làm bằng chứng độc lập về unique event chưa giao. Offset/row có thể gồm traffic khác, record trùng hoặc row đã giao nhưng chưa đến hạn trim. Đo theo run ID, receipt/cursor và semantics từng service.

## 7. Gate pass/fail

Chốt gate trước khi chạy. Những ngưỡng dưới đây là **đề xuất ban đầu**, không phải SLO hiện có hoặc số đo đã đạt:

1. **Tải hợp lệ:** attempted và ACK rate trung bình đạt ≥99% target ở A/B; scheduling lateness p99 ≤100 ms. C kiểm tra arrival rate hành động nguồn tương tự. Nếu API/producer bị backpressure, báo fail tại tầng đó; nếu generator tự bão hòa, ghi invalid để tăng năng lực generator và chạy lại.
2. **Đúng dữ liệu:** không mất event/action sau drain; không double-effect về tiền/tồn/trạng thái, không revision sai. Duplicate/redelivery được ghi nhận và chỉ pass nếu idempotency đúng. Baseline không có unexpected invalid/skip/DLQ hoặc lỗi nghiệp vụ cuối cùng; traffic intentionally ignored theo allowlist được thống kê riêng.
3. **Backlog ổn định:** sau warm-up, committed Kafka lag và mọi hàng đợi nghiệp vụ không có xu hướng tăng kéo dài; tuổi event không tăng liên tục. Xem slope/rolling window, không yêu cầu lag tức thời luôn bằng 0. Nếu backlog tăng liên tục 3 phút, candidate fail dù ACK rate cao. Cửa sổ dài xác nhận phải loại được hiện tượng tích lũy chậm; sau stop phải drain trong deadline.
4. **Latency:** A thử p99 producer ACK ≤100 ms. B pipeline ngắn thử p95 publish → business completion ≤1 s và p99 ≤3 s; ghi read visibility riêng. C dùng SLO của từng hành trình đã chốt trước chạy, không áp 3 s chung cho checkout/payment/email/workflow. Nếu chưa chốt SLO C, chỉ kết luận capacity theo backlog/correctness, không gọi là đạt toàn bộ SLO.
5. **Sức khỏe:** không restart/OOM, connector FAILED, lỗi auth hoặc terminal producer error. Retry thoáng qua không tự động làm fail nếu đã được kiểm đếm, không mất dữ liệu và vẫn đạt mọi gate; báo retry rate.
6. **Lặp lại:** cả ba lượt xác nhận đều pass. Báo khoảng `[mức pass cao nhất, mức fail thấp nhất]`, không tuyên bố trần tuyệt đối vượt quá độ phân giải và thời lượng bài đo.

Dừng phát tải mới nếu disk sử dụng ≥80%, có nguy cơ cạn dung lượng theo tốc độ tăng, OOM/restart, connector FAILED hoặc tuổi backlog vượt deadline. Vẫn thu diagnostics và drain nếu có thể; không xóa/reset offset để biến lượt fail thành pass. CPU cao là tín hiệu chẩn đoán, tự nó chưa chứng minh bottleneck hoặc fail.

Sau khi xác nhận, mức vận hành khởi điểm có thể chọn khoảng 60–70% sustainable capacity. Đây là headroom đề xuất cần xác thực bằng traffic/spike/failure profile, không phải bảo đảm đáp ứng mọi sự cố.

## 8. Lượt scale và sự cố bổ sung

Chỉ làm sau baseline: trên topic/stack mới, thay một biến mỗi lần, ví dụ partition 1 → 3 → 6, rồi consumer replica phù hợp; tiếp theo CPU/DB/batch nếu cần. Giữ aggregate key/ordering đúng, lưu assignment và so sánh cùng workload. Không sửa partition topic đang dùng chung chỉ để benchmark.

Fault scenario riêng tại khoảng 60–70% capacity: restart một consumer, tạm dừng connector hoặc làm DB/provider simulator chậm có giới hạn; đo mất/trùng side effect, rebalance và recovery. Không gộp các cửa sổ fault vào healthy maximum. Với một broker, restart broker là outage/recovery test, không phải failover HA.

## 9. Báo cáo và thứ tự triển khai

Mỗi run lưu `manifest.json`, `workload.json`, samples/counters theo thời gian, latency histogram, lag/backlog, dependency metrics, summary và reconciliation. Không ghi password/token/raw webhook chứa dữ liệu nhạy cảm. Nếu chưa implement instrumentation nào, đánh dấu thiếu thay vì suy diễn từ metric gần giống.

| Run/profile | Source action/s | Target input EPS | ACK EPS / MiB/s | Unique EPS | Business completion/s | p99 end-to-end | Lag/oldest-age trend | Errors/DLQ | Drain | Gate |
|---|---:|---:|---|---:|---:|---|---|---|---|---|
| Chưa chạy | — | — | — | — | — | — | — | — | — | — |

Thứ tự thực hiện: inventory runtime/metrics → A một partition → B Search availability → các pipeline B còn lại → C single-profile và mixed-profile → xác nhận/soak → spike/recovery → scale/fault riêng.

Kết luận cuối phải có dạng: “Với cấu hình X và workload Y, mức cao nhất đã xác nhận là Z unique business event/s, tương ứng P physical Kafka record/s và Q action/s; hoàn thành theo SLO T, qua ba lượt 15 phút và soak S phút, không tích lũy backlog. Mức fail kế tiếp là F, triệu chứng là …”. Nếu chỉ đo A/B, thay phạm vi kết luận tương ứng.

## Tham khảo

- [Apache Kafka 3.5 — Monitoring](https://kafka.apache.org/35/operations/monitoring/): producer/consumer throughput, lag, broker và Connect metrics.
- [Apache Kafka 3.5 — Producer configs](https://kafka.apache.org/35/configuration/producer-configs/): acks, idempotence, compression, batching và buffering.
- [Repository: topic inventory](../../infra/kafka/topics.txt), [ACL](../../infra/kafka/acls.txt), [Order outbox](../../java/services/order-service/src/main/resources/kafka/README.md).
- [Benchmark Submit → PAID đã có](submit-paid-capacity-2026-10-24.md): đối chiếu phạm vi CCU và end-to-end, không thay thế benchmark Kafka EPS.
