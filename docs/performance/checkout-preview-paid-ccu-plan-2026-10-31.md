# Kịch bản tìm CCU duy trì: Preview → client thấy PAID

Ngày lập: 31/10/2026. Kịch bản đã được triển khai trong `loadtest/checkout-bench`; chiến dịch đo đang chạy. Tài liệu này mô tả phương pháp, không thay thế báo cáo kết quả.
Kế thừa workload và SLO trong [checkout-payment-10000-workload.md](checkout-payment-10000-workload.md).

## 1. Mục tiêu và phạm vi

Tìm mức N cao nhất đã xác nhận đạt tiêu chí trên một cấu hình cố định, bằng closed-loop có replacement, không dùng burst để thay cho CCU duy trì. Báo khoảng giữa mức đạt và mức không đạt, không gọi là trần tuyệt đối của kiến trúc.

- Bắt đầu phiên ngay trước lần Preview đầu tiên; kết thúc tại lần client đầu tiên đọc Order `payment_status=PAID`, hoặc tại failure/deadline 180s.
- Login, cấp identity, giỏ và địa chỉ ở ngoài cửa sổ đo. Preview, retry/recovery, thời gian xem lại đơn, thanh toán và polling nằm trong phiên.
- Mỗi slot dùng một user/cart mới. Khi client thấy PAID hoặc phiên thất bại, slot nhận user mới trong thời gian phát tải. Failure vẫn nằm trong mẫu số và phải đối soát.
- Công việc hậu PAID tiếp tục được theo dõi và dùng tài nguyên thật nhưng không giữ slot CCU. Sau timeout, nghĩa vụ server còn tồn tại được tính riêng; không tăng deadline để che lỗi.
- CCU thực tại t là số interval `[startedAt, paidAt hoặc failedAt/deadline)` đang mở. Báo peak, mean theo thời gian, p5/p50/p95 và tỷ lệ thời gian ở ít nhất 95% N.
- Tách `in_journey`, `pending_payment`, HTTP in-flight, post-payment backlog và nghĩa vụ còn sống của phiên timeout. Không đếm người ở phòng chờ trước Preview vào CCU.

## 2. Hai profile riêng

| Profile | Hành vi | Mục đích |
|---|---|---|
| Journey, bài chính | Sau Preview chờ uniform 5–15s; sau PAYMENT_READY chờ uniform 20–40s; poll Order 2–3s có jitter | CCU với hành vi mua hàng đã giả định |
| Machine, bài phụ | Think time bằng 0; giữ nguyên service/provider/poll policy | Độ nhạy khi người dùng gửi giao dịch nhanh; báo ngưỡng riêng |

Giữ seed và phân bố cố định: giỏ 60% một dòng / 30% ba dòng / 10% tám dòng, quantity=1; 80% đơn có một SKU nóng, còn lại trải ít nhất 2.000 SKU; một kho; full profile 50% có voucher. Cấp đủ tồn kho và voucher cho toàn bộ fixture pool. Core không voucher có thể chạy chẩn đoán riêng, không thay thế full profile.

Provider simulator create/confirm/retrieve 100/200/50ms, webhook ngay sau capture. Không gọi Stripe thật. Không coi kết quả là capacity Stripe/3DS/trình duyệt. Think time dự kiến và thực tế phải được lưu. Không kéo dài think time giữa các bậc để nâng CCU.

## 3. Cấu hình và dữ liệu trước đo

1. Dùng Compose project/network/volume benchmark riêng; giữ nguyên stack đang phát triển.
2. Ghim source/image, số replica, CPU/RAM/heap, DB pool, deadline/retry, Gateway limiter và cấu hình provider. Lưu manifest theo từng run. Thay cấu hình tạo thành chiến dịch mới.
3. Chạy generator Linux; nếu cần chứng nhận cấu hình triển khai, tách host generator khỏi backend và mô phỏng nhiều IP người dùng. Single-IP qua Gateway đo cả giới hạn per-IP; báo đúng envelope đó, không tắt limiter âm thầm.
4. Chuẩn bị user/cart mới trước mỗi run; không seed hoặc tái tạo giỏ trong cửa sổ đo. Pool phải đủ cả warm-up, ramp, steady và replacement. Ước lượng theo completion rate pilot, cộng dự phòng; hết pool làm run INVALID.
5. Giữ observability cố định giữa mọi bậc; không tắt giữa chừng. Ghi cả CPU/RAM/paging host và generator.
6. Đảm bảo healthy/readiness, CDC RUNNING, queue thuộc run trước đã drain, không còn obligation chưa giải quyết; ghi snapshot trước đo.

## 4. Các gate

### Gate chất lượng chính

