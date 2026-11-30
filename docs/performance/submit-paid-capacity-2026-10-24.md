# Capacity Submit → client-visible PAID — 24–25/10/2026

**Mức cao nhất đã xác nhận không ghi nhận lỗi theo gate của bài đo: 15 phiên đồng thời Submit → client thấy PAID**, trên resource envelope bên dưới sau warm-up. Ba lượt duy trì 120s hoàn tất **1.051/1.051 phiên**; ba đối chứng burst cuối hoàn tất thêm **45/45 phiên**, tất cả qua gate request/server/webhook/audit.

Đây là ngưỡng quan sát của cấu hình và workload đã đo, không phải trần lý thuyết của kiến trúc hoặc capacity production. Implementation hiện tại **chưa triển khai Purchase Core**.

## Phạm vi và cách tính lỗi

User yêu cầu tìm mức concurrent user cao nhất không xảy ra lỗi, tính từ Submit đến khi đơn đã thanh toán. Bài này khác [baseline Preview → PAID](checkout-payment-baseline-2026-10-24.md).

- Chuẩn bị login, giỏ, địa chỉ và Preview hợp lệ ngoài cửa sổ đo; setup request/error được lưu riêng. Không đưa user chưa Submit vào CCU.
- Một phiên bắt đầu ngay trước POST Submit, kết thúc khi client đọc được Order `payment_status=PAID`. PAYMENT_READY, provider succeeded hoặc HTTP 202 chưa kết thúc phiên.
- Không thêm thời gian review/nhập thẻ. Provider simulator tạo/confirm/retrieve ở 100/200/50ms; không gọi Stripe thật. Poll Order 2–3s có jitter thuộc thời gian user chờ kết quả.
- Mỗi lần thay slot dùng một user/cart/quote mới. Một phiên có deadline 180s; timeout không bị bỏ khỏi mẫu số.
- Gate strict yêu cầu mọi phiên PAID, **0 HTTP >=400, 0 network failure, 0 response không đọc được**, kể cả retry sau đó thành công. HTTP 202 pending là protocol bình thường.
- Thêm 0 delta HTTP 5xx ở sáu Java service, 0 provider webhook failure trong run, và audit tiền/tồn/voucher không thấy sai lệch hoặc nghĩa vụ chưa giải quyết. Đây không phải tracing đầy đủ mọi lỗi nội bộ/gRPC.
- Burst phải đạt peak thực đúng N và p99 start lateness ≤100ms. Tải duy trì phải giữ đủ N ít nhất 95% cửa sổ đo, generator event-loop p99 ≤100ms, không hết fixture pool.

Zero observed errors trên một bài hữu hạn không phải bảo đảm không có lỗi trong mọi lần chạy hoặc production. Kết quả phải đọc cùng workload, warm-state và resource envelope.

Gate ở bài này là zero observed errors và deadline phiên 180s. Không tự suy ra rằng một mức qua gate này cũng qua toàn bộ SLO latency đề xuất trong workload 10k; latency phải được đọc riêng cùng tỷ lệ thành công.

## Cấu hình đo

Stack `checkout-payment-bench` có database, network, volumes và cổng riêng. Cùng Docker Desktop 16 vCPU, khoảng 15,97GB RAM với stack observability đang chạy. Đi qua Gateway/auth thật, không tắt limiter. Linux generator dùng trực tiếp Docker network, một source IP. Không có TLS/mesh/HA production trong envelope này.

| Thành phần | Resource limit |
|---|---|
| Checkout | 1 CPU, 768MiB, Java heap 384MiB |
| Order / Inventory | Mỗi service 2 CPU, 768MiB, heap 384MiB |
| Product / Promotion / Payment | Mỗi service 1 CPU, 768MiB, heap 384MiB |
| Temporal | 1 CPU, 768MiB |
| PostgreSQL | 3 CPU, 2GiB |
| Kafka / Connect | 2 CPU/1GiB và 1 CPU/1GiB |
| Redis / Checkout Redis | Mỗi instance 1 CPU, 512MiB, AOF |
| Gateway / gateway-auth | Mỗi service 1 CPU; RAM 1GiB / 512MiB |
| Linux generator | 2 CPU, 3GiB |

Các service đều một replica. User/cart synthetic, đủ hàng và voucher budget; 80% đơn có SKU nóng, 50% user có voucher, giỏ phân bố 60% một dòng/30% ba dòng/10% tám dòng. Profile này kiểm tra tranh chấp và happy-path capacity; không chứng nhận các nhánh thiếu hàng, 3DS hoặc provider tail latency.

Image IDs, JAR/source/harness hashes được lưu theo từng run. Source manifest 769 file không đổi so với build đã đo; manifest bao phủ sáu Java src/main + POM và ba Go internal, không phải toàn bộ repository. Go image IDs bổ sung provenance của binary.

## Submit đồng loạt

