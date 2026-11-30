# Sửa F11-01 và F11-02 — Order Buyer/Admin (14/10/2026)

Nguồn: [báo cáo luồng 11](./e2e-orders-test-report-2026-10-14.md). Phần 1: **F11-01 (P2)** refund thất bại báo sai nguyên nhân. Phần 2 (cuối file): **F11-02 (P3)** UI sinh Idempotency-Key mới khi kết quả chưa rõ.

## Phần 1 — F11-01

## Lỗi

Khi Payment từ chối hoàn tiền (ví dụ PaymentIntent đã được hoàn ngoài hệ thống), operation của Order vào `MANUAL_REVIEW_REQUIRED` — đơn sang `RETURN_REQUESTED/REFUND_FAILED`, hồ sơ `FAILED`, chờ Finance. Nhưng:

1. Backend gắn vào operation `failure.code = INVALID_ORDER_TRANSITION` (“trạng thái đơn không cho phép chuyển”), sai bản chất.
2. Frontend dịch mã đó thành “Trạng thái đơn hàng hiện tại không cho phép thao tác này.” (Admin) hoặc, với mã không có trong catalog, “Đã có lỗi xảy ra. Vui lòng thử lại.” (Buyer). Cả hai mời người dùng gửi lại; nút “Xác nhận” vẫn bật.
3. Phát hiện thêm khi viết test: với Buyer return, khi Inventory đóng scope xong (`ScopeFinalization`), operation được chuyển lại `MANUAL_REVIEW_REQUIRED` nhưng truyền `problem = null`; `OperationStore.transition` ghi đè cột `problem`, nên `failure` mất hẳn và UI rơi về câu chung chung.

## Thay đổi

**Order service**
- `ErrorCode`: thêm `REFUND_MANUAL_REVIEW_REQUIRED` (`409`, `retryable=false`).
- `RefundSaga.manualReview` và `ScopeFinalization.manualReview` dùng mã mới thay cho `INVALID_ORDER_TRANSITION` (mọi nhánh: refund thất bại/đảo, Payment từ chối command, return quá 30 ngày hoặc Inventory từ chối `RegisterRefundScope`, đóng scope bị từ chối/`RECOVERY_REQUIRED`/`CONFLICT`).
- `ScopeFinalization` (đoạn đóng scope hoàn tất): khi trạng thái tài chính là thất bại, truyền lại problem `REFUND_MANUAL_REVIEW_REQUIRED` thay vì `null`.
- Operation của payment-attempt vào `MANUAL_REVIEW_REQUIRED` (`DEPENDENCY_UNAVAILABLE`) giữ nguyên.

**Frontend**
- `lib/order.ts`: `MANUAL_REVIEW_MESSAGE`, `isManualReviewOperation`, `operationFailureMessage`. Mọi operation `MANUAL_REVIEW_REQUIRED` dùng một câu: “Yêu cầu đang được bộ phận vận hành kiểm tra thủ công. Bạn không cần gửi lại — hãy tải lại đơn hàng sau để xem kết quả.” bất kể `failure.code` (kể cả mã cũ, nên không phụ thuộc thứ tự deploy). `REJECTED`/`FAILED` vẫn dịch theo mã.
- `problem-messages/commerce.ts`: câu cho `REFUND_MANUAL_REVIEW_REQUIRED`.
- `admin-order-detail.tsx`: dialog huỷ/hoàn tiền hiện câu trên, nút “Xác nhận” khoá khi operation đang chờ kiểm tra thủ công.
- `order-detail-content.tsx` (Buyer): toast cảnh báo + khung “Trạng thái thao tác” có câu trên, đóng dialog huỷ, khoá “Huỷ đơn hàng”/“Thanh toán lại”.
- `return-request-content.tsx`: dùng cùng helper, khoá nút gửi.

**Tài liệu/contract**
- `docs/order/domain.md` §7: thêm dòng `REFUND_MANUAL_REVIEW_REQUIRED`, làm rõ `INVALID_ORDER_TRANSITION` không dùng cho manual review.
- `docs/order/data.md` (mapping operation), `docs/order/workflows.md` (Payment failure/reverse), `docs/order/decisions/ADR-020` mục 25.
- `contracts/http/order/v1/openapi.yaml` `1.1.0 → 1.1.1` (mô tả `OrderOperation`), `contracts/CHANGELOG.md`, `frontend/src/lib/api/generated/order.ts` (chỉ thêm đoạn mô tả giống bản sinh). Redocly lint: hợp lệ.

## Kiểm chứng

