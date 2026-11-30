# Kiểm chứng frontend/backend live local — 11/10/2026

Phạm vi: các gate chưa đánh dấu của bước 0–12 trong `implementation-plan.md`;
không thực hiện bước 13. Source tại `9b0af506`. Không sửa source nghiệp vụ,
không xóa Docker volume, Kafka topic hoặc consumer offset. Giữ thay đổi có sẵn
trong `contracts/catalog/interactions.yaml`.

## Runtime đang chạy

- Frontend production local: **http://localhost:3000** (`frontend-local`, Node 20,
  bản build sẵn `7tUtWuJT2hz-9quACDdv2`). Dùng production để giảm memory của dev watcher.
- Gateway: **http://localhost:8088**. Auth, User, Cart, Product, Promotion, Inventory,
  Checkout, Order, Payment, Review, Notification, PDP BFF cùng các dependency đang chạy.
- Search và Elasticsearch chạy bằng container local hiện có; Elasticsearch có ICU.
- Stripe Sandbox listener chính thức `stripe/stripe-cli` đang forward bốn event
  PaymentIntent processing/succeeded/payment_failed/canceled tới
  `/v1/payments/webhook/stripe` qua gateway. Signing secret đã lưu trong `.env.local`.
  Các khóa chỉ nằm trong cấu hình local, không đưa vào báo cáo.
- Payment, Order, Inventory và Review outbox có connector/task `RUNNING`.
  Review connector được đăng ký từ cấu hình trong repo; không chuyển event bằng tay.
- Các container có healthcheck đều healthy ở lượt kiểm tra cuối. Frontend dùng
  `next start`; Next cảnh báo bản `output: standalone` nên chạy standalone server
  khi đóng gói chuẩn. HTTP và các luồng đã nêu dưới đây vẫn hoạt động.

## Kết quả theo gate

Các request dùng JWT Auth thật qua gateway. Đơn `770004`–`770008` được tạo bằng
Preview/Submit trên frontend, chạy Temporal workflow thật. Không seed Order hoặc
phát event thanh toán/giao hàng giả để đạt gate.

