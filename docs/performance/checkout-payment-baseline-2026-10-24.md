# Baseline Checkout → PAID — 24/10/2026

Đã chốt định nghĩa workload/SLO đề xuất và đo baseline end-to-end trên stack local tách biệt. **Chưa đạt và chưa chứng nhận mục tiêu 10.000 phiên Checkout → client thấy PAID.** Xem [workload và tiêu chí nghiệm thu](checkout-payment-10000-workload.md), [kết quả tổng hợp từng lượt](checkout-payment-baseline-evidence-2026-10-24/) và [lệnh chạy lại](../../loadtest/checkout-bench/README.md).

## Phạm vi và phương pháp

Đã xây bộ đo tại [loadtest/checkout-bench](../../loadtest/checkout-bench/README.md). User/JWT/giỏ/địa chỉ là dữ liệu tổng hợp được chuẩn bị ngoài cửa sổ tải. Mỗi user có một logical journey; retry dùng cùng Preview key/checkout token. Thành công chỉ khi client thấy Order PAID. Tiếp tục kiểm tra PROCESSING, Inventory COMMITTED, Payment SUCCESS/capture journal và voucher USED; lỗi/timeout vẫn nằm trong mẫu số.

Production source hiện tại được build lại: sáu Java service và ba Go service. Đây là working tree có sẵn thay đổi, không phải clean Git HEAD; JAR hashes, source hashes trong phạm vi đã ghi và Go image IDs xác định các artifact đo. Không sửa application source trong baseline. Stripe Java SDK thật gọi một HTTP simulator qua test-only launcher, webhook được ký và đi qua Payment inbox/Kafka/outbox/Debezium/Order saga thật. Không gọi Stripe live/sandbox cho tải lớn, không ghi thẳng trạng thái PAID vào DB. Login issuer/JWKS và thao tác người mua được giả lập; gateway-auth vẫn verify JWT và đọc revocation Redis thật.

Profile full: 50% có voucher, 80% đơn có SKU nóng, 60% một dòng/30% ba dòng/10% tám dòng, một kho, đủ hàng và budget. Journey có review 5–15s và nhập thanh toán 20–40s. Machine profile bỏ think time. Create/confirm/retrieve provider giả định 100/200/50ms, chưa hiệu chuẩn từ live Stripe.

Đo trên Windows/Docker Desktop 16 CPU, 15,97GB RAM Docker; còn stack observability dùng chung host. Stack benchmark có project/network/volumes riêng. PostgreSQL 3 CPU/2GiB; Temporal 1 CPU/768MiB; Order và Inventory 2 CPU/768MiB mỗi service; Java còn lại 1 CPU/768MiB, heap 384MiB; Kafka 2 CPU/1GiB; Connect 1 CPU/1GiB. Gateway/auth ban đầu mỗi service 1 CPU/256MiB. Các con số là envelope thí nghiệm, không phải cấu hình production được chứng nhận. Image IDs, JAR/source hashes và resource limits được lưu theo từng lượt.

## Tải mở sau warm-up

Mỗi bậc phát trong 120s và theo dõi toàn cohort tới kết quả cuối/deadline, không cắt bỏ phần drain. Generator phát đúng khoảng 1/5/10 phiên/s, p99 lateness ≤17ms. Các percentile dưới tính trên phiên thành công, đi cùng tỷ lệ thất bại; duration mọi phiên được giữ trong raw samples.

| Arrivals/s | Client PAID / phiên | p99 Submit → Ready | p99 thời gian máy | Peak journey |
|---:|---:|---:|---:|---:|
| 1 | 120/120 | 0,694s | 3,043s | 4 |
| 5 | 592/600 | 134,148s | 136,646s | 259 |
| 10 | 706/1.200 | 160,835s | 163,514s | 890 |

1/s đạt các ngưỡng latency/success quan sát của bài đo, nhưng 120 mẫu không chứng nhận tỷ lệ 99,9%. 5/s và 10/s không đạt SLO. Ở 10/s có 53.011 response 429, phần lớn từ polling trên cùng IP nguồn; đây là hành vi quota thực của cấu hình test, không phải trần throughput toàn hệ thống với nhiều IP.

Đối soát 10/s thấy 707 Payment SUCCESS/Order PAID/Inventory COMMITTED/capture journal, trong khi client chỉ thấy 706 thành công. Có hai đơn chưa thanh toán được hủy qua API sau khi lưu audit, không tính thành completion. Điều này xác nhận timeout client không chứng minh giao dịch chưa được nhận/capture.