Sau warm-up, quét cohort rồi thu hẹp quanh bậc đầu gặp lỗi. Mỗi candidate được thử lại ba lượt; một lượt thành công đơn lẻ không đủ để chọn ngưỡng.

| Nhóm / mức tải | Client PAID | Lỗi quan sát | Kết luận |
|---|---:|---|---|
| A: 5 người sau startup | 5/5 | 1 HTTP 503 và 1 HTTP 404 recovery | Không đạt strict; môi trường còn ảnh hưởng startup |
| A: 4 người, ba lượt | 12/12 | Không có request error | Điểm đo ban đầu, chưa dùng làm trần warm-state |
| B: 10 người | 10/10 | Không có request/Java HTTP 5xx/webhook error | Đạt một lượt |
| B: 15 người | 15/15 | Lượt đầu không lỗi; lượt lặp có 503 | Không ổn định ở 15 |
| B: 16 / 17 / 20 người | Đều PAID sau recovery | Có 503 | Không đạt strict |
| C: 12 người, ba lượt | 36/36 | Hai lượt đầu không lỗi; lượt 3 có 1 HTTP 503 + 1 HTTP 404 recovery | Không đạt ba lần liên tiếp |
| **C: 11 người, ba lượt** | **33/33** | **0 request error, 0 Java HTTP 5xx, 0 webhook failure, audit pass** | **Qua ba lượt nhóm C; xem đối chứng cuối 15 người sau extended warm-up** |

Ba lượt 11 người có p99 Submit → PAID lần lượt **5,649s / 4,674s / 5,076s**; peak thực 11, p99 phát trễ 12–18ms. Mức 13 và 15 ở nhóm C có lỗi; mọi đơn cuối cùng PAID không khiến các lỗi này biến mất.

Sau khi chạy liên tục và xác nhận sustained, đối chứng cuối ở 15 người đạt **15/15 ở cả ba lượt**, không có request/Java HTTP 5xx/webhook error và audit đều pass. p99 Submit → PAID là **5,609s / 6,243s / 5,343s**, peak thực 15, p99 phát trễ 24–32ms. Warm-state và lượng dữ liệu được chuẩn bị khác giai đoạn C; giữ nguyên các kết quả trước đó, không coi 11 là một trần bất biến cho mọi trạng thái.

Giữa B và C, host/runtime bị gián đoạn; khi tiếp tục, container benchmark đều stopped/exit 255. Giữ nguyên các lượt đã có summary hoàn chỉnh. B confirm-15-r1 đã hoàn tất phần đo và có 503 trước gián đoạn, nên vẫn là lượt fail strict; audit lấy sau resume chỉ kiểm chứng trạng thái tài chính cuối, không chứng minh drain đúng thời hạn. C khởi động lại, warm-up 60 đơn rồi đo lại vùng ngưỡng.

## Tải duy trì

Closed loop giữ N phiên từ Submit tới PAID. Khi một phiên thấy PAID, slot bắt đầu Submit cho user mới đã có quote; không đợi xử lý fulfillment. Concurrency dùng interval `[Submit, PAID)` để không đếm chồng giả tại mốc thay phiên.

Screen ngắn 30s để tìm vùng gãy; candidate cuối phải qua ba lượt 120s. Fail-fast ngừng phát phiên mới sau lỗi đầu tiên nhưng vẫn chờ phiên đã bắt đầu và đối soát. Fail-fast sớm là bằng chứng fail, không phải một run đã giữ tải đủ duration.

| Mức tải duy trì | Cửa sổ | Kết quả |
|---|---|---|
| 11 | Screen 30s | 99/99 PAID, 0 request/Java HTTP 5xx/webhook error |
| 16 | Screen 30s | 114/114 PAID, không ghi nhận lỗi theo gate |
| 19 | Screen 30s | 122/122 PAID, không ghi nhận lỗi theo gate |
| 20 | Screen 30s + drain | 62/62 PAID, client không nhận HTTP lỗi nhưng Order có **12 HTTP 503** nội bộ; fail gate |
| 22 | Fail-fast | 22/22 PAID sau recovery, 10 HTTP 5xx; fail gate |
| 19 | Xác nhận dài | Một HTTP 503 trong lượt đầu, dừng phát tải; fail gate |
| 18 | Xác nhận dài | Hai lượt 120s đầu 344/344 và 430/430 PAID không lỗi; lượt 3 gặp 503, fail gate ba lần liên tiếp |

Mức 17 qua lượt 120s đầu nhưng fail lượt hai (một request 503, chín Java HTTP 5xx); mức 16 fail lượt dài đầu (một request 503). Vì vậy tiếp tục xuống 15 và xác nhận:

