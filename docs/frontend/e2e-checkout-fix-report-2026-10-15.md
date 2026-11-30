# Sửa Checkout F08-01/F08-02 — 15/10/2026

Hai lỗi đã được sửa trong source, triển khai trên stack local và retest. F08-01 có
bằng chứng Stripe Sandbox thật; F08-02 có browser + Checkout thật với TTL QA 2 giây.
Hồ sơ tài chính cũ của Order **770072 vẫn cần xử lý riêng**, không được coi đã phục hồi.
Báo cáo này tiếp nối [lượt test CHK01–20](./e2e-checkout-test-report-2026-10-15.md).

## F08-01: Payment reject nhưng Order kẹt PREPARING

Stripe trả `400 amount_too_small` cho 1 VND. Payment trước đây lưu
`503 PROVIDER_REQUEST_REJECTED`, còn Order giữ 5xx ở UNKNOWN nên lặp initiate và không
đến được compensation. `retryable=false` chỉ cấm lặp command, không chứng minh tiền
chưa được tạo/capture; không thể sửa bằng cách coi mọi 503 là rejection.

Payment nay chứng nhận riêng **lần CREATE đầu tiên** bị Stripe trả `400 amount_too_small`:

- Trước dispatch: REQUESTED, count=0, chưa từng dispatch, chưa có provider object.
- CREATE tắt retry ẩn trong Stripe SDK; retry đi qua durable operation với cùng key.
- Persist kiểm lease/fencing, count=1, provider result đúng, payment INITIATING,
  provider ID trống, financial version=0; atomically lưu `422 PROVIDER_CREATE_NOT_ACCEPTED`.
- Proof gồm `no_payment_created=true`, `retryable=false`, transaction/operation IDs,
  order ID và attempt. Replay không dispatch lần hai; recovery worker cũng xử lý được
  khi API chết trước lần dispatch đầu.
- Không tạo transition FAILED/CANCELED giả, history, financial event hoặc review mới.
  Payment INITIATING còn lại là audit của CREATE terminal PROVIDER_REJECTED.
- Order kiểm đủ proof và identity rồi dùng `PAYMENT_INITIATION_REJECTED` để fail
  submission, bù Inventory/Promotion, cuối cùng CANCELLED. Không bind payment attempt.
- UNKNOWN, idempotency error, retry sau ambiguity và generic/legacy 503 giữ hành vi cũ.

Code chính: [Stripe adapter](../../java/services/payment-service/src/main/java/com/platform/paymentservice/stripe/StripePaymentProviderAdapter.java),
[initiate persistence](../../java/services/payment-service/src/main/java/com/platform/paymentservice/adapter/out/persistence/JdbcInitiatePaymentAdapter.java),
[Order gateway](../../java/services/order-service/src/main/java/com/ecommerce/order/client/HttpGateways.java).

## F08-02: cached GET 404 che lỗi Submit 410

Frontend ưu tiên lỗi Submit terminal mới hơn GET đã cache, ẩn resend và hiện action
của POST. Có regression cho CHECKOUT_EXPIRED, CHECKOUT_SUPERSEDED, PRICE_CHANGED.
Chỉ thao tác chủ động “Xem báo giá mới” mới tạo quote; không auto-submit/auto-preview.
Retest lâu hơn 90 giây phát hiện thêm thông báo UNKNOWN mâu thuẫn sau lỗi terminal;
đã sửa cùng nhánh: heading hướng dẫn xử lý, không hiện status retry hoặc thông báo
“Chưa có kết quả cuối” khi đã có lỗi terminal cần action.

Code: [Checkout component](../../frontend/src/components/checkout/checkout-page-content.tsx),
[regression](../../frontend/src/components/checkout/__tests__/checkout.test.tsx).

## Retest runtime

| Ca | Kết quả quan sát |
|---|---|
| 1 VND, token `d82637f5-05f1-4d46-960f-9ccc17f289c4`, Order 770082 | Submit 409 PAYMENT_INITIATION_REJECTED/START_NEW_PREVIEW; replay cùng token cùng lỗi; Order CANCELLED, submission FAILED; Inventory RELEASED/PRE_PAYMENT_SAGA_FAILED |
| Artifact cuối, token `1d951695-f7fc-4028-b719-ff72876ebaf6`, Order 770083 | Cùng kết quả; CREATE một dispatch, proof 422, financial version 0, không provider intent, không review |
| Promotion 296 / campaign 57 | reserved_quantity=0, reserved_vnd=0, used=0; wallet vẫn SAVED |
| Thanh toán hợp lệ 100.001 VND, Order 770084 | Submit 201, Payment PENDING/client data; Buyer cancel 202 rồi Order CANCELLED, Payment CANCELED; không capture |
| UI recovery hết hạn | GET 404 SUBMISSION_NOT_FOUND → user resend POST 410 CHECKOUT_EXPIRED → thông báo hết hạn, nút xem báo giá mới; không còn resend; click tạo Preview 200 |
| UI sau deadline 90 giây trên build cuối | Chờ 105 giây sau lỗi terminal: heading hướng dẫn xử lý + expiry/CTA còn đúng, không resend, không thông báo UNKNOWN hoặc status retry |
| UI lỗi Payment | Recovery lỗi PAYMENT_INITIATION_REJECTED có CTA xem báo giá mới, không đưa tới payment form |

