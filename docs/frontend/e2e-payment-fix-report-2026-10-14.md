# Sửa hai lỗi P1 của luồng Stripe và deadline — 14/10/2026

> **Cập nhật tiếp theo:** F10-03/04/06 và F10-07 phát hiện trên runtime đã sửa trong [lượt P2](./e2e-payment-p2-fix-report-2026-10-14.md). Những mục “còn mở” và số liệu phía dưới phản ánh thời điểm kết thúc lượt P1, được giữ làm lịch sử.

**F10-01 và F10-05 đã được sửa ở frontend.** Backend trong các ca đã kiểm tra trả đúng trạng thái; lượt sửa này không thay đổi backend, deadline, SQL nghiệp vụ hoặc guard Stripe. F10-02 được sửa cùng phần giới hạn thời gian. Báo cáo ban đầu và evidence lỗi được giữ trong [báo cáo E2E](./e2e-payment-test-report-2026-10-14.md).

## Thay đổi và nguyên nhân

| Lỗi | Nguyên nhân | Bản sửa |
|---|---|---|
| F10-01 — P1 | Form giữ snapshot cũ, không theo dõi deadline/cancellation và không đọc lại trạng thái trước confirm. | Poll Order và attempt khi còn pending; timer bỏ form tại `min(payment_deadline_at, expires_at)`. Chỉ cho thanh toán khi Order PENDING_PAYMENT/PENDING, attempt PENDING còn active, transaction/order/amount/currency khớp và credential còn hiệu lực. Đọc lại cả Order và attempt trước mỗi confirm; lỗi đọc với dữ liệu cache vẫn chặn request. |
| F10-05 — P1 | Mọi lỗi Stripe đều mở nút thử lại, kể cả mất kết nối hoặc SDK promise reject với kết quả chưa rõ. | Khóa đồng bộ chống submit đôi; đặt marker trước khi gọi Stripe. `api_connection_error`, `api_error` và promise reject đọc lại Order/attempt; PENDING hoặc đọc lỗi vẫn giữ khóa và hiện “Kiểm tra kết quả thanh toán”. PAID đi tới trang hoàn tất; terminal đi về Order. |
| F10-02 — P2 | Hiển thị expiry của session dù muộn hơn deadline bất biến của Order. | Nhãn “Hạn thanh toán” hiển thị giới hạn sớm hơn trong hai thời điểm; dùng cùng giới hạn để gate form. |

Marker `payment-confirm-unknown:<order>:<attempt>` chỉ lưu giá trị `1` trong **sessionStorage**, không lưu thẻ, client secret hoặc publishable key. Nó giữ khóa qua reload trong cùng tab. Nếu storage bị chặn, guard trong bộ nhớ chỉ bảo vệ phiên trang hiện tại; đây không phải khóa xuyên thiết bị hoặc xuyên tab. Backend/Stripe vẫn chịu trách nhiệm idempotency và bảo vệ tiền cuối cùng.

