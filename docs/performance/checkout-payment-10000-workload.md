# Workload và nghiệm thu: 10.000 phiên Checkout → thanh toán

Ngày chốt phạm vi: 24/10/2026 (Asia/Bangkok). Yêu cầu người dùng: 10.000 concurrent user tính trong giai đoạn Checkout tới thanh toán hoàn tất. Phạm vi concurrency đã được người dùng xác nhận; workload chi tiết và SLO bên dưới là tiêu chí đề xuất để triển khai/đo kiểm.

## 1. Định nghĩa bắt buộc

Một phiên bắt đầu ngay trước request Preview đầu tiên, sau khi user đã đăng nhập, có giỏ và địa chỉ. Nó kết thúc khi client quan sát Order `payment_status=PAID`. Các lần retry, recovery, polling và thời gian người mua kiểm tra đơn/nhập thanh toán thuộc cùng phiên, cùng user; không được đếm thành user mới.

`PAYMENT_READY`, PaymentIntent được tạo, provider trả `succeeded`, HTTP 202 và ticket admission đều **chưa** là thanh toán hoàn tất. Không đợi giao hàng/Order COMPLETED. Sau mốc PAID vẫn đo thêm hội tụ: Order PROCESSING, Inventory COMMITTED và Promotion confirm (nếu áp dụng). PAID không tự chứng minh post-payment đã hội tụ.

Phân biệt ba số: `in_journey` (phiên chưa kết thúc), `pending_payment` (đã có payment ready, còn tương tác/polling), `backend_in_flight` (request/activity đang chạy). User chỉ ở phòng chờ, trước Preview, được báo cáo riêng và không thay cho 10.000 phiên mục tiêu. Failure/timeout là kết quả lỗi, không phải completion thành công; công việc server có thể còn sống và phải drain/đối soát.

10.000 VU cấu hình, 10.000 request tích lũy hoặc 10.000 reservation tồn tại không chứng minh 10.000 phiên đồng thời. Bằng chứng là timeline start/end của từng phiên và tích phân số phiên đang mở. Chứng nhận steady state đòi hỏi concurrency thực tế ≥9.500 ít nhất 95% cửa sổ 30 phút, có replacement session và không tích lũy backlog vô hạn.

## 2. Dữ liệu và hành vi

| Thuộc tính | Profile mục tiêu |
|---|---|
| Identity | user khác nhau, JWT RS256 hợp lệ; login/refresh đo ở bài riêng |
| Giỏ | 60% một dòng, 30% ba dòng, 10% tám dòng; quantity=1 |
| Hot SKU | 80% đơn có cùng một SKU nóng; còn lại trải trên ít nhất 2.000 SKU |
| Kho | baseline một kho để bộc lộ contention; gate bổ sung nhiều kho trước production |
| Tồn kho | đủ cho toàn bộ cohort thành công; bài thiếu hàng là bài correctness riêng |
| Promotion | core không voucher; full profile 50% có voucher hợp lệ đủ budget |
| Xem lại đơn | uniform 5–15 giây sau Preview |
| Nhập/xác nhận thanh toán | uniform 20–40 giây sau PAYMENT_READY |
| Provider giả lập | create 100 ms, confirm 200 ms, retrieve 50 ms, webhook gửi ngay sau capture; đây là giả định, chưa phải latency Stripe production |
| Poll | submission tuân Retry-After; Order mỗi 2–3 giây có jitter, dừng khi terminal |
| Retry | Preview cùng key, Submit/recovery cùng checkout_token; số lần và tổng deadline hữu hạn; báo cả first-attempt và eventual success |

Profile `machine` đặt think time=0 để tìm trần backend. Profile `journey` dùng think time ở trên. Không suy ra TPS bằng cách chia 10.000 cho một timeout HTTP. Với khoảng 40 giây think time, mục tiêu có thể cần trên 200 completion/s, nhưng throughput thực tế phải đo từ cả thời gian máy và phân bố phiên.

Bộ sinh tải ghi cả think time dự kiến lẫn thời gian thực sự đã đợi, cùng event-loop delay. Open-arrival chỉ dùng để suy ra capacity khi tốc độ bắt đầu thực trong ±5% mục tiêu và p99 lateness ≤100 ms. Burst 10k phải chứng minh thời gian phát thực tế, mục tiêu ≤5 s; một peak actor không thay cho bằng chứng request đã tới server. Generator chung host không dùng để chứng nhận production dù các ngưỡng này đạt.