| Gate | Bằng chứng | Kết quả |
|---|---|---|
| Auth/User/Cart | QA verify `204`, login `200`, User bootstrap và address `201`; Cart add `201` | PASS |
| Checkout Preview/options | Replay cùng body/key giữ token; options `200`; apply/remove voucher đổi quote; token cũ `410 CHECKOUT_SUPERSEDED` | PASS API |
| Step 11 đầy đủ | Buyer mới save voucher public 5, claim limited voucher 6 ngay trong khay; Preview lại rồi Submit voucher 6 tạo `770004` | PASS UI/API live |
| Thanh toán thường | `770004`: thẻ test 4242; webhook `200`; Payment SUCCESS → Order PAID/PROCESSING → Inventory commit → Cart cleanup | PASS E2E |
| 3DS | `770005`: thẻ test 4000002500003155; challenge hiển thị và Complete bằng bàn phím; webhook `200`, Order PAID | PASS E2E |
| Decline và retry | `770006`: thẻ 4000000000000002 báo decline; thẻ lost_card 4000000000009987 đưa attempt 1 về FAILED; UI Thanh toán lại tạo attempt 2 và 4242 thành công | PASS E2E |
| Buyer cancellation | UI huỷ `770007`, Order CANCELLED, Payment attempt CANCELED, credentials không còn trả về, Inventory release | PASS |
| Admin cancellation | `770008`, API `202`, operation `01a128ff-500e-703d-b43b-e7eb92419ccb` SUCCEEDED; Order CANCELLED | PASS API |
| Admin pre-dispatch refund | `770004` qua API, `770005` gửi từ UI, `770006` qua API; operation SUCCEEDED, Stripe refund và Order REFUNDED, Inventory release | PASS backend; UI polling còn cần kiểm tra |
| Submit replay/ownership | Replay checkout token của `770004` trả `200`, vẫn cùng order; buyer khác đọc submission/đơn mới đều `404`; non-admin gọi admin API `403` | PASS |
| Review moderation | Report `202`, reply PUT `200`, dismissal `200`; dismissal của review mới chạy qua UI và hiện toast thành công, queue sau đó rỗng | PASS API + dismissal UI |
| Review Debezium → Notification | Reply đầu của review QA `70c59c06-a7fd-4fe0-a686-264b9f903797` tự tạo inbox notification `e1496fc8-09be-45e8-9cc1-0eae2d202c82` và deep link review | PASS CDC; dùng entitlement QA cũ |
| Review takedown | Người dùng cho phép; API `201`, takedown `e319093f-9a7b-4a9e-a649-ac5858867f87`; owner read REMOVED, Notification tự nhận REVIEW_REMOVED | PASS API/CDC |
| Notification | UI thấy các thông báo Order confirmed/failed/refunded/cancelled; log in_app delivered và email sent qua Mailpit | PASS |
| Inventory operational read | Warehouses/stock/movement/dispatch/inspection/quarantine qua gateway `200`; UI warehouse có dữ liệu | PASS read |
| Search create/cancel | Run `30c269e2-09fc-4c05-a75e-06d96bcb399e`: create `202`, cancel `202`, cuối CANCELLED | PASS API |
| Search cutover/rollback | Run `4db8bce7-fe3d-4e1a-90f7-b5650223fc63` FAILED trước cutover; rollback `409 REINDEX_ROLLBACK_UNAVAILABLE` | BLOCKED bởi dữ liệu index, xem nguyên nhân dưới |
| Account deletion | Người dùng cho phép; UI xoá account QA chính xác, hiện ngày hard-delete 09/01/2027; token cũ `401 TOKEN_REVOKED`, login `401 INVALID_CREDENTIALS` | PASS UI/API |
| Deletion downstream | User log profile_anonymized=true, addresses_deleted=1, preferences_deleted=true; Notification inbox_deleted=9, requests_anonymised=11, deliveries_anonymised=19 | PASS User/Notification; không chứng nhận toàn bộ service purge |

`770004` dùng checkout token `aa9fec66-0e32-4c0a-b1da-c13ea01ca1ca`:
subtotal 13.900.000 VND, discount 10.000 VND, final 13.890.000 VND.
Các đơn còn lại không voucher, final 13.900.000 VND.

Generic decline không lập tức FAILED là policy hiện có của Payment: còn cho thử
lại trong attempt. `lost_card` là terminal, sau đó Order cho tạo attempt mới.
Không coi các response nghiệp vụ này là lỗi backend.

## Lỗi/backend blocker và nguyên nhân

### Search: index hiện tại dư bốn SKU, reindex không thể cut over

Run thất bại đã export 8 category/30 product, import 1 rating aggregate, catch-up
lag về 0. Verifier ghi:

```text
REINDEX_FAILED
 document count drifted by 4% (90 -> 86), refusing to cut over
```

Đối chiếu live Product và Elasticsearch: Product có 30 product/86 SKU; index đang
phục vụ có 90 document. Tất cả 86 SKU chuẩn đều có trong index, cộng bốn SKU dư:

| Product không còn đọc được (`404 PRODUCT_NOT_FOUND`) | SKU còn nằm trong Search |
|---|---|
| `01a0d769-0f35-7e6e-9a69-c65444822793` | `01a0d769-0f5a-765b-80fd-763637a77def`, `01a0d769-0f49-700a-821b-bc936f8eca4a` |
| `01a0eb8f-7189-7bde-a552-87bac039e3b3` | `01a0eb8f-718f-7df5-8c13-9a2fbd00d202`, `01a0eb8f-7287-7536-9f85-e244457a7175` |

