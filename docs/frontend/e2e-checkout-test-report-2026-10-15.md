# Kiểm thử Checkout CHK01–CHK20 — 15/10/2026

> **Cập nhật sau lượt test:** F08-01/F08-02 đã được sửa và retest local trong
> [báo cáo sửa](./e2e-checkout-fix-report-2026-10-15.md). Nội dung bên dưới giữ nguyên
> bằng chứng lịch sử trước sửa; hồ sơ legacy Order 770072 vẫn cần recovery riêng.

## Kết luận

Đã kiểm tra lại **toàn bộ 20 ID của phần 8**, bao gồm tất cả ID trước đây ghi đạt một phần. Kết quả theo chuẩn bằng chứng E2E của checklist: **7 Đạt, 11 Đạt một phần, 2 Có lỗi**. “Đã kiểm tra 20 ID” không có nghĩa mọi biến thể của cả 20 ID đều đã pass trên browser. Các giới hạn còn lại được ghi ở từng dòng bên dưới.

Phát hiện **F08-01 P1**: provider từ chối tạo PaymentIntent cho 1 VND nhưng Order lặp `UNKNOWN`, submission kẹt `PREPARING`, huỷ không hoàn tất. Phát hiện **F08-02 P2**: recovery giữ lỗi GET 404 cũ, che lỗi Submit 410 hết hạn và giữ nút gửi lại token cũ. **Chưa sửa source hoặc deploy bản sửa** trong lượt này.

Hai đơn `770064`, `770080` đã thanh toán Stripe Sandbox qua UI, webhook thật → Order `PROCESSING/PAID` → Inventory commit → Cart cleanup; sau kiểm chứng đã yêu cầu hoàn tiền qua API Admin và xác nhận `REFUNDED`.

## Môi trường, phương pháp và dữ liệu

- Thời gian bắt đầu khoảng **13:07, ngày 15/10/2026 (UTC+7)**. Commit nền: `58dc797c957a0dffbad25ace76e39f0aac5b5b31`. Working tree đã có nhiều thay đổi trước lượt test; không reset, build hay thay artifact của ứng dụng.
- UI thật: Codex in-app browser, `http://localhost:3000`; Gateway `http://localhost:8088`. Xác nhận CDC Payment, Order, Inventory: connector và task đều `RUNNING`.
- Bốn Buyer QA mới có prefix `qa-chk8-{a,b,c,d}-1792044640064@technova.test`, tạo/verify qua Auth thật và chờ User bootstrap. Buyer A đi từ không có địa chỉ → thêm địa chỉ trên UI. Các địa chỉ/sản phẩm/stock của lượt này là dữ liệu QA riêng.
- Product `01a13e2f-2fb3-7de8-9890-7702b4231d97`, slug `qa-chk8-1792044640064`; SKU A `01a13e2f-2fcc-7ed4-92c9-037cb761db84` (100.001 VND), SKU B `01a13e2f-2ffd-723c-a5fe-b0f12216f6c9` (50.003 VND), SKU cuối `01a13e35-67dc-79a8-a4aa-fc0b0e1547ae` (20.001 VND, đúng một suất).
- Nhập/điều chỉnh tồn qua command API Inventory, có audit và command ID. Thay giá/status qua API Product với ETag. Tạo voucher/campaign/wallet qua Promotion thật. Không chèn Order, Payment, reservation, giả event PAID hoặc sửa đồng hồ/TTL để đánh dấu E2E đạt. SQL chỉ dùng đọc và đối chiếu.
- Proxy browser `localhost:3011` chuyển tiếp về frontend thật: cắt response **sau** Preview/Submit backend thành công. Nhánh polling hơn 90 giây chủ động trả `202 RESULT_UNKNOWN` cho browser trong 105 giây; đây là mô phỏng transport/presentation có kiểm soát, không phải bằng chứng Order thật chậm 105 giây.
- Checkout chẩn đoán `localhost:18096` dùng **đúng image runtime** và proxy dependency, không đăng ký route Gateway. Ban đầu dùng URL Redis DB1 nhưng đã phát hiện vẫn dùng DB0; guard của Buyer A bị ảnh hưởng trong harness, đã chờ recovery terminal trước khi tiếp tục. Sau đó chuyển sang container Redis QA riêng. Không mô tả lượt ban đầu là đã cách ly active pointer. Các ca đi thẳng Checkout với identity QA đã biết được ghi là **API/integration bổ sung**, không chứng nhận tuyến xác thực Gateway.
- Bộ regression chạy lần này: **42/42 frontend**; backend Checkout **154 test được báo cáo, 153 thực thi đạt, 1 skipped, 0 failure/error**. Backend dùng Redis thật + WireMock HTTP/FakeProduct gRPC; không tính là 153 E2E. Test live idle dài là ca skipped.