Ca expiry dùng instance Checkout cùng image, `CHECKOUT_QUOTE_TTL=2s`, Redis QA riêng,
proxy loopback 3012 chuyển frontend thật và API Checkout QA; không giả response 404/410.
TTL stack chính vẫn 20 phút. Expiry đủ 20 phút đã được chứng minh trong lượt test gốc;
lượt sửa này kiểm lại nhánh recovery bằng TTL ngắn, không tuyên bố đã chờ thêm 20 phút.

Evidence tại [thư mục fix](./e2e-checkout-fix-evidence-2026-10-15/README.md): HTTP requests,
proof runtime, SQL chỉ đọc, Redis budget, DOM và screenshot. Hai proof 770082/770083
được validate trực tiếp bằng schema OpenAPI 3.1 mới, không lỗi.

## Contract và tài liệu

[Payment HTTP v1](../../contracts/http/payment/v1/openapi.yaml) tăng version **1.1.0**,
thêm schema proof riêng trong response 422; không đổi generic Problem thành proof.
Đã cập nhật [changelog](../../contracts/CHANGELOG.md), interaction catalog,
[ADR-024](../payment/decisions/ADR-024-certified-create-non-acceptance.md), ADR index,
Payment architecture/workflows/data/development/operations/runtime-status,
Order interfaces/workflows và Checkout recovery interfaces. Không đổi DB/event schema.
Triển khai Order consumer trước Payment producer. OpenAPI lint và bundle thành công.

## Kiểm tra tự động

- Frontend cuối: typecheck, lint, production build và **366/366 tests (46 files)** đạt; 38 test trong
  Checkout component bao gồm precedence terminal errors và hết timer 90 giây.
- Order: **43/43 tests** đạt, có PostgreSQL + Temporal test environment; regression
  mới chứng minh submission FAILED, không bind attempt, release cả hai hold và mua mới được.
- Payment toàn suite trước bước tắt retry SDK: **74 unit + 108 integration** đạt.
  Sau bước hardening cuối chạy lại **19 unit + 11 integration** trọng tâm, đều đạt:
  Stripe adapter, HTTP controller, initiate persistence/replay và recovery worker
  (gồm API crash trước dispatch đầu). Không cộng các lượt chạy lặp thành số test khác nhau.
- OpenAPI public/internal lint đạt (`CI=true`, Redocly), bundle public tạo thành công;
  hai response proof runtime validate theo schema mới đều hợp lệ.

Lệnh và output đầy đủ trong evidence README. Lượt Order regression đầu có lỗi kiểu
UUID trong truy vấn assertion của test mới; đã sửa và chạy lại toàn bộ 43 test đạt.
Payment compile đầu dùng JdbcClient API không tồn tại; đã đổi sang API hiện có trước
khi build/retest. Các log lỗi được giữ, không thay cho kết quả cuối.

## Giới hạn và cleanup

Legacy 770072 vẫn CANCELLING/PREPARING, Inventory RESERVED và review case cũ OPEN.
Receipt 503 không tự biến thành proof mới: không reset Temporal, xóa giữ chỗ, đóng case
hay sửa SQL tài chính. Cần recovery có kiểm chứng và maker-checker cho dữ liệu lịch sử;
không suy ra rằng chỉ đóng case là đủ để Order hội tụ.

Các biến thể CHK18 hold-window/cancel-during-preparation chưa có đủ browser/backend thật
trong lượt sửa, nên CHK18 giữ **Đạt một phần** dù nhánh lỗi mới đã retest đạt.
Không nâng các mục CHK khác chưa đủ bằng chứng thành pass.

Orders 770082–770084 đã CANCELLED; không phát sinh thanh toán mới. Giỏ Buyer B đã trở
về rỗng, campaign QA 57 PAUSED; wallet/audit QA được giữ. Container Checkout/Redis QA
và proxy tạm đã dừng/xóa. Giỏ tài khoản gốc không bị sửa. Những thay đổi có sẵn trong
working tree được giữ nguyên.

Các lần setup có lỗi harness (thiếu If-Match, sai payload delta/address/cancel) đã được
sửa trước khi lấy bằng chứng; một số request đầu gặp Product/Checkout 503 khi stack đang
build/test, retry sau warm-up thành công. Không tính các lần đó thành pass E2E.
Full frontend rerun còn phát hiện race trong test `payment-safety`: số lần refetch đã
tăng nhưng async finally chưa render lại nhãn nút. Đã sửa test chờ nút bằng `findByRole`
trước khi assert disabled; không đổi implementation xác nhận Stripe để làm test xanh.