Một sample chậm ở 5/s có Ready latency 146s: khoảng 137s trôi qua trước khi Order persist submission, sau đó khoảng 8,7s tới checkpoint. History cho thấy workflow task đầu chờ khoảng 6,6s; các activity riêng lẻ của sample chạy 41–189ms. Temporal chạm trần 1 CPU trong các lượt tải cao; Hikari pending của các Java service không được quan sát vượt 0 ở nhịp lấy mẫu. Đây là bằng chứng có queue/recovery delay trước và trong orchestration; không đủ để quy mọi latency cho stock row hay tuyên bố chỉ có một bottleneck.

### Lặp ở 2 phiên/s trên profile Linux/Gateway RAM cao

Sau các lượt overload, chạy thêm ba cohort độc lập, mỗi lượt 240 phiên trong 120s, audit ngay sau khi kết thúc. Dùng Gateway 1GiB/auth 512MiB, Linux generator 2 CPU/3GiB, cùng application artifact; không so sánh trực tiếp để suy tăng throughput với nhóm Windows/Gateway 256MiB phía trên.

| Lượt | Client PAID | p99 Submit → Ready | p99 thời gian máy | Peak journey | p99 start lateness |
|---|---:|---:|---:|---:|---:|
| r1 | 240/240 | 3,213s | 5,886s | 12 | 3ms |
| r2 | 240/240 | 1,402s | 3,708s | 8 | 2ms |
| r3 | 240/240 | 1,248s | 3,767s | 8 | 2ms |

Cả ba lượt đạt các SLO latency/success quan sát và đối soát, không có obligation chưa giải quyết trong audit. Actual arrivals xấp xỉ 2/s; không có HTTP 429. Tổng 720 phiên vẫn chưa đủ chứng nhận xác suất lỗi ≤0,1%, thời gian đo cũng ngắn hơn gate steady. Đây là điểm local lặp lại thành công; chưa phải safe production rate hay điểm gãy đã được xác định trên profile này.

## Cohort và chẩn đoán tài nguyên

| Profile | Client PAID / phiên | Peak journey | Kết quả |
|---|---:|---:|---|
| Journey 100 cùng vào | 100/100 | 100 | p99 Ready 22,2s, chưa đạt SLO Ready |
| Journey 1.000 cùng vào | 163/1.000 | 1.000 | 837 phiên hết retry ở Preview 503 |
| Journey 10.000, Gateway 256MiB | 0/10.000 | 10.000 | Gateway OOMKilled, exit 137; chưa tạo Order |
| Journey 10.000, Gateway 1GiB/auth 512MiB, Windows generator | 13/10.000 | 10.000 | Không còn Gateway OOM; generator có stall lớn, chỉ dùng chẩn đoán |
| Journey 10.000, Gateway 1GiB/auth 512MiB, Linux generator | 204/10.000 | 10.000 | 2,04% client PAID; độ trễ phát/xử lý burst không đạt tiêu chí |

Lượt 10k đầu lưu được OOM state trước khi recreate Gateway. Lượt tăng RAM giữ nguyên application source và CPU, nhưng cũng cải thiện batching log của generator: không dùng hai lượt này làm A/B throughput để quy toàn bộ khác biệt cho RAM. Windows generator của lượt thứ hai có p99 event-loop delay 201ms, max 34,6s và p99 start lateness 5,36s; không đạt tiêu chí generator cho một burst ≤5s. Có 406 quote, 129 payment-ready, 13 client-visible PAID; sau drain có 129 durable PAID và 52 unpaid orders được hủy riêng qua API. Các con số này không chứng nhận capacity backend.

Lượt Linux chạy Node trong container 2 CPU/3GiB, đi thẳng Docker network tới Gateway. Backend, provider và Gateway/auth resource profile giữ như lượt RAM cao. Có 362 quote hợp lệ, 284 payment-ready, 209 phiên biết capture và 204 client PAID. p99 Ready 112,6s và thời gian máy 143,3s chỉ tính trên các phiên thành công; 97,96% phiên không đạt completion trong bài đo. 5.620 phiên hết retry Preview với network failure, 2.745 nhận Preview 504; raw samples giữ toàn bộ lỗi. 14 response 200 không đọc được body làm harness cũ báo exception; giữ nguyên chúng là failure trong kết quả. Harness hiện tại đã bổ sung recovery cùng Preview key cho trường hợp này, không sửa ngược số liệu cũ.

Linux generator không OOM; p99 event-loop delay 57,9ms nhưng max 10s và p99 start lateness 6,71s, vượt cửa sổ burst mong muốn 5s. Log completion suy ngược thời điểm middleware được gọi cho thấy 10.000 actor qua auth, 9.928 actor qua Checkout Preview; p99 invocation lag tương ứng 42,7s và 52s. Những mốc này gồm cả upstream queue, không phải timestamp TCP ingress và không tách riêng được generator/network/Gateway queuing. Peak 10.000 logical session vì thế không chứng minh 10.000 request cùng được backend xử lý. Actual mean concurrency của cohort khoảng 3.674, không phải steady 10.000.