## Kết quả từng ID

| ID | Kết quả | Đã chạy / quan sát | Giới hạn còn lại |
|---|---|---|---|
| CHK01 | **Đạt** | Buyer A có cart và địa chỉ default, Preview UI 100.001 VND, integer, không phí ship; đổi địa chỉ rồi Submit UI → `770063`, attempt 1. Preview không giữ stock. `770064` bổ sung hành trình PAID/webhook/commit/cart cleanup. | Không chứng nhận tải lớn/SLO. |
| CHK02 | **Đạt** | Buyer mới không địa chỉ: UI “Chưa có địa chỉ nhận hàng”, không Submit; đi tới sổ địa chỉ, thêm qua UI, quay lại Checkout. Chọn Alternate qua UI có quote mới. API xác nhận address snapshot đúng và Submit token cũ trả `410 CHECKOUT_SUPERSEDED`. | — |
| CHK03 | **Đạt một phần** | API: cart rỗng → `422 CART_EMPTY/EDIT_CART`; SKU inactive thật → `SKU_UNAVAILABLE`; address non-owner/missing/deleted → `ADDRESS_NOT_FOUND/CHANGE_ADDRESS`; thiếu tồn → `INSUFFICIENT_STOCK`. Snapshot Cart thiếu SKU hoặc product/SKU mismatch được inject vào Checkout chẩn đoán, Product vẫn thật, đều bị từ chối. Foreign submission token trả 404 không lộ Order. | Các nhánh Cart snapshot bị hỏng và địa chỉ đã xoá chưa chạy toàn bộ bằng thao tác browser. Không nâng toàn ID lên pass E2E. |
| CHK04 | **Đạt một phần** | API quantity 100 bị từ chối; hai line ở hai kho tạo quote đủ hai line; làm một line hết tồn → fail toàn quote. Một line quantity 5, tồn tổng hai kho đủ nhưng không kho riêng nào đủ → `422 INSUFFICIENT_STOCK`, không split quantity. | Chưa thao tác toàn ma trận nhiều kho qua browser. |
| CHK05 | **Đạt một phần** | Checkout chẩn đoán gọi backend thật qua proxy: Cart/User/Inventory/Pricing lần lượt HTTP 500, 200 sai schema, timeout → `503 CHECKOUT_UNAVAILABLE`. Product gRPC stall → 503. Sau Preview thất bại, `previous_checkout_token` cũ vẫn dùng được để tạo quote thay thế thành công. | Product response gRPC sai schema/status chi tiết nằm trong regression; chưa inject mọi fault qua browser/Gateway. |
| CHK06 | **Đạt một phần** | Voucher trừ hết 100.001 → `422 FINAL_AMOUNT_NOT_PAYABLE`; trừ 100.000 → Preview final 1 VND; 12,34% của 100.001 → discount 12.340, final 87.661; giá 1.000.000.000.000 vẫn integer chính xác, đã phục hồi giá. Submit 1 VND sang provider thật tái hiện F08-01. | Chưa chạy toàn bộ boundary int64/overflow, ma trận rounding bằng UI. Provider từ chối 1 VND là giới hạn hợp lệ; lỗi workflow được tính tại CHK18. |
| CHK07 | **Đạt** | Double-click UI tạo đúng `770063`, replay cùng token cùng order/attempt. Burst sáu request qua Gateway: 201/202/429, không nhân đơn. Burst sáu request trực tiếp Checkout: đúng một 201, năm 202 PREPARING; Order `770070` chỉ một initial attempt. SQL đối chiếu initial attempt của các Order QA không trùng. Recovery sau cancel không trả payment usable/secret cũ. | 429 của Gateway là rate limit đúng, không tính lỗi sản phẩm. |
| CHK08 | **Đạt** | Cùng key/body replay cùng token; khác body → `409 IDEMPOTENCY_KEY_REUSED`. Browser response Preview bị cắt sau 200: khóa địa chỉ/Submit, “Thử lại cùng báo giá”; retry dùng **cùng key và body**, nhận quote. | Không tăng hoặc rút ngắn window 5 phút; chưa kiểm boundary chính xác phút thứ 5. |
| CHK09 | **Đạt** | API và UI Buyer B: Preview quantity 1, session khác tăng quantity rồi bấm Submit → `409 CART_CHANGED`, changed_fields CART, UI hiện lỗi và “Xem báo giá mới”; không tự Submit quote mới. | — |
| CHK10 | **Đạt một phần** | Selling price 100.001 → 120.001 sau quote → `409 PRICE_CHANGED`; ACTIVE → INACTIVE → `409 SKU_UNAVAILABLE`. Đổi tên Product đơn thuần vẫn Submit được (`770078`), giữ snapshot quote. Phục hồi giá/status/tên. | Thử chuẩn bị category ancestry bị Product `CATEGORY_NOT_LEAF` chặn vì category gốc đang chứa Product; không coi là lỗi Checkout/pass của nhánh. Category/image/list-price-only có regression nhưng chưa E2E runtime đầy đủ. |
| CHK11 | **Đạt một phần** | Pause campaign sau Preview voucher → `409 PROMOTION_CHANGED`, action `CHANGE_VOUCHER`, changed_fields PROMOTION; không tự bỏ discount/đặt đơn. Kết hợp cart+price+campaign thay đổi vẫn giữ đủ changed_fields. | Chưa chạy riêng mọi nhánh voucher expiry, đổi discount, revision và eligibility qua browser. |
| CHK12 | **Đạt một phần** | Đọc allocation plan thật, Preview SKU B rồi làm hết available tại kho được chọn; kho kia còn stock nhưng Submit → `409 INVENTORY_RESERVATION_REJECTED`, không reroute. Preview mới thành công theo kho còn stock. Phục hồi bằng adjustment QA. | Chưa chạy toàn branch đổi operational state/warehouse metadata bằng browser. |
| CHK13 | **Có lỗi — F08-02 P2** | Hai tab thật: tab mới có quote, tab cũ Submit → `CHECKOUT_SUPERSEDED`, có CTA xem quote mới. Token B tạo 13:12:27, expires 13:32:27; Submit 13:32:46 → `410 CHECKOUT_EXPIRED`. Recovery UI GET 404 rồi resend nhận 410 nhưng bị che bởi 404 cũ. | Nhánh hết hạn backend đạt; UI phục hồi chưa đạt, không giữ trạng thái pass/một phần cũ. |
| CHK14 | **Đạt một phần** | Hai request đổi address cùng previous token: một 200, một `409 ACTIVE_CHECKOUT_CHANGED`. Trong lúc POST Order thật bị trì hoãn, duplicate Submit trả 202 PREPARING và Preview mới trả `SUBMISSION_IN_PROGRESS/VIEW_SUBMISSION`. Khi RETRYABLE cũng chặn fresh quote. | Race address/voucher đồng thời ở hai tab thật chưa chạy đủ; race address và guards đã qua API. |
| CHK15 | **Đạt** | URL recovery được ghi trước response. Cắt response Submit sau Order accept (`770064`); browser giữ đúng token, resume/reload vẫn về payment attempt 1. Thanh toán UI Sandbox → Order PAID/Inventory commit/Cart cleanup. Không tạo đơn hoặc attempt thứ hai. | Chưa thử mọi kiểu đóng browser/OS crash. |
| CHK16 | **Đạt một phần** | Order POST 503 → RESULT_UNKNOWN; GET 404 trong in-flight window không POST lại; GET lỗi → vẫn UNKNOWN. Sau window, proof 404 cho retry: proxy xác nhận **cùng Idempotency-Key và SHA-256 payload**. Quá 2 phút → `409 SUBMISSION_NOT_ACCEPTED/START_NEW_PREVIEW`. Revalidation 503 → RETRYABLE; recovery revalidate trước gọi Order. | Các fault điều khiển trên Checkout chẩn đoán; chưa chạy tất cả qua browser/Gateway. |
| CHK17 | **Đạt** | Browser bị trả 202 trong 105 giây: sau 90 giây có “Kiểm tra lại kết quả”, giữ token, không tự tạo key/quote. Resume → payment đúng `770064`; rời trang/reload recovery cũng đúng. Submission `770063` đã cancel/payment unusable → chi tiết Order, không mở payment form. | 105 giây là fault proxy trình duyệt, không phải độ trễ thật của Order. |
| CHK18 | **Có lỗi — F08-01 P1** | Promotion Reserve race hết lượt redemption sau revalidation: `409 PROMOTION_RECALCULATION_NEEDED`, dropped reason BUDGET_EXHAUSTED; Inventory của Order thua `770076` RELEASED. Payment provider init 1 VND bị từ chối thật, nhưng `770072` PREPARING/UNKNOWN lặp; cancellation đã accept vẫn không hoàn tất. | Hold-window/cancellation không thể chứng nhận đạt khi workflow còn kẹt; xem lỗi chi tiết. |
| CHK19 | **Đạt một phần** | Hai Buyer Preview cùng SKU một suất, cùng Submit: đúng một 201, bên thua `INVENTORY_RESERVATION_REJECTED/EDIT_CART`. Lặp race và thanh toán UI đơn thắng `770080`; Inventory on_hand 1, committed 1, reserved 0, available 0; không âm/không partial hold của loser. | Race Preview/Submit điều khiển qua API hai session; chưa chạy hai browser context riêng đồng thời. Thanh toán winner qua browser thật. |
| CHK20 | **Đạt một phần** | Submit cùng thay CART/PRICE/PROMOTION: code CART_CHANGED và đủ ba changed_fields. CART+AVAILABILITY giữ đủ hai field. Trong cùng wave Preview, Product timeout + address missing → infrastructure 503 trước; hồi gRPC → ADDRESS_NOT_FOUND. | Không cố yêu cầu gọi dependency của wave sau khi Cart wave trước đã rỗng. Chưa chạy toàn tổ hợp/UI wording. |