## 3. SLO đề xuất áp dụng cho gate này

Các ngưỡng dưới là quyết định benchmark khởi điểm, không phải năng lực hiện tại đã được chứng minh.

| Chỉ số | Ngưỡng |
|---|---|
| Eventual PAID của happy-path đủ hàng/đủ budget/provider success | ≥99,9% số phiên đã bắt đầu; timeout và 429/503 hết retry tính lỗi |
| Preview thành công | p95 ≤1 s, p99 ≤3 s |
| Bắt đầu Submit → PAYMENT_READY, gồm recovery | p95 ≤5 s, p99 ≤15 s |
| Provider capture → client thấy Order PAID | p95 ≤3 s, p99 ≤10 s |
| PAID → post-payment hội tụ | p99 ≤15 s; tất cả hội tụ sau drain |
| Tổng thời gian máy của phiên (trừ think time) | p95 ≤10 s, p99 ≤30 s |
| Journey timeout | 180 s; timed out vẫn phải đối soát công việc server sau drain |
| Đúng đắn | 0 trùng logical order/capture; 0 oversell; amount/currency/user/attempt khớp |
| Khả năng phục hồi | drain ≤5 phút sau ngừng tải; hết backlog submission/dispatch thuộc run hoặc liệt kê từng obligation chưa rõ |
| An toàn ở tải cao hơn capacity | phân loại kết quả rõ, bounded retry; healthy completion không sụp, tài nguyên/backlog có giới hạn |

Percentile thành công phải đi cùng failure rate và số sample. Timeout không được biến mất khỏi latency: giữ deadline/censored duration và báo riêng cohort đầy đủ. Cohort nhỏ <1.000 phiên không dùng để chứng nhận tỷ lệ 99,9%. Mốc 1.000 chỉ đủ độ phân giải một lỗi/0,1%, không tự là chứng nhận xác suất; nếu cần cận trên lỗi ≤0,1% ở mức tin cậy 95%, ngay cả khi không gặp lỗi cũng cần ít nhất 2.995 mẫu độc lập và điều kiện đo đại diện.

## 4. Trình tự đo mục 2

1. Smoke 1–5 phiên, xác minh chuỗi thật Gateway/auth → Checkout → Cart/User/Product → Order/Temporal → Inventory/Promotion/Payment → webhook/Kafka/CDC → Order PAID → Inventory COMMITTED.
2. Machine profile, open arrivals 1/5/10/25/50/100/150/200 phiên/s, tối thiểu 120 s/bậc; drain giữa các bậc, kiểm tra load generator theo kịp lịch. Lặp tối thiểu ba lần quanh điểm gãy.
3. Journey cohort tăng 100/500/1.000/2.500/5.000/10.000 user, báo concurrency thực và kết quả đầy đủ. Không retry thêm ngoài policy để che failure.
4. Chứng nhận trên generator và backend tách host, workload steady 10.000 phiên trong 30 phút; thêm burst cùng Submit và provider tail/timeout. Local shared-host chỉ là baseline chẩn đoán.
5. Chọn safe arrival rate dưới mức cao nhất lặp lại đạt mọi SLO, để 30% dự phòng. Tính riêng ngân sách preparation và debt hậu thanh toán. Nếu chưa có bậc đủ evidence, ghi **chưa xác định**, không lấy trần từng service làm safe rate.

## 5. Giới hạn provider và bằng chứng

Load test dùng provider simulator; production Payment service, Stripe SDK, webhook signature verification, inbox, Kafka, transactional outbox/CDC và Order saga vẫn chạy. Simulator không chứng nhận Stripe capacity, 3DS, trình duyệt/Elements, live latency hay TLS/mesh production. Stripe khuyến nghị mock provider cho load tests: https://docs.stripe.com/rate-limits#load-testing và https://docs.stripe.com/automated-testing.

Mỗi run lưu source/artifact hashes, image IDs, resource limits, cấu hình không chứa secret, thời gian, seed, trạng thái startup/connectors, raw session/request samples, metrics, DB/queue observations, provider counters và reconciliation. Tách warm-up, pilot lỗi setup, measured run và drain. Mọi thay đổi cấu hình phải được ghi; không tune production code trong baseline này.