Nguyên nhân trực tiếp: Search projection cũ không còn khớp Product canonical data.
Chênh lệch 4/90 = 4,44% vượt guard 2% ở
`java/services/search-service/src/main/resources/application.yml:125`;
`ReindexVerifier.countDrift` từ chối đúng thiết kế. Chưa có bằng chứng để xác định
bốn document dư bắt nguồn từ seed, thao tác DB hay thiếu xử lý event delete.

Alias hiện tại được giữ, candidate index bị dọn; không có run COMPLETED để rollback.
`REINDEX_ALREADY_RUNNING` khi tạo ngay lúc cancel chưa kết thúc và
`REINDEX_ROLLBACK_UNAVAILABLE` trên run FAILED đều là guard đúng, không phải lỗi 500.
Cần điều tra lịch sử hai Product và cơ chế reconciliation/delete của Search trước
khi sửa projection hoặc chọn chính sách rebuild. Chưa xóa document hay nới guard.

### Startup/timeouts dưới tải local — đã phục hồi

- Order lần đầu khởi động thất bại ở Temporal worker: getSystemInfo
  `DEADLINE_EXCEEDED` sau khoảng 3,67s. Temporal ổn định rồi restart Order giúp
  service healthy; toàn bộ workflow tạo đơn, thanh toán, cancel/refund trên đã chạy.
- Cart lần đầu `503 PRODUCT_UNAVAILABLE`, gRPC GetSku DeadlineExceeded; timeout
  cấu hình 200ms. HTTP/TCP Product vẫn đáp ứng. Sau warm-up/giảm tải, gRPC thành công
  và Cart add `201` trong 8–59ms. Bằng chứng là dependency latency, chưa phải lỗi SKU.
- Checkout có `503 CHECKOUT_UNAVAILABLE`; metrics Product/User timeout rồi success.
  Voucher options có một timeout khoảng 1,002s rồi `200` khoảng 456ms. Preview
  `422 INSUFFICIENT_STOCK` trước nhận hàng là guard đúng; nhận stock qua API rồi `200`.
- Docker chỉ có khoảng 7,38 GiB RAM. Chạy cả stack + frontend dev gây Watchpack
  ENOMEM, DNS EAI_AGAIN, connection reset và Docker API 500/_ping mất đáp ứng.
  Không có bằng chứng OOMKilled ở lượt inspect trước khi daemon mất đáp ứng.
  Đã phục hồi Docker Desktop, giữ volume, dùng frontend production và bật lại các
  service theo nhóm. Lượt đo sau frontend khoảng 62 MiB; stack đáp ứng ổn định.
- Notification có SQS connectivity error khi LocalStack bị dừng để giảm tải.
  LocalStack đã healthy trở lại; log mới xác nhận email/in_app delivery thành công.
- Login liên tiếp có `429`: đúng rate limit 20/IP/5 phút, 10/account/5 phút.
  QA probe sau đó tái sử dụng token, không tắt rate limiter.

Không sửa timeout/source để che các lỗi. Chưa xác định sâu từng latency spike,
không quy kết thành lỗi contract hoặc nghiệp vụ khi chưa có bằng chứng.

### Submission replay trả trạng thái checkpoint cũ

Sau `770004` đã REFUNDED, replay Submit vẫn trả `order_status=PENDING_PAYMENT`,
`payment.usable=false`. `CheckoutSubmissionService.ready` của Order hard-code
PENDING_PAYMENT trong response checkpoint, còn payment đọc mới.
Frontend đi về chi tiết đơn khi payment không usable nên không tạo giao dịch mới.
Đây là một điểm cần làm rõ nghĩa trường `order_status` hoặc sửa thành current state;
không dùng response Submit làm nguồn trạng thái vòng đời hiện tại.

## UI, responsive và a11y

Đã chụp sáu cấu hình **CSS viewport 375/768/1280 × light/dark** cho checkout,
Stripe pending, đơn đã thanh toán, danh sách đơn, Notification, Review empty,
Admin đơn PAID, Review reported queue, Inventory warehouse list, Search reindex
loading shell, account deletion, Promotion campaign list. DOM metrics xác nhận
innerWidth đúng và không tràn ngang toàn trang ở các capture này.

