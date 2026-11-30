# E2E luồng 10 — Thanh toán Stripe và deadline (14/10/2026)

> **Cập nhật cuối sau sửa P2:** F10-01–06 và F10-07 ownership Boot/JPA phát hiện khi retest đã sửa/deploy. 59 frontend regression + 4 reproduction + 72 unit/106 integration backend đạt; Object State runtime COMPLETED/drift 0. Checklist hiện **4 Đạt, 1 Đạt sau sửa, 8 Đạt một phần, 0 Có lỗi**; case lịch sử/Balance settlement gate và nhánh chưa chạy giữ rõ trong [báo cáo sửa P2](./e2e-payment-p2-fix-report-2026-10-14.md). Các kết quả bên dưới là lịch sử các lượt trước.

> **Lịch sử lượt sửa P1:** F10-01/F10-05 và F10-02 đã sửa; 40 regression đạt, khi đó F10-03/F10-04 vẫn fail và checklist 4 Đạt/6 một phần/3 lỗi. Chi tiết ở [báo cáo sửa hai P1](./e2e-payment-fix-report-2026-10-14.md). Lượt P2 ở trên thay thế trạng thái hiện tại này; evidence lỗi ban đầu tiếp tục được giữ.

Phạm vi: PAY01–PAY13 trong [checklist](./e2e-test-checklist.md), retest PAY02–PAY04 trước đây đạt một phần. Thực hiện khoảng **16:25–17:00, giờ Việt Nam (UTC+07)** trên frontend production local `http://localhost:3000` → Gateway `:8088` → backend/Temporal/Kafka/Inventory/Promotion thật, **Stripe Sandbox (`livemode=false`)**. Buyer `qa-cart-20261013@technova.test`, Admin `admin@technova.test`. Thao tác payment/3DS/validation/retry hai tab qua browser pane; race, mất response và webhook replay có harness API bổ sung. Không sửa source nghiệp vụ, SQL nghiệp vụ, deadline hay guard production.

**Kết quả theo ID: 4 Đạt, 5 Đạt một phần, 4 Có lỗi. Phát hiện 6 lỗi: 2 P1 và 4 P2.** Ba lỗi UI tái hiện trên browser thật, hai lỗi phục hồi được tái hiện ở component mock, một lỗi đối soát tái hiện ở backend thật. Không phát hiện capture kép, đơn bị sống lại sau cancellation hoặc thất thoát tồn trong các ca đã chạy. Các nhánh chưa được chứng nhận được ghi riêng; đây **không phải chứng nhận toàn bộ 13 ID đã pass trọn vẹn**.

Bằng chứng: [runtime.jsonl](./e2e-payment-evidence-2026-10-14/runtime.jsonl) (UTC, response che secret, provider ID, operation ID, request/trace ID và SQL chỉ đọc); ảnh và [test tái hiện](./e2e-payment-evidence-2026-10-14/payment-recovery.test.tsx) trong [thư mục evidence](./e2e-payment-evidence-2026-10-14/). Mỗi label trong bảng dưới có thể tìm trực tiếp trong JSONL. Dữ liệu địa chỉ/điện thoại đều là fixture QA.

## Kết quả từng scenario