## F08-01 — P1: Provider rejection làm preparation và huỷ bị kẹt

**Tái hiện bằng backend thật, không inject lỗi provider.**

1. SKU A giá 100.001 VND, một đơn vị trong cart; voucher PUBLIC_SAVE trừ 100.000 VND, đã save và đủ điều kiện.
2. Preview final **1 VND** thành công đúng guard; Submit token `42b3ab42-96c1-4a1e-a51f-1432f39e1920` → Order **770072**.
3. Inventory và Promotion Reserve đều ACCEPTED. Stripe từ chối tạo intent: HTTP **400**, `amount_too_small`, số tiền quy đổi thấp hơn mức tối thiểu. Đây là rejection hợp lệ của Sandbox.
4. Payment transaction `TXN_01M4Z3HKGCNEPCKWF84BHP0286`: `INITIATING`, `requires_manual_review=true`. Provider operation `POP_01M4Z3HKGCV5BW0EPS5H3WKB1K`: **PROVIDER_REJECTED**, attempt_count **1**. Case **PRC_01M4Z3HKX7VQNHKMJJQF8VQBQ9**, reason PROVIDER_CREATE_REJECTED, OPEN.
5. Payment trả `503 PROVIDER_REQUEST_REJECTED`, `retryable=false`. Order checkpoint PAYMENT_INITIATE vẫn **UNKNOWN**, lặp cùng command. Việc lặp này không tạo nhiều PaymentIntent; provider operation chỉ có một lần dispatch.
6. Buyer cancellation lúc **13:24:17** trả 202, operation `01a13e3b-a1ea-7bd8-bfa0-e6d94ebbc678`; Order chuyển **CANCELLING**, submission vẫn **PREPARING** và operation chưa hoàn tất. Preview mới trả **409 SUBMISSION_IN_PROGRESS**.