Các lỗi thẻ/validation đã xác định thất bại vẫn được sửa dữ liệu và thử lại trên cùng intent. Khi retest thực tế, hủy 3DS trả `payment_intent_authentication_failure` với PI `requires_payment_method`; bản sửa cuối xử lý riêng mã này để không khóa người dùng vô hạn. Chỉ riêng mã xác thực đã biết được mở lại, không mở toàn bộ `invalid_request_error`. Stripe xác nhận mã này cho phép cung cấp phương thức mới cho cùng PaymentIntent ([error codes](https://docs.stripe.com/error-codes)).

Mã liên quan: [payment-content.tsx](../../frontend/src/components/orders/payment-content.tsx), [payment-confirmation.ts](../../frontend/src/lib/payment-confirmation.ts), [use-orders.ts](../../frontend/src/hooks/use-orders.ts), [payment-safety.test.tsx](../../frontend/src/components/orders/__tests__/payment-safety.test.tsx).

## Kiểm chứng sau sửa

Thực hiện trên frontend production local `localhost:3000`, Gateway `:8088`, backend thật và Stripe Sandbox; thời gian UTC+07. [Evidence](./e2e-payment-fix-evidence-2026-10-14/) tách khỏi lượt lỗi ban đầu.

| Kiểm tra | Kết quả và bằng chứng |
|---|---|
| F10-01 — tab đang mở, Buyer hủy đơn | **Đạt**. Order 770052: mở form trước cancellation; cancellation operation SUCCEEDED, Order CANCELLED/USER_CANCEL, attempt CANCELED. Form và nút confirm tự biến mất khi poll, không reload. [Trước hủy](./e2e-payment-fix-evidence-2026-10-14/F10-01-before-cancel.png), [sau hủy](./e2e-payment-fix-evidence-2026-10-14/F10-01-cancelled-without-reload.png). |
| F10-01 — deadline thật | **Đạt**. Giữ tab 770051 mở qua deadline **17:26:36.043947**; không chỉnh clock/deadline. Sau deadline không còn Payment Element/nút confirm. GET xác nhận Order CANCELLED/PAYMENT_TIMEOUT lúc 17:26:39, attempt CANCELED. [Trước deadline](./e2e-payment-fix-evidence-2026-10-14/F10-01-before-deadline.png), [sau deadline, không reload](./e2e-payment-fix-evidence-2026-10-14/F10-01-expired-without-reload.png). |
| Fresh preflight và credential gate | **Đạt ở component**: expired/missing expiry, inactive attempt, transaction/amount sai, canceled; cancellation thắng trong lúc form mở; read lỗi dù có cache. Không gọi confirm khi gate/preflight thất bại. |
| F10-05 — kết quả chưa rõ | **Đạt ở component**: API connection error, API error, SDK reject đều có preflight + recovery read; PENDING giữ khóa; remount/session marker giữ khóa; recovery lỗi giữ khóa, sau PAID phục hồi đúng; FAILED về Order. Không gọi confirm lần hai khi chưa rõ. **Chưa fault transport thật trên browser**. |
| Validation/decline/3DS cancellation | **Đạt**. Browser Order 770055: Cancel 3DS → thông báo xác thực chưa hoàn tất/nút enabled → thử lại → Complete → trang thành công; reload vẫn thành công theo Order. Cùng attempt 1, PI `pi_3UQPRK2LFmlGZ81f0erCcWvh`; Order PROCESSING/PAID, attempt SUCCESS, Inventory COMMITTED; provider `amount_received=690000 VND`, một PI succeeded. [Hủy phục hồi](./e2e-payment-fix-evidence-2026-10-14/PAY02-3ds-cancel-recovered.png), [thành công](./e2e-payment-fix-evidence-2026-10-14/PAY02-3ds-retry-success.png), labels `fix3DS-*`/`provider-audit`/`final-reservations`. Regression riêng giữ cùng intent sau card decline đạt. |
| Regression tự động | **40/40 đạt**: payment safety, theme, command/operation và paid-cart sync. [JSON](./e2e-payment-fix-evidence-2026-10-14/regressions.json). |
| Reproduction ban đầu sau sửa | **2 đạt, 2 còn fail**: F10-01/F10-05 đạt; F10-03/F10-04 còn lỗi P2 ngoài phạm vi hai P1. [JSON](./e2e-payment-fix-evidence-2026-10-14/reproductions-after-fix.json). Lệnh diagnostic trả exit 1 vì hai lỗi còn mở, không tính suite này xanh. |
| Typecheck / ESLint | Đạt `tsc --noEmit` và ESLint các file production/test thay đổi. |
| Production build / deploy local | **Đạt**. Next 16.2.9 / Node 20, 38 static pages; build cuối `qwst5jClgXFC_eTkg9W46`, exit 0. Container `frontend-step4` đã chạy lại; thanh toán 770055 kiểm trên bản này. [Validation summary](./e2e-payment-fix-evidence-2026-10-14/validation-summary.json). |

Lượt sửa tạo 4 Order QA (770051/52/53/55). 770053 dùng bản sửa trung gian để phát hiện lỗi hủy 3DS đã nêu ở trên, sau đó hết hạn thật; không dùng nó để chứng nhận bản cuối. Audit cuối: 770051/52/53 canceled, tiền nhận 0, kho RELEASED; 770055 paid, kho COMMITTED. Không pause service trong lượt sửa. Dữ liệu kiểm chứng qua API/SQL chỉ đọc, thẻ Sandbox nhập trong iframe Stripe; evidence không lưu PAN/CVC/credential.

## Lỗi môi trường phát sinh khi retest

Chuẩn bị Order 770055 có hai lần `POST /api/v1/carts/mine/items` trả **503 PRODUCT_UNAVAILABLE**, request ID `1f08307d-78cf-484b-8d2c-e4c97d49acc7` (17:26:57) và `f372879f-d3df-4db3-b00b-428bb9f2f596` (17:27:47). Cart log xác nhận gRPC Product `DeadlineExceeded` rồi `product circuit breaker is open`; đây là **lỗi backend/dependency**, không phải Stripe form. Preview sau add thất bại trả CART_EMPTY/422; không tạo Order từ hai lần này. Thử lại lúc 17:29:39 add 201 và submit 201 tạo 770055. Khi khôi phục giỏ QA có thêm ba 503 request `dd288cdf-5073-49ce-a51e-b582bae0fe3a`, `6c9e7139-3793-4aca-8cbe-d9dee4ee59e6`, `d5a50449-2ded-4a55-a05b-2bf3cc44933d`. Thử lại cùng idempotency key cuối cùng add **201 lúc 17:37:24**, GET cart 200 xác nhận SKU/quantity khớp snapshot gốc (QA Voucher Buyer 9, quantity 1). Các response được giữ trong `runtime.jsonl`; không sửa Cart/Product trong phạm vi hai P1.

Build trong container đang chạy gặp lock còn sót và một lượt bị gián đoạn trước khi đủ manifest (`ENOENT prerender-manifest.json` lúc server khởi động). Chỉ dọn file lock cụ thể sau khi xác nhận không có build process; build cuối chạy bằng container Node 20 riêng dùng cùng volume, exit 0 rồi server khởi động thành công. Không kết luận lỗi manifest này là lỗi nghiệp vụ checkout/payment.

## Trạng thái checklist và phần còn mở

Kết quả cập nhật luồng 10: **4 Đạt, 6 Đạt một phần, 3 Có lỗi**. PAY10 từ Có lỗi sang Đạt một phần vì gate đã sửa nhưng chưa audit HAR/storage/log/analytics đầy đủ. PAY07 vẫn Có lỗi do F10-03; PAY13 vẫn Có lỗi do F10-04; PAY12 vẫn Có lỗi do F10-06. Không nâng các ID có nhánh chưa chạy thành pass trọn vẹn.

- **F10-03 — P2 còn mở:** callback CANCELLED/PENDING vẫn hiển thị chờ thanh toán. Hook đã dừng polling cho terminal Order trong lượt sửa này, nhưng nội dung/view-model callback chưa sửa; reproduction vẫn fail.
- **F10-04 — P2 còn mở:** SDK Stripe không sẵn sàng thiếu thông báo/cách phục hồi; reproduction vẫn fail.
- **F10-06 — P2 còn mở:** runtime đối soát mở drift giả cho FAILED/provider canceled; cần kiểm tra parity bản backend deploy như báo cáo ban đầu. Không thay backend hoặc đóng case bằng SQL trong lượt này.

Các gate Back/expired-auth, browser offline/response loss/CDN fault, timer-capture/voucher race, provider unknown→manual review và first-delivery out-of-order vẫn giữ như báo cáo ban đầu. Test mock về lỗi transport kiểm chứng logic frontend, không chứng minh đã mô phỏng network outage E2E hay khóa xuyên tab/thiết bị. Lần thử reload khi 3DS modal đang mở bị browser chặn/ERR_ABORTED; không tính là pass reload giữa challenge.