| ID | Kết quả | Thực hiện và bằng chứng | Nhánh chưa chứng nhận / lưu ý |
|---|---|---|---|
| PAY01 | **Đạt** | Form Stripe thật: 770039 (3DS), 770040 (thẻ success sau decline), 770046 (success trên attempt 3). 690.000 VND; 770047 có voucher: 665.000 VND. `provider-audit` xác nhận tiền/currency/order/attempt đúng, đúng một PI succeeded mỗi đơn paid; Order PROCESSING/PAID, Inventory COMMITTED. Thẻ được nhập trong iframe Stripe; source gọi SDK `confirmPayment`, API application checkout/retry không có trường PAN/CVC. | Không thu network HAR đầy đủ; không đưa PAN/CVC hoặc client_secret vào evidence. Kết luận “không có PAN/CVC trong application payload” có đối chiếu mã và boundary iframe, không phải một packet capture độc lập. |
| PAY02 | **Đạt một phần — đã retest** | 770039: 3DS **Fail → thử lại → Cancel → thử lại → Complete** cùng attempt 1; hai lần thất bại giữ PENDING, sau Complete PROCESSING/PAID. Redirect chính xác `/orders/770039/payment/complete?attempt=1`; reload vẫn success theo Order. [Ảnh success](./e2e-payment-evidence-2026-10-14/PAY02-3ds-success.png), labels `threeDS-*`. | Đã thử Back/Forward, nhưng browser pane không cho bằng chứng ổn định rằng history đã đổi đúng như Chrome/Edge độc lập: khi challenge mở, Back vẫn giữ challenge; một lần snapshot reload tạm hiện login rồi tự phục hồi. Không tính thao tác này là pass nhánh Back hoặc expired-auth. |
| PAY03 | **Đạt — retest hoàn tất nhánh thiếu** | 770040: `pm_card_chargeDeclined` → `generic_decline`, Payment PENDING/decline_count=1, Order PENDING. Đổi sang thẻ success bằng UI, **double click** confirm → cùng PI `pi_3UQOSr2LFmlGZ81f1Od5t8k3`, cùng attempt 1 SUCCESS, một capture 690.000 VND, kho COMMITTED. [Ảnh](./e2e-payment-evidence-2026-10-14/PAY03-same-attempt-success.png), `decline-*`. | Không tự tạo attempt mới sau generic decline. |
| PAY04 | **Đạt — retest ngưỡng và terminal decline** | 770041: generic decline lần 1–5 giữ PENDING với count tương ứng; **lần 6 → provider canceled / Payment FAILED**, Order `can_retry_payment=true`. Retry tạo attempt 2, giữ amount 690.000, deadline `16:43:34.747890` và kho RESERVED/revision 1. `lost_card` kết thúc attempt 2; retry UI tạo attempt 3. 770046: hai `lost_card`, lần sau phục hồi bằng attempt 3 thành công trên UI. `threshold-decline-state-2..6`, `retrySuccess-*`. | Phần đối soát sau các FAILED attempt có F10-06; UI expiry mới có F10-02. Hai phát hiện được theo dõi ở PAY12/PAY10, không bỏ qua trong kết luận tổng thể. |
| PAY05 | **Đạt một phần** | 770041: 3 POST cùng key → **cùng operation** `01a139c0-f269-761b-b897-e63df962ad38`, chỉ attempt 2. Hai tab thật cùng hiển thị “Thanh toán lại”: double click tab A + click tab B; A nhận một attempt 3, B báo “Một thao tác… đang được xử lý”, không có attempt kép. 770046: harness **hủy đọc response body sau request được nhận**, replay cùng key `b3561c84-4d10-4183-b5f2-cc144800ec4d` → cùng operation `01a139cd-d825-7ea0-a03f-81f1bcdd1e26`, attempt 3 duy nhất, sau đó UI thanh toán thành công. | Mất response đã chạy với client HTTP thật, **chưa fault response của browser UI** để chứng nhận UI giữ nguyên key khi unknown/poll timeout. Không coi API recovery là pass toàn bộ nhánh frontend. |
| PAY06 | **Đạt một phần** | 770042: tạm pause **Payment outbox connector** để trì hoãn fact tới Order; Stripe succeeded, Payment SUCCESS, Order vẫn PENDING. Mở callback có `redirect_status=succeeded`: UI “Đang xác nhận”, không báo paid; reload vẫn pending. Resume connector → polling tự chuyển “Thanh toán thành công”. [Pending](./e2e-payment-evidence-2026-10-14/PAY06-callback-pending.png), [phục hồi](./e2e-payment-evidence-2026-10-14/PAY06-recovered-paid.png). | Delay ở CDC Payment→Order, **không phải HTTP webhook Stripe bị delay**. Chưa chạy browser offline/reconnect hoặc đóng tab ngay sau browser confirm. |
| PAY07 | **Có lỗi (UI), backend deadline đạt** | 770038 không thanh toán: deadline thật **16:40:04.696826**, Order CANCELLED/PAYMENT_TIMEOUT lúc **16:40:05.609110**, attempt CANCELED, PI canceled/amount_received=0, kho RELEASED/RESERVATION_EXPIRED. Retry với token tươi → `409 PAYMENT_RETRY_NOT_ELIGIBLE`; không có attempt mới. 770041 cũng CANCELLED sau deadline cũ dù attempt 4 vừa tạo khi Payment hồi phục. | F10-01: tab payment đã mở trước deadline vẫn confirm được trên UI. F10-03: callback của Order CANCELLED/PENDING vẫn pending vô hạn. |
| PAY08 | **Đạt một phần** | 770044 Buyer cancel + Stripe confirm chạy đồng thời: cancel `202`, capture succeeded, cuối PROCESSING/PAID/COMMITTED; operation cancel REJECTED “Payment was captured before cancellation”. 770048 chạy cùng race với Admin, cùng kết quả. 770049 cancel thắng: operation SUCCEEDED, PI canceled, confirm sau đó bị Stripe từ chối `payment_intent_unexpected_state`, tiền nhận 0, kho RELEASED/BUYER_CANCELLED. `race-*`, `raceAdmin-*`, `cancelFirst-*`. | Race đồng thời chuẩn bị qua API, UI public đọc kết quả. Chưa ép **capture đúng lúc timer deadline**, chưa đua trên đơn có voucher. Hai race capture thắng mở case `CAPTURE_AFTER_CANCEL` theo thiết kế Payment; không xếp việc mở case này là lỗi. |
| PAY09 | **Đạt một phần** | 770041: tạo retry **16:43:25.292786** (còn khoảng 9,46 giây); Payment paused từ 16:43:25.275, resume 16:43:40.648 (sau deadline). Operation `01a139cb-936e-77d0-8ff3-f99de87211c7` cuối **REJECTED/PAYMENT_RETRY_NOT_ELIGIBLE**. Attempt 4 được tạo sau resume rồi CANCELED; Order CANCELLED lúc 16:43:41.849498, kho RELEASED, GET attempt sau cleanup không trả credential. | Đây là Payment dependency bị chậm thật, chưa throttle riêng HTTP Stripe create/cancel. Chưa chứng nhận provider **unknown cancel kéo dài đến manual review**. F10-02: UI đang dùng expiry session mới thay deadline Order. |
| PAY10 | **Có lỗi** | GET/link attempt 1 FAILED của 770041 sau attempt 2 đã active → UI không render form, dẫn về Order. GET attempt sau CANCELED/SUCCESS không trả usable credential; reload tab hết hạn chặn form. Route success/retry quan sát được chỉ có order/attempt, không có secret. | F10-01: form cũ giữ credential/confirm sau expiry. F10-02: thời gian “Có hiệu lực đến” vượt deadline Order. Không có browser network/log/localStorage export để chứng nhận toàn bộ nơi có thể ghi secret. |
| PAY11 | **Đạt** | **Inventory lỗi thật:** pause Inventory → capture 770043, Order PAID/POST_CAPTURE_REPAIR, reservation RESERVED/revision 1, không release/refund; resume → PROCESSING/COMMITTED. **Promotion lỗi thật:** 770047 dùng wallet voucher 10, subtotal 690.000, discount 25.000, final 665.000; pause Promotion trước capture → PAID/POST_CAPTURE_REPAIR; resume → PROCESSING, wallet `10\|USED\|770047\|25000`, Inventory COMMITTED. UI vẫn xác nhận đã thanh toán khi capture đã được chứng minh. [Inventory](./e2e-payment-evidence-2026-10-14/PAY11-paid-forward-repair.png), [Promotion](./e2e-payment-evidence-2026-10-14/PAY11-promotion-paid.png). | Không có compensation/refund được tạo cho hai order này. Không thay operation/intent/Order trong repair. |
| PAY12 | **Có lỗi (đối soát); các nhánh đã chạy không double effect** | 770039: lấy event thật từ Stripe API rồi harness ký lại và gửi **2 bản success + 2 bản mỗi failure cũ** (6 replay, thứ tự success trước failure), tất cả ingress `200`, trạng thái/paid timestamp không đổi. 770045: payment method test tạo dispute thật → Stripe event `evt_1UQOeQ2LFmlGZ81fGHrEsimI`; forward qua harness → dispute `DSP_01M4WWFB19ZPTCABA8A7MABFY4/OPEN`, case DISPUTE_OPENED; Order vẫn PROCESSING/PAID, Inventory COMMITTED, không refund/release. | F10-06: normal FAILED/provider canceled bị mở drift case. Failure replay ở đây có cùng event ID đã xử lý nên còn đi qua dedup; **chưa chứng nhận first-delivery out-of-order** hoặc success fact mâu thuẫn sau terminal cancellation. Dispute đi qua harness ký lại event thật, không chứng nhận listener tự forward mọi loại dispute. |
| PAY13 | **Có lỗi** | Browser Payment Element 770040: thiếu cả ba trường; số thẻ sai checksum; năm hết hạn ở quá khứ; CVC thiếu đều có lỗi Stripe đúng trường, không confirm/capture. Sau sửa dữ liệu vẫn trả được tiền trên cùng attempt. [Validation](./e2e-payment-evidence-2026-10-14/PAY13-validation.txt). | F10-04/F10-05 tái hiện bằng component mock: Stripe null không có recovery; `api_connection_error` không đọc Order trước mở retry. Chưa chặn CDN Stripe hoặc cắt transport thật trong browser. Không có COD trong form. |