**Expected:** phân giải rejection/đường kiểm tra thủ công thành trạng thái phục hồi cụ thể; cancellation và hold-window không mắc vô hạn trong vòng initiate. Chỉ cleanup khi đã có proof non-capture phù hợp; không tự suy đoán provider thất bại hoặc bỏ qua kiểm tra tài chính.

**Observed:** UI chỉ có “Đang kiểm tra kết quả đặt hàng” và nút kiểm tra tiếp; không có payment form, không có terminal problem/action. Buyer bị chặn checkout mới. Tài nguyên Inventory vẫn RESERVED ở các mốc audit trước hạn; Promotion Reserve checkpoint ACCEPTED. Không ghi nhận capture, double charge hoặc stock âm.

**Vị trí có bằng chứng cho nguyên nhân:** [PaymentController.java](../../java/services/payment-service/src/main/java/com/platform/paymentservice/adapter/in/http/PaymentController.java) dòng 207–208 trả 503 cho ProviderRejected; [HttpRemote.java](../../java/services/order-service/src/main/java/com/ecommerce/order/client/HttpRemote.java) dòng 80 phân loại mọi 5xx thành UNKNOWN; [MessageQueueWorkflow.java](../../java/services/order-service/src/main/java/com/ecommerce/order/workflow/MessageQueueWorkflow.java) dòng 101–109 lặp untilKnown; [CheckoutWorkflowImpl.java](../../java/services/order-service/src/main/java/com/ecommerce/order/workflow/CheckoutWorkflowImpl.java) dòng 108 chưa qua được initiate để tới kiểm tra payment window. Đây là bất tương thích kết quả giữa service và vòng đợi workflow, không phải lỗi của guard final=1.