| Kiểm tra | Kết quả |
|---|---|
| `RefundFlowIT` thêm assert `failure.code = REFUND_MANUAL_REVIEW_REQUIRED`, `retryable=false` (refund thất bại; scope finalization recovery) | Lần đầu **fail** đúng ở lỗi mục 3 (`failure` rỗng), sau khi sửa **7/7 đạt** |
| Toàn bộ test order-service (41 test, gồm `CheckoutFlowIT`, `RefundFlowIT`, `QueryIT`, `DeliveryMigrationIT`) | Đạt |
| Frontend: `order.test.ts` (helper + catalog), `order-manual-review.test.tsx` (Buyer), `admin-manual-review.test.tsx` (Admin), mỗi ca chạy cho cả mã cũ và mã mới | Đạt; toàn bộ 42 file / 310 test đạt, `tsc` và `eslint` sạch |
| Deploy local: build lại `order-service` và frontend, restart | `healthy` |
| Retest thật: đơn 770050 thanh toán Stripe rồi hoàn PI ngoài hệ thống, Admin bấm hoàn tiền trên UI | Operation `MANUAL_REVIEW_REQUIRED`, DB `problem.code=REFUND_MANUAL_REVIEW_REQUIRED`, `retryable=false`; dialog hiện câu “kiểm tra thủ công, không cần gửi lại”, nút Xác nhận khoá ([ảnh](./e2e-orders-evidence-2026-10-14/F11-01-after-fix-admin-dialog.jpg)) |

## Ghi chú

- Đơn 770050 và 770024 để lại ở `RETURN_REQUESTED/REFUND_FAILED` (cần Finance xử lý) như dữ liệu minh chứng.
- F11-02 được xử lý ở phần 2 bên dưới.
- Build order-service chứa cả các thay đổi chưa commit của phiên khác (`CheckoutSaga`, `OrderConvergence`, `VariantSnapshot`); toàn bộ 41 test vẫn đạt.

## Phần 2 — F11-02 (P3): UI sinh Idempotency-Key mới khi kết quả chưa rõ

### Lỗi

`useCommand` xoá command ID ngay khi mutation trả về (HTTP 202 của lệnh bất đồng bộ), dù sau đó operation chưa có kết quả cuối:
- poll 45 giây hết hạn (operation còn `RUNNING`) hoặc operation ở `MANUAL_REVIEW_REQUIRED`;
- lần bấm kế tiếp sinh key mới → UI mở một ý định mới trong khi ý định cũ có thể vẫn đang chạy.

Admin còn thiếu một lớp chặn mà Buyer đã có: nút “Huỷ đơn chưa thanh toán”/“Hoàn tiền trước xuất kho” vẫn bật sau “Lệnh vẫn đang chạy”, và `openAction` luôn gọi `startNewIntent()`. Đo ở lượt chạy 14/10: 4 lần bấm liên tiếp → 4 key khác nhau. Backend vẫn chặn bằng `409 OPERATION_IN_PROGRESS`/`INVALID_ORDER_TRANSITION` nên không có tác dụng kép.

### Thay đổi (chỉ frontend)

- `hooks/use-command.ts`: tuỳ chọn `isOutcomeUnresolved(data)`. Khi trả `true` thì **giữ** `pendingId`, nên lần gửi sau là replay đúng ý định (server trả lại operation cũ) thay vì lệnh mới. Các nhánh cũ (retryable giữ key, thành công/lỗi không retry sinh key mới) không đổi.
- `lib/order.ts`: `isUnresolvedOrderResult` = poll hết hạn hoặc `MANUAL_REVIEW_REQUIRED`.
- `hooks/use-orders.ts` (Buyer) và `hooks/use-admin-orders.ts` (Admin) truyền `isOutcomeUnresolved: isUnresolvedOrderResult`.
- `admin-order-detail.tsx`: khoá hai nút tạo lệnh khi kết quả lệnh trước chưa rõ (giống Buyer); mở lại trang là bắt đầu lại, và chỉ khi operation đã kết thúc rõ ràng thì ý định kế tiếp mới sinh key mới.
- Buyer đã khoá nút từ trước (`stillProcessing`, `MANUAL_REVIEW_REQUIRED`); nay key cũng được giữ.
- `docs/frontend/implementation-plan.md` (mục 0.4 và Order Buyer/Admin) ghi quy tắc mới.

### Kiểm chứng

| Kiểm tra | Kết quả |
|---|---|
| `use-command.test.ts`: kết quả chưa rõ giữ key qua nhiều lần gửi, kết quả rõ ràng thì lần sau sinh key mới | Đạt |
| `admin-unresolved-command.test.tsx`: poll hết hạn → “Lệnh vẫn đang chạy”, hai nút khoá, chỉ một request huỷ; gửi lại ở mức hook dùng đúng `Idempotency-Key` cũ, sau kết quả rõ ràng mới đổi key | Đạt (chạy lặp 3 lần ổn định) |
| Toàn bộ frontend (44 file, 330 test, chạy tuần tự), `tsc`, `eslint` | Đạt, trừ 2 test trong `payment-safety.test.tsx` của phiên khác đang sửa dở (chạy riêng 17/17 đạt, flaky khi chạy cả bộ, không dùng `useCommand`) |
| Build + restart frontend, trên UI Admin với đơn 770054 (phản hồi `RUNNING` mô phỏng trong trình duyệt): sau 45 giây hiện “Lệnh vẫn đang chạy”, nút Huỷ/Hoàn tiền/Xác nhận giao **đều `disabled`** (trước sửa: Huỷ vẫn bật), đúng 1 `Idempotency-Key` được gửi | Đạt |

Lưu ý: giữa lúc deploy, một lần build khác chạy song song (phiên khác) ghi đè `frontend/.next`, làm `frontend-step4` báo `Internal Server Error` vài phút; sau khi build đó xong tôi restart lại container và trang hoạt động bình thường.