## Lỗi chi tiết

### F10-01 — P1: form đang mở không thu hồi quyền confirm sau deadline/cancellation

- **Tái hiện thật:** mở `/orders/770038/payment` trước 16:40; giữ tab đến sau 16:40:05 khi backend đã CANCELLED và attempt CANCELED; nút “Thanh toán an toàn” **vẫn enabled**, iframe vẫn tồn tại. Nhập thẻ Sandbox hợp lệ và bấm: request confirm vẫn được gửi; UI chỉ báo “Stripe chưa thể xác nhận thanh toán. Hãy kiểm tra thông tin và thử lại.” rồi mở nút lại.
- **Mong đợi:** khóa/hủy form khi expiry/deadline đạt, đọc state tươi trước confirm; sau non-usable/terminal đưa về Order và giải thích đơn đã hết hạn. Không tiếp tục sử dụng secret cũ.
- **Thực tế/ảnh hưởng:** người mua được mời thanh toán một đơn đã hủy; thông báo thúc đẩy thử lại vô ích. Stripe đã canceled PI nên **không có tiền bị trừ trong ca này**.
- **Bằng chứng:** [stale tab](./e2e-payment-evidence-2026-10-14/PAY10-stale-page-after-deadline.png), `deadline-detail`, `deadline-attempt`, `provider-audit`; component test “does not offer confirm with expired credentials” thất bại.
- **Điểm mã:** `frontend/src/components/orders/payment-content.tsx:36` chỉ gate theo status/secret, không kiểm `expires_at`, deadline và active attempt; `frontend/src/hooks/use-orders.ts:88` query attempt không poll; `payment-content.tsx:107` submit không refetch Order/attempt trước confirm. Đề xuất timer + invalidation/poll theo trạng thái, gate thời gian và pre-confirm read; đọc phục hồi khi nhận lỗi intent terminal.