Evidence: [provider rejection](./e2e-checkout-evidence-2026-10-15/F08-01-provider-rejection.txt), [runtime snapshot](./e2e-checkout-evidence-2026-10-15/runtime-snapshot.json), [submission + cancellation](./e2e-checkout-evidence-2026-10-15/F08-01-preparing-after-provider-reject.json), [UI](./e2e-checkout-evidence-2026-10-15/F08-01-stuck-preparing.jpg). **Audit lúc 13:36:44 (UTC+7), sau hạn giữ kho 13:36:12:** Inventory vẫn RESERVED, Order CANCELLING, cancellation ACCEPTED, submission PREPARING. Case tài chính vẫn OPEN. Không sửa tài chính trực tiếp để ép đóng case.

## F08-02 — P2: GET 404 cũ che lỗi Submit 410 trong recovery

**Tái hiện trên browser + Gateway thật, không proxy fault.**

1. Buyer B có token `907abed3-eacb-40e5-baee-6f9a40cc2aba`, tạo lúc **13:12:27.438**, expires **13:32:27.438**; không submit trong 20 phút.
2. POST Submit lúc **13:32:46** trả 410 CHECKOUT_EXPIRED, action START_NEW_PREVIEW.
3. Mở `/checkout?submission=907abed3-eacb-40e5-baee-6f9a40cc2aba`. GET submission lúc **13:33:09.335** → 404 SUBMISSION_NOT_FOUND, trace **d01e0edd3f4dc582e98fa71e18c07faf**. GET 404 là đúng cho token chưa từng claim.
4. Bấm **“Gửi lại cùng yêu cầu đặt hàng”**. POST lúc **13:33:09.497** → **410 CHECKOUT_EXPIRED**, request **98789789-c6d5-441b-ae17-696c47324f1e**, trace **141229268666fc96937f8b212dc9ce33**.
5. Chờ ổn định: UI vẫn báo **“Báo giá này chưa được đặt hàng”**, vẫn hiện mã tra cứu của GET 404 và nút gửi lại; **không có “Xem báo giá mới”**. UI vẫn giữ kết quả này sau khi request đã hoàn tất. POST API độc lập vẫn 410.

**Expected:** hiển thị lỗi terminal mới nhất và START_NEW_PREVIEW; ngừng gợi ý resend token hết hạn.

**Nguyên nhân đối chiếu source:** [checkout-page-content.tsx](../../frontend/src/components/checkout/checkout-page-content.tsx) dòng 52 ưu tiên `submission.error` trước `submit.error`; dòng 105 quyết định resend chỉ từ cached SUBMISSION_NOT_FOUND. [use-checkout.ts](../../frontend/src/hooks/use-checkout.ts) dòng 52 tắt query khi Submit gặp lỗi non-retryable, nên 404 cũ tiếp tục thắng và không có lần đọc mới thay thế.