Audit Linux lúc 02:06 UTC ngày 24/10, khoảng 8 giờ sau run kết thúc, thấy 311 Order: 211 PAID/PROCESSING với payment/capture/stock khớp, 100 CANCELLED do PAYMENT_TIMEOUT. Client chỉ thấy 204 PAID; bảy đơn PAID còn lại không được tính thành công client. Durable timestamps của 100 đơn bị hủy đều muộn hơn mốc kết thúc run +5 phút. **Audit muộn không chứng minh drain ≤5 phút** và không đủ xác định nguyên nhân của khoảng trễ trên shared desktop; không suy kết luận về scheduler production từ khoảng trống quan sát này.

## Đúng đắn, khả năng lặp lại và giới hạn

Các cohort đã tạo/capture được đơn đều được đối soát theo từng user/order/payment: binding user/attempt/amount/currency, một capture journal, Inventory commitment và wallet discount. Không quan sát trùng logical order, lệch bucket/counter-reservation, journal mất cân bằng hoặc voucher confirm sai ở các audit đã hoàn tất. Lượt không tạo được Order được đánh dấu `exercised=false`; không dùng nó làm bằng chứng financial correctness.

Tồn kho/budget được cố ý cấp dư để đo happy-path capacity. Kết quả không thay cho thử nghiệm tranh hàng hữu hạn, nhiều kho, Stripe Elements/3DS, TLS/mesh hay HA production. Provider simulator không chứng nhận Stripe capacity. Chỉ một peak 10k không thỏa gate 10k steady trong 30 phút.

Giữ nguyên các setup pilot: lỗi routing trước smoke và lượt 5/s dùng recovery harness cũ. Lượt 5/s cũ đã đánh dấu excluded vì coi 404 SUBMISSION_NOT_FOUND là terminal thay vì replay cùng token sau khi xác nhận chưa nhận. Không dùng chúng chọn safe rate. Smoke/warm-up cũng được tách khỏi bảng capacity.

Repo lưu các bảng tổng hợp từng lượt. Bộ evidence local đầy đủ gồm session/request samples nén gzip, metrics, Docker stats, DB observations, provider counters, OOM/exit state, reconciliation/cleanup, Temporal timeline, source/artifact hashes và image/resource provenance. Manifest kiểm tra số phiên, user duy nhất, số request theo stage/status và checksum từng file. Không đưa JWT, private signing key, checkout token hoặc client secret vào các bảng tổng hợp trong repo. Bản harness tương ứng từng lượt được giữ để giải thích thay đổi cách ghi log/recovery; launcher Java nằm trong source harness hiện tại.

Snapshot cuối toàn stack sau các lượt đo/cleanup ghi 3.197 Order PAID/PROCESSING, 3.197 Payment SUCCESS và Inventory COMMITTED; 154 đơn chưa trả tiền đã CANCELLED/stock RELEASED. Workflow dispatch đều STARTED, message đều DELIVERED; hai CDC connector/task đều RUNNING. Đây là trạng thái cuối toàn bộ thí nghiệm, không phải bằng chứng drain trong deadline của từng run. Stack benchmark đã được dừng riêng sau khi lưu evidence; dữ liệu/volume được giữ, stack dùng chung không bị dừng.

12 test cho thống kê/concurrency, Submit recovery và Preview recovery đều pass. Các test này kiểm tra bộ đo; không thay cho service integration tests hay gate load test production.

## Kết luận và phần chưa được chứng nhận

Với định nghĩa mới, user ngoài Preview/phòng chờ không được dùng để đủ 10.000 CCU. Khoảng 40s think time cộng thời gian máy vài giây gợi ý steady target ở mức hơn 200 completed journey/s; phải đo lại trên cấu hình mục tiêu thay vì suy từ benchmark dispatcher/Reserve.

Admission trước Checkout giúp giới hạn tải vào, nhưng không tự chứng minh 10.000 người đã ở trong Checkout có thể đi tới PAID đúng SLO. Bước thiết kế tiếp theo phải tính cả ngân sách tạo đơn và nghĩa vụ sau payment-ready/đã capture, đồng thời chứng minh backend đạt throughput cần thiết.

Chưa xác định safe production arrival rate. Mức 1/s quan sát đạt SLO trên envelope local là một điểm đo, không phải khuyến nghị cấu hình production. Đã dừng các bậc cao hơn sau khi quan sát SLO thất bại và OOM; không quét tiếp tới 200/s trên cùng desktop. Các mốc 500/2.500/5.000 và gate 10k steady 30 phút chưa chạy. Cần generator riêng/nhiều source IP, môi trường backend mục tiêu, provider latency được hiệu chuẩn, lặp quanh điểm gãy trên cùng profile và kiểm chứng topology production trước khi chốt ngân sách admission.