### F10-02 — P2: thời gian hiệu lực trên UI tạo cảm giác retry gia hạn deadline

- **Tái hiện thật:** 770041 có deadline khóa **16:43:34.747890**. Attempt 2 tạo lúc 16:31:49 hiển thị expiry **16:46:19.148786**. Attempt 3 tạo lúc 16:40:05 hiển thị **16:54:34.866898**. [Ảnh](./e2e-payment-evidence-2026-10-14/PAY05-new-attempt-deadline.png).
- **Mong đợi:** người mua thấy hạn thanh toán Order bất biến; giới hạn sử dụng trên UI không muộn hơn deadline Order, dù session provider có TTL riêng.
- **Thực tế/ảnh hưởng:** người mua được báo còn khoảng 14 phút cho một đơn thực ra chỉ còn hơn 3 phút. **Backend không gia hạn Order** và timer vẫn hủy đúng deadline cũ; đây là sai thông tin/gate frontend, không kết luận Payment provider TTL riêng là sai contract.
- **Điểm mã:** `payment-content.tsx:92` hiển thị nguyên `attempt.expires_at`; `PaymentClientDataReader.java:45` relay client expiry từ Payment. Đề xuất hiển thị/gate bằng min(deadline Order, client expiry) và phân biệt thời hạn session trong internal contract nếu cần.

### F10-03 — P2: callback của đơn terminal vẫn “Đang xác nhận” và poll mãi