| Lượt tại 15 CCU | Phiên Submit / PAID cuối | Mean CCU trong cửa sổ | Thời gian giữ đủ 15 | p95 Submit → PAID | p99 Submit → PAID | Request / Java 5xx / webhook error |
|---|---:|---:|---:|---:|---:|---|
| r1, 120s | 295/295 | 14,998 | 99,967% | 10,766s | 12,570s | 0 / 0 / 0 |
| r2, 120s | 392/392 | 14,998 | 99,975% | 6,797s | 8,705s | 0 / 0 / 0 |
| r3, 120s | 364/364 | 14,995 | 99,938% | 9,393s | 13,065s | 0 / 0 / 0 |

Tổng 1.051 phiên đều PAID và đối soát pass, không có obligation chưa giải quyết trong audit. Generator event-loop p99 27,5–31,7ms, không hết pool. Số completion ngay trong cửa sổ 120s lần lượt là 280/377/349, tương ứng **2,33 / 3,14 / 2,91 completion/s**; số phiên còn lại kết thúc trong drain. Không lấy tổng phiên đã Submit chia 120 để che phần drain.

Preparation của tải duy trì dùng hàng trăm quote và hệ thống chạy liên tục, nên warm-state khác cohort nhỏ ở nhóm C. Không lấy một screen 30s thay cho xác nhận dài, hoặc suy rằng cùng CCU luôn có cùng throughput với mọi arrival/cart/provider profile.

### So với SLO latency khởi điểm

Ở ba lượt 15 CCU, p95 Submit → PAYMENT_READY là 7,645s / 4,126s / 5,762s. Hai lượt vượt ngưỡng p95 5s đề xuất trước đó; p95 tổng thời gian máy ở r1 cũng vượt 10s. **15 là mức xác nhận theo tiêu chí zero-error của yêu cầu hiện tại, chưa phải mức được chứng nhận đạt toàn bộ SLO 10k.** Bài này chưa tìm riêng maximum CCU đạt đồng thời mọi SLO đó.

## Triệu chứng lỗi đã xác định

Lỗi client thường là `503 CHECKOUT_UNAVAILABLE`, đôi khi kéo theo `404 SUBMISSION_NOT_FOUND` trong recovery. Checkout log ghi `Redis failed; Checkout cannot work without its workflow state` / `detached submission work failed`, với `java.util.concurrent.TimeoutException`.

Checkout đặt `redis-timeout=200ms`; submit owner timeout là 30s. Một số lượt lỗi có Ready latency khoảng 31–33s, phù hợp với việc recovery phải đợi owner timeout. Đây là suy luận từ config/timeline; chưa phải phân rã hoàn chỉnh từng đoạn chờ.

Thông báo Redis timeout **không tự chứng minh Redis server bão hòa**. Deadline phía ứng dụng có thể bị ảnh hưởng bởi scheduling/Reactor/JVM, CPU quota, network và thời gian command. Không quy mọi lỗi cho Inventory hoặc số lượng microservice từ bài đo này. Chưa đổi timeout/bulkhead/resource để làm số đo đẹp hơn.

Ở screen 20, counter tăng tại `Order POST /internal/v1/checkout-order-submissions` (503). Checkout recovery giữ được kết quả client cuối cùng, nên chỉ nhìn success rate hoặc lỗi phía client sẽ bỏ sót hiện tượng này.

Sampling ở các lượt 15 cho thấy Temporal chạm quota 1 CPU; Hikari pending của Order có lúc lên 4. Checkout Redis có một sample CPU cao nhưng không bão hòa đồng nhất với các lượt fail. Đây là áp lực tài nguyên/orchestration/DB cần phân rã thêm, không đủ để chỉ định một bottleneck duy nhất hoặc kết luận thay kiến trúc sẽ tự đạt 10k.

## Evidence và khả năng lặp lại

Repo lưu [tổng hợp kết quả](submit-paid-capacity-evidence-2026-10-24/submit-capacity-summary.json). Bộ evidence local đầy đủ chứa session/request/setup samples nén gzip, thời gian đo, counter before/after, resource/image provenance, chẩn đoán đã lọc, reconciliation và checksum. Không xuất private key, JWT, checkout token hoặc client secret.

[Harness và lệnh chạy lại](../../loadtest/checkout-bench/README.md). Có test riêng cho strict error gate, concurrency không đếm chồng lúc replacement và delta server error. Các test của harness không thay cho benchmark hoặc integration tests của production.

18 test harness pass. Toàn bộ 46 run đã hoàn tất (gồm warm-up, screen, lượt fail, confirmation và burst control) có 3.175 user Submit khác nhau, đều PAID cuối cùng sau các recovery cần thiết và audit không thấy sai invariant/unresolved work. Không diễn giải con số này thành 46 run không lỗi: các 503 vẫn nằm trong raw samples và quyết định loại mức tải. Source 769 file và sáu JAR được kiểm lại không thay đổi trong quá trình đo.

Chưa chứng nhận capacity production, mức CCU với thời gian nhập thẻ thật, hoặc zero-error vô hạn. Giá trị cần báo là mức cao nhất **đã quan sát không có lỗi trên các cửa sổ/cấu hình đã nêu**, tách burst và sustained.