| Chỉ số | Điều kiện đạt |
|---|---|
| Eventual client-visible PAID | ≥99,9% mọi phiên bắt đầu trong cửa sổ steady, theo dõi hết deadline |
| Preview, gồm recovery cùng key | p95 ≤1s; p99 ≤3s |
| Submit → PAYMENT_READY, gồm recovery | p95 ≤5s; p99 ≤15s |
| Capture → client thấy PAID | p95 ≤3s; p99 ≤10s |
| Tổng thời gian máy | p95 ≤10s; p99 ≤30s; trừ think time thực, giữ cả số dự kiến để phát hiện scheduling lag |
| PAID → hội tụ hậu thanh toán | p99 ≤15s; tất cả nghĩa vụ thuộc run được giải quyết sau drain |
| CCU thực | ≥0,95N trong ít nhất 95% cửa sổ steady; báo thêm tỷ lệ giữ đủ N |
| Generator | event-loop p99 ≤100ms, không hết fixture/OOM, không bỏ slot hoặc thiếu lịch; heartbeat/timer drift và replacement gap được lưu |
| Đúng đắn | 0 duplicate order/capture, 0 oversell, user/attempt/amount/currency khớp; tiền/tồn/voucher đối soát đạt |
| Drain | ≤5 phút sau ngừng phát phiên mới; timestamp chứng minh, audit muộn không thay thế |
| Backlog | Đo time series; không tăng kéo dài trong steady; nếu xu hướng không rõ thì lặp dài hơn, chưa xác nhận |

Giữ failure/timeout trong toàn cohort, báo censored duration/deadline riêng; percentile của mẫu thành công không được trình bày như toàn bộ phiên. Đo cả cohort bắt đầu trong steady và request hoàn tất trong steady để thấy ảnh hưởng biên.

### Gate không ghi nhận lỗi, báo song song

Tìm thêm N_zero: mọi phiên PAID, 0 measured HTTP ≥400/network/unreadable response, 0 Java HTTP 5xx delta, 0 provider webhook failure, correctness/drain đạt. HTTP 202 pending hợp lệ. Retry thành công không xóa request error trước đó. Đây là gate nghiêm hơn về lỗi; vẫn áp dụng latency và tính hợp lệ ở trên. Báo riêng N_zero và N_SLO, không gộp hai khái niệm.

## 5. Trình tự chạy

| Giai đoạn | Tải / thời gian | Quyết định |
|---|---|---|
| Smoke | 1 rồi 5 phiên | Kiểm tra toàn chuỗi Preview → PAID → post-payment, recovery, raw log và reconciliation |
| Warm-up | 5 CCU, tối thiểu 3 phút; kéo dài nếu JVM/pool chưa ổn định | Loại khỏi kết quả capacity, vẫn giữ samples |
| Quét thô Journey | N=5, 10, 20, 40, 80, 160…; mỗi mức ramp 60s, ổn định ít nhất 120s, steady 5 phút | Dừng tăng khi gặp mức không đạt; không cần cố chạy tới 10k |
| Thu hẹp | Giữa L đạt và H không đạt; lấy trung điểm, làm tròn số nguyên | Tiếp tục tới H−L ≤max(1, ceil(5% L)); lặp nếu kết quả không đơn điệu |
| Xác nhận | Candidate, mức thấp liền kề và mức cao liền kề; 3 lượt độc lập mỗi mức, steady 30 phút/lượt | Candidate phải đạt cả ba, generator hợp lệ, sample đủ, drain/audit đạt |
| Đối chứng overload | Khoảng 120% candidate, tối đa 3 phút | Kiểm tra từ chối có kiểm soát, bounded retry và phục hồi; không dùng để nâng ngưỡng đạt |
| Machine riêng | Quét lại từ thấp, cùng cách tăng và xác nhận | Báo capacity riêng, không so CCU trực tiếp với Journey |

Mỗi mức là run riêng, drain/đối soát trước mức kế tiếp. Khởi đầu N slot được rải trong ramp rồi duy trì closed-loop; không dồn cả N vào một millisecond. Không đưa ramp/ổn định/warm-up vào mẫu steady. Dùng user mới nhưng ghi kích thước DB trước/sau vì dữ liệu tích lũy có thể đổi hiệu năng. Ba lượt độc lập nghĩa là run và fixture mới, cùng resource/warm-up policy; không xóa volume tùy tiện.

Nếu lượt fail chỉ vì generator/fixture/JWT/harness thì INVALID, không kết luận backend fail. Nếu Gateway trả 429 trong topology đang đo thì là lỗi thật của envelope đó, ghi bottleneck ở Gateway/per-IP. Khi cần đa IP phải chạy thành profile mới.