- **Tái hiện thật:** mở `/orders/770038/payment/complete?attempt=1&redirect_status=succeeded` sau đơn CANCELLED; reload hoặc “Kiểm tra lại” vẫn hiện “Stripe đã nhận yêu cầu… đang chờ… webhook”. Backend đã có proof PI canceled, stock released.
- **Mong đợi:** terminal CANCELLED/EXPIRED phải hiển thị đơn đã hủy/hết hạn, dừng payment polling, dẫn về chi tiết đơn. REFUNDED và trạng thái financial terminal khác cũng cần cách hiển thị riêng.
- **Thực tế/ảnh hưởng:** Buyer không biết đơn đã đóng, bị giữ ở màn chờ không thể hoàn tất. Ca không thực hiện thanh toán cũng bị nói rằng Stripe đã nhận yêu cầu.
- **Bằng chứng:** [callback canceled](./e2e-payment-evidence-2026-10-14/PAY07-cancelled-callback-pending.png); component CANCELLED callback thất bại; GET `deadline-detail` giữ `order_status=CANCELLED/payment_status=PENDING` (PaymentStatus master PENDING được giữ theo thiết kế, UI phải xét OrderStatus).
- **Điểm mã:** `payment-complete-content.tsx:23–24` chỉ xét PAID/FAILED; `use-orders.ts:61–62` poll khi `payment_status=PENDING` mà không loại terminal Order. Đề xuất view-model xét cả order/payment, chỉ poll trạng thái đang hội tụ.

### F10-04 — P2: Stripe không sẵn sàng không có đường phục hồi

- **Tái hiện ở component, không phải CDN fault thật:** mock `useStripe()` trả null, render `PaymentContent` với credential hiện hành. Nút bị disabled, **không có thông báo lỗi/tải Stripe hoặc “Thử lại”**. Test recovery thất bại vì không tìm thấy hướng dẫn phục hồi.
- **Mong đợi:** loading có giới hạn; khi SDK load fail/null/reject, hiển thị lỗi rõ và thao tác thử tải lại hoặc về đơn. Không để form im lặng disabled vô hạn.
- **Điểm mã:** `payment-content.tsx:53` gọi `loadStripe` và `:141` chỉ disable khi không có Stripe/elements. Cần xử lý reject/null và timeout SDK có thông báo. Chưa xác định thời gian cụ thể của một lần CDN outage thật.

### F10-05 — P1: confirm transport error mở retry mà chưa đọc lại nguồn xác nhận

- **Tái hiện ở component:** mock `elements.submit` thành công; `stripe.confirmPayment` trả `{error:{type:'api_connection_error'}}`, mô tả mất transport sau khi gửi. UI hiện “Stripe chưa thể xác nhận… thử lại”, set `submitting=false`, nút enabled; spy `Order.refetch` **0 lần**.
- **Mong đợi:** kết quả này chưa rõ Stripe đã nhận/capture hay chưa. Đọc Order/attempt và đưa vào “đang kiểm tra/chưa rõ” trước cho confirm tiếp; không thông báo thất bại chắc chắn hoặc khuyến khích lệnh mới.
- **Ảnh hưởng:** UX/phục hồi vi phạm nguyên tắc unknown. **Test này không chứng minh charge kép**, vì Stripe vẫn bảo vệ cùng intent. Không có network outage thật được đưa vào browser trong lượt này.
- **Điểm mã:** `payment-content.tsx:127–130` áp một nhánh cho mọi lỗi, không phân biệt validation/card decline với transport uncertainty. Đề xuất nhánh phục hồi riêng cho `api_connection_error`/`api_error`, đọc Order, giữ trạng thái kiểm tra và bổ sung catch/finally cho SDK promise reject.

### F10-06 — P2: runtime Payment mở reconciliation drift cho terminal decline hợp lệ