- Ảnh/metrics local: `.tools/frontend-live/screenshots/` và `visual-results.json`.
  Đây là evidence local bị gitignore; không đưa screenshot/secret vào contract.
- Các ảnh `order-375-*`/`order-768-*`/`order-1280-*` đầu tiên dùng viewport override
  chưa bù zoom 80%, không tính là ma trận đúng. Chỉ dùng `order-paid-*` đã đo lại.
- Đã kiểm tra một số ảnh mobile/dark và desktop bằng mắt; chưa chứng nhận mọi form,
  trạng thái lỗi/loading, media, Rule AST, return/disposition ở đủ sáu cấu hình.
- Payment Element dark: label thẻ/ngày hết hạn/CVC/quốc gia tối trên nền tối, khó đọc.
  `payment-content.tsx` chỉ truyền clientSecret/locale, chưa truyền Stripe appearance
  theo theme. Giữ gate visual mở, cần thêm appearance và kiểm tra lại tương phản.
- Keyboard: 3DS Complete, form/dismissal/account deletion Enter; dialog refund có
  focus trong dialog khi Tab. AX có label, heading, dialog và status/toast.
  Đây không phải chứng nhận NVDA/VoiceOver; native screen reader không khả dụng.
- Trong IAB, một số SPA navigation và request/polling giữ pending: refund `770005`
  đã SUCCEEDED nhưng UI cần reload để thấy REFUNDED; Search loading shell chưa hiện
  list; campaign detail chưa render nội dung ở lượt kiểm tra. Gateway API và cùng
  API qua frontend proxy đều `200` (Search ~372ms, Review ~30ms). Chưa xác định
  nguyên nhân thuộc browser/streaming/client; không coi các màn này là PASS hoặc
  kết luận backend lỗi từ riêng UI pending. Dismissal và account deletion có toast/
  kết quả cuối khi chờ đúng state, nên không kết luận mọi mutation đều hỏng.

## Fixture cuối và các gate còn mở

- QA account `qalocal20261011@technova.test`, UUID
  `f6635abe-c3c7-4c7b-b942-4f4cc9f1982e`: đã xoá theo quyền người dùng.
- Ba đơn thanh toán `770004`/`770005`/`770006` đã refund; `770007`/`770008` CANCELLED.
  Cart QA được dọn bằng DELETE batch API `200` trước khi xoá tài khoản.
- Kho QA `01a128db-5aae-7476-8bc5-bb7205b4c0ea`, SKU
  `01a0f1ee-d33a-7648-b3dd-a5b0b176dd6e`: on_hand=3, available_to_sell=3,
  reserved=0, committed=0, quarantine=0, revision=15. Giữ receipt/movement làm evidence.
- Review mới từ entitlement lịch sử `prod-live-2`: đã REMOVED theo quyền người dùng.
  Không tính entitlement lịch sử là bằng chứng Delivery → Order mới COMPLETED.
- Các gate vẫn mở: Buyer return từ đơn mới, nút đánh giá trên đơn mới hoàn thành,
  Inventory receive return → PASS/FAIL → disposition/reversal; Search cutover/rollback;
  visual/a11y đủ mọi trạng thái và screen reader; UI pending nêu trên.

Repo/compose chưa có Delivery runtime. Order cần fact có nguồn Delivery hợp lệ
`com.ecommerce.delivery.order-line.delivered.v1` (`FulfillmentIntake`), không suy ra
COMPLETED từ PAID hay physical dispatch. Vì vậy chưa có Refund Scope từ buyer return
thật để kiểm chứng chuỗi nhận/kiểm định/disposition. Cần Delivery runtime hoặc nguồn
fixture fulfillment được dự án chính thức chấp nhận; lần này không giả event giao hàng.

Các checkbox được tách live và visual để chỉ đánh dấu phần đã có bằng chứng.
Không chứng nhận tất cả gate đã hoàn thành và không chạy công việc bước 13.