Người dùng đã chọn **ba lượt 30 phút**, không kéo dài để đủ 3.000 phiên. Báo số phiên thực tế và tỷ lệ thành công quan sát được; không chứng nhận xác suất lỗi ≤0,1%. Ngay cả 3.000 mẫu cũng không tự chứng nhận lỗi production ≤0,1%: các mẫu có thể phụ thuộc nhau và môi trường chưa đại diện.

## 6. Điều kiện dừng sớm

- Dừng cấp phiên mới ngay khi phát hiện capture trùng, oversell hoặc sai tiền/user; giữ bằng chứng và đối soát mọi nghĩa vụ.
- Dừng tăng bậc khi có OOM hoặc phiên thất bại ≥5% trong cửa sổ cuộn 60s với ít nhất 20 phiên kết thúc; cũng dừng khi hệ thống mất readiness 30s liên tục. Ghi fail thay vì loại samples xấu.
- Generator OOM/hết fixture/lệch thời gian nghiêm trọng: dừng và đánh INVALID.
- Luôn để phiên đã bắt đầu chạy tới deadline rồi drain; nếu hết ngân sách drain mà còn việc, ghi từng obligation, không gọi cleanup hủy đơn là thành công.

## 7. Các điểm đã hoàn thiện trong harness

Triển khai ngày 31/10/2026:

- `ccu=true` nhả slot ngay khi client thấy PAID. Observer riêng theo dõi Order PROCESSING, Inventory COMMITTED và voucher USED; công việc hậu PAID vẫn chạy thật.
- `journey-stats.mjs` tính occupancy bằng interval nửa mở Preview → PAID/failure, cắt đúng cửa sổ steady, giữ failure/deadline trong cohort và tách completion/s khỏi số phiên phát vào.
- JWT synthetic được ký ngay trước từng phiên mới, ngoài interval của phiên; mỗi token đủ cho deadline 180s. Không sửa validation production.
- Measurement barrier và baseline server counter được mở rộng cho Journey/Machine. Mốc ramp/steady/end/drain riêng; counter Java HTTP và webhook bao phủ toàn run, gồm ramp/settle/drain, không gán nhầm là counter chỉ riêng steady.
- Convergence dùng thời điểm observer thấy owner state như **cận trên**, không gọi đó là timestamp commit chính xác. Audit kiểm tra binding tiền, journal, bucket/counter tồn và voucher.
- PASS/FAIL/INVALID phân biệt kết quả backend với lỗi generator/fixture/observer; event-loop delay, think time dự kiến/thực và time series backlog được lưu. Backlog gate: mean tổng pending ở một phần ba cuối không vượt một phần ba đầu quá `max(10, 10% N)`; đây là ngưỡng vận hành cho bài đo này, raw samples vẫn cần được đọc khi kết quả sát biên.
- `journey-suite.mjs` quét, thu hẹp và xác nhận Journey/Machine riêng, có checkpoint/resume. Fixture chưa bắt đầu được thu hồi an toàn sau kiểm tra actor liên tục; không seed trong cửa sổ đo.
- `publish-journey.mjs` tính lại số liệu steady, kiểm tra accounting, nén samples, quét credential và lập manifest checksum.

Dùng `ccu=true` và runner Journey mới theo README; không lấy output cũ của `submit-steady-suite.mjs` làm chứng nhận Preview → PAID. Lượt smoke cold-start và warm-up được giữ riêng, không dùng làm capacity.

## 8. Bằng chứng và mẫu báo cáo

Lưu config/seed/hash/image/resource/topology, request/session raw không secret, timeline CCU, thời gian dự kiến/thực, breakdown stage, retry/first-attempt/eventual success, HTTP/gRPC/server/webhook counters, CPU/RAM/GC/thread/Reactor/Hikari/DB locks, Redis latency, Temporal/CDC/Kafka lag, generator/host stats, provider counters và audit theo user/order/payment.

| Run | Profile | N mục tiêu | CCU mean / coverage | Phiên / PAID / timeout | Completion/s steady | Preview p95/p99 | Ready p95/p99 | Capture→PAID p95/p99 | Machine p95/p99 | HTTP lỗi / server 5xx | Backlog đầu/cuối | Drain | Audit | Verdict |
|---|---|---:|---|---|---:|---|---|---|---|---|---|---|---|---|
| Chưa chạy | Journey | — | — | — | — | — | — | — | — | — | — | — | — | — |

Kết luận theo mẫu: “Trên cấu hình X, workload Journey Y, đã xác nhận N CCU trong ba lượt 30 phút; coverage Z, throughput T, latency/error như bảng; mức H không đạt do B. Khoảng giới hạn quan sát là [N,H). N_zero=…; N_SLO=…. Đây là capacity của envelope đã đo.” Nếu chưa đủ xác nhận thì chỉ ghi candidate, không ghi maximum đã chứng nhận.