- **Tái hiện backend thật:** 770041 attempt 1 (decline count 6), attempt 2 và 3 (`lost_card`) đều FAILED sau proof Stripe canceled. Kho/Order vẫn đúng. Đến lượt đối soát **16:43:55–16:43:59**, cả ba bị mở case `RECONCILIATION_DRIFT/OPEN`, `requires_manual_review=true`, evidence chỉ có **`db_status=FAILED` / `provider_status=canceled`**, amount 690.000 và currency VND khớp.
- **Mong đợi:** [Payment ADR-014](../payment/decisions/ADR-014-decline-non-terminal-and-canceled-intent-before-non-capture-terminal.md) yêu cầu cancel PI trước khi chốt FAILED; đây là mapping terminal non-capture hợp lệ. Không mở drift chỉ vì hai nhãn trạng thái khác nhau ở boundary này.
- **Ảnh hưởng:** tạo ba alert/case Finance giả, tăng khối lượng xử lý thủ công; không có sai số tiền hoặc Order sống lại trong ca này.
- **Bằng chứng:** `review-cases-final`, `provider-audit`, `final-payments`; provider `amount_received=0` ở cả bốn attempt 770041. Lưu nguyên case để điều tra, không dùng SQL đóng case.
- **Giới hạn nguyên nhân:** source hiện tại `ReconciliationService.java:477–484` **đã có** `paymentMatches(FAILED, payment_intent.canceled)`. Container Payment đang chạy được tạo **11/10 lúc 09:59 giờ Việt Nam**, file source có LastWriteTime **11/10 12:30**. Điều này gợi ý runtime/source lệch, **chưa đối chiếu bytecode/hash build để khẳng định**. Cần kiểm tra build provenance và retest runtime; không tự sửa source vốn đã có guard hoặc deploy để che phát hiện.

## Các lỗi cũ / điểm quan sát khác

- Lúc chuẩn bị đơn voucher, options trả **503 VOUCHER_OPTIONS_UNAVAILABLE**, trace `49ae813b6f81e955fb1f1de46df225d5`; lượt sau 200 với cùng dữ liệu giỏ. Đây là dependency latency cùng nhóm **F09-02 còn mở**, không chứng minh đã sửa. Hai labels `payment-voucher-options` ghi cả lỗi và phục hồi.
- Race 770044/770048 mở `CAPTURE_AFTER_CANCEL` và dispute 770045 mở `DISPUTE_OPENED` đúng thiết kế review case; không nhầm với F10-06. Public Order vẫn paid, không tự refund/cancel/release.
- Address mã thô, badge “Chờ thanh toán” trên CANCELLED và line “Đang chuẩn bị” trên đơn đã hủy đã ghi ở báo cáo ORD/FUL; vẫn thấy trong lượt này, không đóng lỗi cũ.
- Token API QA hết hạn sau khoảng 15 phút gây 401; đăng nhập lại token tươi rồi retry deadline nhận đúng 409. Đây là chuẩn bị test/session lifecycle, không phải lỗi payment. Một lần Node Windows kết thúc sớm báo UV assertion sau ghi token; token đã ghi được và các API sau hoạt động. Lỗi harness/automation (iframe click fractional coordinates, WebMCP fill timeout, query sai tên cột) không được tính là lỗi ứng dụng; chuyển sang phím Space và sửa query/script.

## Dữ liệu cuối và hoàn tác môi trường

Tạo **12 Order thật bằng Checkout preview/submit**: 770038–770049; không seed Order hay phát event paid giả.

| Đơn | Mục đích | Trạng thái cuối |
|---|---|---|
| 770038 | Deadline không trả tiền / stale form / canceled callback | CANCELLED, Payment CANCELED, PI amount_received=0, kho RELEASED |
| 770039 | 3DS Fail/Cancel/Complete + replay | PROCESSING/PAID, attempt 1 SUCCESS, kho COMMITTED |
| 770040 | Generic decline → đổi thẻ; validation; double confirm | PROCESSING/PAID, cùng attempt 1 SUCCESS, kho COMMITTED |
| 770041 | Ngưỡng 6, hai tab retry, retry sát deadline | CANCELLED, 3 FAILED + attempt 4 CANCELED, kho RELEASED; 3 drift case mở cần điều tra F10-06 |
| 770042 | Fact Payment→Order chậm | PROCESSING/PAID, kho COMMITTED |
| 770043 | Inventory commit outage | PROCESSING/PAID, kho COMMITTED sau repair |
| 770044 | Buyer cancel/capture race | PROCESSING/PAID, kho COMMITTED; CAPTURE_AFTER_CANCEL case mở theo policy |
| 770045 | Dispute provider thật | PROCESSING/PAID, kho COMMITTED; dispute OPEN, DISPUTE_OPENED case mở |
| 770046 | Lost card → retry, discard response, UI trả tiền | PROCESSING/PAID, 2 FAILED + attempt 3 SUCCESS, kho COMMITTED |
| 770047 | Voucher 10 / Promotion confirm outage | PROCESSING/PAID 665.000 VND, kho COMMITTED; voucher USED/25.000 VND |
| 770048 | Admin cancel/capture race | PROCESSING/PAID, kho COMMITTED; CAPTURE_AFTER_CANCEL case mở theo policy |
| 770049 | Buyer cancellation thắng trước confirm | CANCELLED, Payment CANCELED, PI amount_received=0, kho RELEASED |