**Tác động:** người dùng lặp Submit một token hết hạn, không nhận đúng hướng dẫn phục hồi. Có thể đi vòng qua Cart rồi mở Checkout mới; server vẫn ngăn đặt đơn hết hạn. Không nhân đơn/charge.

Evidence: [ảnh UI](./e2e-checkout-evidence-2026-10-15/F08-02-expired-recovery.jpg), [DOM](./e2e-checkout-evidence-2026-10-15/F08-02-expired-recovery.txt), [response API](./e2e-checkout-evidence-2026-10-15/F08-02-expiry-api.json), [expiry thật](./e2e-checkout-evidence-2026-10-15/CHK13-expiry.json), [trace correlation](./e2e-checkout-evidence-2026-10-15/checkout-traces.jsonl).

## Điểm cũ tái hiện và sự cố chuẩn bị môi trường

- Order `770063` đã CANCELLED vẫn hiện “Chờ thanh toán” và “Đang chuẩn bị”; địa chỉ Order hiện `00001, 001, 01`. Đây là tái hiện **F11-03/F11-05 P3** đã có trong báo cáo Order, không tạo ID mới hay tính là lỗi Checkout mới. Recovery payment unusable vẫn chuyển đúng trang Order.
- Lúc đầu hầu hết container dừng. Khởi động các container hiện có đồng thời làm Checkout/BFF fail warm-up 30 giây khi Product/Promotion chưa ready; một số Go/Temporal cũng cần start lại sau DB/broker. Khởi động lại sau khi dependency healthy thì phục hồi, không đổi timeout. Đây là sự cố thứ tự khởi động trong bước chuẩn bị, chưa đủ cơ sở kết luận lỗi nghiệp vụ hoặc đường `docker compose up` chuẩn.
- Một số phép kiểm tra harness ban đầu dùng sai expected status/code (`201/202` thay vì receipt 200, IDEMPOTENCY_CONFLICT thay vì IDEMPOTENCY_KEY_REUSED), dùng field read-only `is_default` khi tạo address hoặc access token đã hết 15 phút. Đã sửa setup/re-auth và chạy lại nhánh thực tế. `checks.json` là log kiểm tra **tạm** của harness, có các false này; không dùng nó để đếm lỗi ứng dụng. File tạm cũng không bao trùm mọi check muộn do array bị reassign giữa các cell; `requests.json`, trace, SQL audit, DOM/ảnh và `final-evaluation.json` là bằng chứng cho kết luận cuối.
- WebMCP fill form Stripe timeout ở công cụ sau khi đã điền thẻ; kiểm tra DOM xác nhận form đủ trước khi click thanh toán. Cả hai giao dịch Sandbox thành công; không tính timeout công cụ là lỗi frontend.

## Evidence và trạng thái cuối

- [requests.json](./e2e-checkout-evidence-2026-10-15/requests.json): request/response, thời gian, status, correlation; không chứa bearer token, password hoặc client_secret.
- [browser-network.jsonl](./e2e-checkout-evidence-2026-10-15/browser-network.jsonl): body/key Preview bị mất response và replay; Submit bị cắt sau accept.
- [dependency-network.jsonl](./e2e-checkout-evidence-2026-10-15/dependency-network.jsonl): faults; retry Order cùng key/SHA-256 payload.
- [frontend-tests.txt](./e2e-checkout-evidence-2026-10-15/frontend-tests.txt), [backend-tests.txt](./e2e-checkout-evidence-2026-10-15/backend-tests.txt): kết quả regression bổ sung, không thay E2E.
- [fixture.json](./e2e-checkout-evidence-2026-10-15/fixture.json), [runtime-final.json](./e2e-checkout-evidence-2026-10-15/runtime-final.json): fixture, cleanup, Order/Inventory/Payment audit cuối.

Giữ Order/case audit của F08-01 để xử lý theo runbook; không sửa SQL, xoá case hoặc giả proof tài chính. Các tài khoản/địa chỉ QA còn lại được giữ làm fixture có tên rõ ràng. Artifact và proxy test nằm trong thư mục evidence, không thay code sản phẩm. Chi tiết dọn container/proxy và tài nguyên còn giữ được ghi trong `runtime-final.json`.