Provider audit: **17 PI của 12 Order, 9 paid Order, đúng 1 succeeded PI mỗi Order**; 3 canceled Order không nhận tiền. Order outbox có đúng một `order.paid` mỗi đơn paid; Promotion có một receipt CONFIRM/CONFIRMED/USED/25.000 cho 770047. Tổng amount_received của các Order thử = **6.185.000 VND Sandbox**, không phải chi tiêu thật. Không dispatch/refund các đơn paid này để giữ bằng chứng. Các review case/dispute QA được giữ; không tự ra quyết định Finance.

- Đã nhập **20 unit Camera Wi-Fi Luma Home** qua Admin `SUPPLIER_RECEIPT`, movement `01a139be-6f71-7bcb-b20a-9f8bfd78c34e`, receipt `PAY-QA-20261014`; đây là fixture stock local, giữ movement audit. Không âm thầm sửa stock bằng SQL hoặc đảo receipt đã cấp hàng cho reservation.
- Giỏ QA trước test có SKU `01a138bb-5070-7e82-99e0-8ffcfba71f23` quantity 1. Đã lưu snapshot và **khôi phục cùng SKU/quantity** sau test; Cart chỉ hỗ trợ thêm lại nên timestamps/giá lúc thêm mới không giữ nguyên. `restore-cart-item` chứng minh 201.
- Inventory, Promotion và Payment đã **unpause**, `running/Paused=false`; Payment outbox connector + task **RUNNING**. Không đổi offset, config, khóa Stripe hay thời hạn. Các thay đổi có sẵn trong workspace được giữ.
- Client secrets, signing keys, password và access token chỉ dùng trong tiến trình/temp riêng; report/JSONL che chúng. Không lưu PAN/CVC. Harness mới [payment-e2e-runtime.mjs](../../scripts/payment-e2e-runtime.mjs) dùng credential source được truyền bởi biến môi trường, không hard-code password.

## Kiểm tra bổ sung và giới hạn còn lại

**21 test có sẵn đạt**: payment appearance (1), use-command (6), operation polling (7), paid-order cart sync (7); [JSON kết quả](./e2e-payment-evidence-2026-10-14/existing-regressions.json). **4 reproduction test thất bại như kỳ vọng lỗi đang mở**, không được cộng thành pass; [JSON thất bại](./e2e-payment-evidence-2026-10-14/component-reproductions.json). Không sửa application code để các test này xanh.

Chạy lại reproduction từ `frontend`: `node node_modules/vitest/vitest.mjs run --config .qa/payment-vitest.config.mts`. File mock test ở `.qa` nằm ngoài test suite `src` thường dùng, bản sao có trong evidence. Muốn retest runtime cần Buyer QA và stack thật; script không tự coi mock là E2E.

Các gate còn mở: PAY02 history/auth trong browser context độc lập; PAY05 browser response loss/poll unknown; PAY06 offline/close tab/delay webhook HTTP thật; PAY08 timer-capture và voucher race; PAY09 riêng provider create/cancel latency và unknown→manual review; PAY12 first-delivery out-of-order và contradictory success sau terminal cancellation; PAY13 CDN/transport fault thật. Browser API hiện không cung cấp network routing/offline cho các ca này; không thay network fault bằng DOM giả rồi tính pass. Chưa chạy viewport/browser matrix hoặc network HAR/analytics/storage audit toàn diện.

Nguồn thẻ/method test và hành vi Sandbox được đối chiếu [Stripe testing](https://docs.stripe.com/testing) và [Stripe automated testing](https://docs.stripe.com/automated-testing). Nguồn expected nghiệp vụ chính vẫn là contract/workflow và ADR trong repository.
