# Báo cáo đối chiếu chức năng frontend người mua với backend

> **Cập nhật sau khảo sát:** F01–F06 đã được triển khai sửa ngày 20/10/2026. Xem [kết quả sửa và kiểm thử](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-fix-2026-10-20.md). Nội dung và bộ minh chứng dưới đây ghi lại hiện trạng **trước sửa**.

Ngày khảo sát: **20/10/2026**, múi giờ Asia/Bangkok. Phạm vi: giao diện khách hàng/người mua trong `frontend/src`, gồm storefront công khai, xác thực, tài khoản và sau mua; không khảo sát tính đầy đủ của giao diện Admin.

**Kết quả:** có **6 khoảng trống ở frontend**, gồm 4 nhóm thao tác/phạm vi sử dụng và 2 nhóm thông tin hiển thị. Ngoài ra, **ví voucher độc lập còn thiếu API đọc**, còn **Chat mới ở mức thiết kế và được loại khỏi phạm vi frontend hiện tại**. Các luồng chính đều đã có triển khai; khoảng trống chủ yếu nằm bên trong các màn hình đã tồn tại.

Hai vấn đề nên xử lý trước là **không có lối tiếp tục lượt thanh toán đang chờ từ chi tiết đơn** và **sổ địa chỉ chỉ cho chọn địa giới từ bộ dữ liệu mẫu**. Bộ lọc thời gian đơn hàng cũng cần ưu tiên vì cấu hình backend mặc định chỉ tìm trong 90 ngày gần nhất.

## 1. Phương pháp và giới hạn bằng chứng

- Đọc tài liệu nghiệp vụ hiện hành và OpenAPI trong `contracts/http`; đối chiếu với route → component → hook → API adapter và kiểm tra thêm implementation backend ở các phát hiện chính. Quy tắc ưu tiên contract nằm ở [chỉ mục tài liệu](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/README.md:3).
- Kiểm kê **62 operations** hướng tới người mua/khách công khai thuộc 10 nhóm contract: **60 có đường tích hợp frontend**, **2 API Promotion được thay bằng luồng BFF có chủ đích**. Trong 60 operations có tích hợp, 6 operations có hạn chế ở bề mặt giao diện liên quan các phát hiện bên dưới. **Số endpoint được gọi không đồng nghĩa độ phủ đầy đủ của chức năng.**
- Viết và chạy **6 phép tái hiện bằng component/hook thật trong jsdom**, dùng response giả lập. Cả 6 xác nhận hành vi còn thiếu. Đây là kiểm thử quan sát hiện trạng, nên kết quả “pass” nghĩa là **tái hiện được khoảng trống**, không phải chức năng đã được sửa.
- Chạy thêm **126 kiểm thử sẵn có thuộc 8 file**, tất cả đạt. Chúng kiểm tra các hành vi đã triển khai của Order, Payment, Checkout, Review và Notification; không chứng nhận mọi nhánh của toàn hệ thống.
- **Không chạy trình duyệt, backend thật, email thật hoặc Stripe Sandbox trong đợt khảo sát này.** Các hệ quả về hành trình người mua được suy ra từ contract, code backend và kết quả render; không trình bày chúng như kết quả E2E.
- Khảo sát **working tree hiện tại**, bao gồm các thay đổi chưa commit đã có trước khi khảo sát, trên nền HEAD `3bb6de6661704e2708881473cbf4e7fc00b96cf7`. Không reset hoặc chỉnh sửa code nghiệp vụ. Hash của 44 file nguồn dùng trong bộ minh chứng nằm ở [manifest](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20-evidence/manifest.json).

## 2. Các khoảng trống đã xác nhận

Mức ưu tiên trong báo cáo là đề xuất xử lý: P1 ảnh hưởng trực tiếp khả năng mua/thanh toán; P2 thiếu thao tác hoặc hạn chế tra cứu quan trọng; P3 thiếu thông tin hỗ trợ. Việc backend có field không tự động tạo nghĩa vụ phải hiển thị field đó: F05–F06 là **thiếu thông tin trong trải nghiệm**, không được kết luận là vi phạm giao thức API.

| Mã | Mức | Chức năng còn thiếu/chưa đủ | Giao diện | Phụ thuộc xử lý |
|---|---|---|---|---|
| F01 | P1 | Tiếp tục lượt thanh toán đang `PENDING` từ chi tiết đơn | `/orders/[orderId]` | Frontend; API và màn thanh toán đã có |
| F02 | P2 | Chọn thời gian, trạng thái chi tiết và khoảng tiền để tìm đơn; tra đơn ngoài cửa sổ mặc định 90 ngày | `/orders` | Frontend; backend đã hỗ trợ |
| F03 | P1 | Nhập địa chỉ ngoài dữ liệu mẫu; hỗ trợ đầy đủ độ dài backend chấp nhận | `/profile/addresses` → checkout | Frontend + nguồn master data địa giới |
| F04 | P2 | Chỉ lưu voucher cho lần mua sau, kể cả khi đơn hiện tại chưa đủ điều kiện áp dụng | Khay voucher ở `/checkout` | Frontend; API lưu độc lập đã có |
| F05 | P2 | Xem chính xác sản phẩm/số lượng trả và phân bổ tiền hoàn từng dòng | Chi tiết trả hàng/hoàn tiền | Frontend; response đã có dữ liệu dòng |
| F06 | P3 | Xem lý do hủy/trả và các mốc vòng đời của đơn | `/orders/[orderId]` | Frontend; response đã có dữ liệu |

### F01 — Thiếu lối tiếp tục thanh toán cho lượt hiện tại

**Backend đã mô tả và triển khai:** `GET /api/v1/orders/{order_id}/payment-attempts/{attempt_number}` cho đọc lượt thanh toán hiện có. `client_secret` chỉ hiện diện khi đó là lượt `PENDING` hiện tại còn dùng được. Ngược lại, `can_retry_payment` chỉ mở để **tạo lượt mới sau lượt `FAILED`**, không dùng cho lượt còn chờ. Xem [API đọc attempt](C:/Users/ASUS/MyProjects/e-commerce-microservices/contracts/http/order/v1/openapi.yaml:213), [schema PaymentAttempt](C:/Users/ASUS/MyProjects/e-commerce-microservices/contracts/http/order/v1/openapi.yaml:973) và [guard backend](C:/Users/ASUS/MyProjects/e-commerce-microservices/java/services/order-service/src/main/java/com/ecommerce/order/service/CheckoutSaga.java:698).

**Frontend hiện tại:** chi tiết đơn chỉ có ba hành động: `Thanh toán lại` khi `can_retry_payment`, `Yêu cầu trả hàng`, `Huỷ đơn hàng`. Điều hướng sang thanh toán trong component này chỉ xảy ra sau khi tạo một attempt mới. Trang `/orders/[orderId]/payment` đã có khả năng lấy `active_attempt_number` từ đơn và đọc attempt hiện tại. Xem [nhóm nút chi tiết đơn](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/orders/order-detail-content.tsx:131), [điều hướng sau retry](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/orders/order-detail-content.tsx:49) và [trang thanh toán sẵn có](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/orders/payment-content.tsx:24).

**Minh chứng tái hiện:** fixture là đơn `PENDING_PAYMENT`, `payment_status=PENDING`, có active attempt 1, deadline tương lai, `can_retry_payment=false`, `can_cancel=true`. Render chi tiết đơn chỉ có link về `/orders` cùng hai nút `Huỷ đơn hàng` và `Cập nhật trạng thái`; không có link thanh toán. Quan sát F01 nằm trong [DOM đã ghi lại](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20-evidence/render-observations.json:2).

**Ảnh hưởng:** người mua đã rời trang thanh toán và quay lại qua lịch sử đơn không có thao tác trong màn chi tiết để tiếp tục attempt đang chờ. Truy cập trực tiếp URL thanh toán vẫn có thể hoạt động nếu attempt còn dùng được; báo cáo không kết luận hệ thống hoàn toàn không thanh toán được.

**Đề xuất:** thêm nút “Tiếp tục thanh toán” dẫn tới trang payment cho attempt hiện tại; đọc trạng thái mới và dùng các guard đang có trên trang payment. Không gọi POST tạo attempt mới để giải quyết trường hợp `PENDING`.

### F02 — Bộ lọc đơn hàng chưa khai thác đủ API, làm mất khả năng tìm đơn cũ

**Backend:** API Buyer nhận `created_from`, `created_to`, `order_status[]`, `payment_status[]`, `min_amount_minor`, `max_amount_minor`, ngoài tab/từ khóa/cursor. Khi không truyền cả hai mốc thời gian, service dùng cửa sổ mặc định 90 ngày. Điều này được nêu trong [Order OpenAPI](C:/Users/ASUS/MyProjects/e-commerce-microservices/contracts/http/order/v1/openapi.yaml:32), có [code áp dụng cửa sổ](C:/Users/ASUS/MyProjects/e-commerce-microservices/java/services/order-service/src/main/java/com/ecommerce/order/service/OrderSearchService.java:62) và [cấu hình mặc định](C:/Users/ASUS/MyProjects/e-commerce-microservices/java/services/order-service/src/main/resources/application.yml:118).

**Frontend:** route chỉ đọc `tab` và `q`; component chỉ có tab/tìm theo tên sản phẩm. `useMyOrders` chỉ gửi `limit=20`, `tab`, `q` và `cursor`. Vì vậy tự thêm `created_from` vào URL giao diện cũng không làm request backend nhận tham số đó. Xem [route parser](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/app/(site)/(protected)/orders/page.tsx:11), [form tìm kiếm](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/orders/orders-page-content.tsx:60) và [hook tạo request](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/hooks/use-orders.ts:35).

**Minh chứng tái hiện:** hook thật được gọi với từ khóa `Audit Product`; adapter nhận đúng `{ "limit": 20, "q": "Audit Product" }`. Không có filter ngày, trạng thái chi tiết hoặc số tiền. Xem quan sát F02 trong [render-observations.json](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20-evidence/render-observations.json).

**Ảnh hưởng:** với cấu hình mặc định, “Tất cả” vẫn chỉ tìm trong 90 ngày. Tải thêm trang không vượt qua điều kiện ngày đã áp dụng. Người mua không thể tìm đơn cũ bằng màn này, dù backend cho phép; vẫn có thể đọc trực tiếp chi tiết nếu đã biết ID và backend còn giữ đơn.

**Đề xuất:** bộ lọc thời gian kèm lựa chọn toàn bộ lịch sử; nhóm bộ lọc nâng cao cho trạng thái thanh toán/đơn và khoảng tiền. Đưa filter vào URL, query key và API params; reset cursor khi đổi filter. Đổi số lượng bản ghi mỗi trang chỉ là lựa chọn trình bày, không tính thành một chức năng bị thiếu riêng.

### F03 — Sổ địa chỉ bị giới hạn bởi dữ liệu mẫu và validation hẹp hơn backend

**Backend:** hỗ trợ tạo/sửa địa chỉ với mã tỉnh/quận/phường hợp lệ về định dạng; v1 chưa kiểm quan hệ địa giới vì chưa có master-data contract. Tên người nhận tối đa **200 ký tự**, địa chỉ cụ thể tối đa **500 ký tự**. Cả [schema User](C:/Users/ASUS/MyProjects/e-commerce-microservices/contracts/http/user/v1/openapi.yaml:427) và [entity validation](C:/Users/ASUS/MyProjects/e-commerce-microservices/go/services/user-service/internal/domain/entity/address.go:58) đều xác nhận giới hạn này.

**Frontend:** `VIETNAM_ADDRESS_DATA` được chú thích là dữ liệu giả lập; chỉ chứa TP.HCM, Hà Nội và Đà Nẵng. Form bắt buộc chọn các dropdown từ bảng này, không có cách nhập mã/địa chỉ hành chính ngoài bảng. Validation còn giới hạn tên **100** và địa chỉ cụ thể **255** ký tự. Xem [nguồn dữ liệu mẫu](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/lib/constants/address.ts:20), [dropdown tỉnh](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/profile/AddressForm.tsx:182) và [validation form](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/profile/AddressForm.tsx:46).

**Minh chứng tái hiện:** render form thêm địa chỉ cho đúng **3 lựa chọn tỉnh/thành**, tổng cộng bộ dữ liệu chứa **7 quận/huyện, 16 phường/xã**. Đây là số phần tử trong code mẫu, không phải nhận định về danh mục hành chính thực tế hiện hành. Kết quả được lưu ở quan sát F03 trong [JSON](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20-evidence/render-observations.json).

**Ảnh hưởng:** khách mới có nơi nhận ngoài danh sách mẫu không tạo được địa chỉ tương ứng bằng form; checkout yêu cầu có địa chỉ đã lưu nên hành trình đặt hàng bị ảnh hưởng. Địa chỉ đã được tạo qua API/kênh khác vẫn có thể nằm trong sổ địa chỉ; không kết luận checkout từ chối mọi địa chỉ ngoài mẫu. Dữ liệu tên/đường dài hợp lệ ở backend có thể bị form từ chối.

**Đề xuất:** thay bộ dữ liệu mẫu bằng nguồn địa giới đầy đủ, được quản lý phiên bản và thống nhất với backend; hỗ trợ hiển thị/sửa địa chỉ mang mã chưa có trong danh mục hiện tại. Đồng bộ độ dài và cách đếm ký tự với backend. Backend chưa có master-data API là phụ thuộc tích hợp cần giải quyết, nhưng không phải lý do để coi bộ dữ liệu mẫu hiện tại là hỗ trợ đầy đủ chức năng địa chỉ.

### F04 — Có API lưu voucher độc lập nhưng UI chỉ “lưu và áp dụng”

**Backend:** `PUT /api/v1/me/promotion-vouchers/{promotion_id}` nhận body rỗng hoặc không có `context`, chỉ lưu ví và trả `evaluation=null`. Hành động lưu kiểm `PUBLIC_SAVE`, campaign đang active, promotion enabled và các guard quyền sở hữu/số lượng; không cần đơn hiện tại đạt mức chi tối thiểu. Xem [contract lưu voucher](C:/Users/ASUS/MyProjects/e-commerce-microservices/contracts/http/promotion/v1/openapi.yaml:543), [controller](C:/Users/ASUS/MyProjects/e-commerce-microservices/java/services/promotion-service/src/main/java/com/platform/promotionservice/web/CustomerPromotionController.java:54) và [WalletService](C:/Users/ASUS/MyProjects/e-commerce-microservices/java/services/promotion-service/src/main/java/com/platform/promotionservice/service/WalletService.java:47).

**Frontend:** nút duy nhất cho public save là “Lưu và áp dụng”, bị khóa khi `!option.eligible`. Sau khi lưu/nhận thành công, hook tự gọi `onApply` để tạo báo giá áp voucher. Không có thao tác chỉ lưu cho lần mua sau. Xem [nút trong khay](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/checkout/checkout-voucher-tray.tsx:57) và [callback tự áp dụng](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/hooks/use-checkout-vouchers.ts:56).

**Minh chứng tái hiện:** voucher `source=PUBLIC`, `required_action=SAVE`, `eligible=false`, lý do `MIN_ORDER_NOT_MET`, đơn tối thiểu 500.000₫. Render khóa “Lưu và áp dụng”, không có nút chỉ lưu. Quan sát F04 nằm trong [JSON](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20-evidence/render-observations.json).

**Ảnh hưởng:** người mua không thể tận dụng khả năng lưu voucher này cho lần sau khi đơn hiện tại chưa đủ điều kiện. Khóa **áp dụng** voucher không đủ điều kiện là đúng; phần còn thiếu là **tách thao tác lưu**. Đây là năng lực backend chưa được cung cấp đầy đủ qua UI, không phải request áp voucher sai contract.

**Đề xuất:** tách “Lưu voucher” khỏi “Áp dụng”; chỉ mở lưu khi voucher vẫn có thể được lưu theo guard backend. Không suy ra rằng mọi voucher không đủ điều kiện đều lưu được. Vấn đề này khác B01: thực hiện chỉ lưu cho voucher đã có trong khay không bắt buộc chờ API liệt kê toàn bộ ví.

### F05 — Theo dõi hoàn tiền mới ở mức tổng hợp, thiếu chi tiết các dòng đã trả

**Backend:** `RefundCase.lines[]` chứa `order_line_id`, `expected_quantity`, `unit_price_snapshot`, `discount_share_snapshot`, `net_amount_snapshot`. Tiền hoàn là tổng net của các dòng được chọn sau phân bổ giảm giá. Xem [RefundCaseLine](C:/Users/ASUS/MyProjects/e-commerce-microservices/contracts/http/order/v1/openapi.yaml:1055) và [quy tắc tiền hoàn](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/order/workflows.md:556).

**Frontend:** `RefundCaseCard` chỉ hiện số tiền tổng, trạng thái, ngày bắt đầu/cập nhật, **số dòng sản phẩm** và trạng thái hoàn tất xử lý kho; không render từng dòng. Chi tiết đơn vẫn hiện toàn bộ hàng đã mua, nhưng không đánh dấu tập con thuộc refund case. Xem [RefundCaseCard](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/orders/refund-case-card.tsx:40) và [danh sách dòng của đơn](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/orders/order-detail-content.tsx:102).

**Minh chứng tái hiện:** response có dòng số lượng 2, đơn giá 100.000₫, phần giảm giá 20.000₫, tiền hoàn net 180.000₫. Component chỉ hiện tổng 180.000₫ và “1 dòng sản phẩm”; không có chi tiết phần giảm giá 20.000₫. Xem quan sát F05 trong [JSON](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20-evidence/render-observations.json).

**Ảnh hưởng:** khi trả một phần các dòng trong đơn, người mua khó kiểm tra lại sản phẩm/số lượng nào đã chọn và vì sao số tiền hoàn khác giá mua trước giảm. Việc tạo yêu cầu trả hàng và đọc trạng thái hoàn tiền **đã có**, không bị đánh giá là thiếu toàn bộ.

**Đề xuất:** ghép `refund.lines[].order_line_id` với dòng snapshot của đơn để hiển thị tên/biến thể/ảnh, số lượng và bảng gross → giảm giá phân bổ → net. Dùng số tiền backend trả, không tự suy ra một chính sách hoàn tiền mới.

### F06 — Chi tiết đơn chưa hiển thị lý do và các mốc vòng đời

**Backend:** `OrderDetail` có `cancel_reason`, `return_reason`, `paid_at`, `completed_at`, `cancelled_at`, `refunded_at`; implementation trả các trường này. Xem [schema OrderDetail](C:/Users/ASUS/MyProjects/e-commerce-microservices/contracts/http/order/v1/openapi.yaml:795), [backend gán lý do](C:/Users/ASUS/MyProjects/e-commerce-microservices/java/services/order-service/src/main/java/com/ecommerce/order/service/OrderQueryService.java:78) và [backend gán thời gian](C:/Users/ASUS/MyProjects/e-commerce-microservices/java/services/order-service/src/main/java/com/ecommerce/order/service/OrderQueryService.java:124).

**Frontend:** chi tiết đơn hiển thị ngày đặt và các badge; không dùng hai trường lý do hoặc các mốc cấp đơn nêu trên. Đã có `delivered_at` từng dòng và ngày cập nhật của hồ sơ hoàn tiền, nên không kết luận thiếu toàn bộ thông tin thời gian. Xem [header chi tiết đơn](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/orders/order-detail-content.tsx:78) và [thời gian giao từng dòng](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/orders/order-line-card.tsx:36).

**Minh chứng tái hiện:** đơn `CANCELLED`, `cancel_reason=PAYMENT_TIMEOUT`, có `cancelled_at`; render chỉ có nhãn trạng thái, không có lời giải thích hết hạn thanh toán. Quan sát F06 trong [JSON](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20-evidence/render-observations.json).

**Giới hạn phát hiện:** trang callback thanh toán **đã phân biệt** `PAYMENT_TIMEOUT`; thiếu sót nằm ở màn chi tiết đơn mà người mua quay lại xem sau đó. Xem [payment-complete-content](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/orders/payment-complete-content.tsx:66).

**Đề xuất:** bổ sung lý do bằng ngôn ngữ dễ hiểu và các mốc thời gian đã có dữ liệu. Contract hiện chưa có lịch sử sự kiện đầy đủ hay lịch sử tracking vận chuyển, nên chỉ đề xuất hiển thị các mốc sẵn có, không coi việc thiếu timeline tracking chi tiết là lỗi frontend.

## 3. Chức năng còn thiếu nhưng phụ thuộc backend/phạm vi thiết kế

### B01 — Chưa có trang ví voucher độc lập

**Hiện trạng:** không có route `/vouchers`. Người mua chỉ xem voucher trong khay của một checkout preview; chưa có nơi xem toàn bộ voucher đã lưu/được cấp, kể cả trạng thái đã dùng/hết hạn, độc lập với giỏ và địa chỉ.

**Minh chứng:** sitemap ghi `/vouchers` là “chờ API” và nêu rõ thiếu endpoint liệt kê ví không cần checkout context. Bộ kiểm kê đầy đủ public operations của Promotion hiện chỉ có suggestion, discovery, save, claim; không có API đọc ví độc lập. [Sitemap](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/sitemap.md:91), [API gap](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/sitemap.md:216), [kiểm kê operations](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20-evidence/operation-inventory.json) và [kiểm tra route](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20-evidence/source-probes.json).

**Kết luận:** đây là khoảng trống trải nghiệm có thật, nhưng **không thể quy hoàn toàn cho frontend bỏ sót API đã sẵn có**. Cần backend cung cấp đọc ví theo owner, trạng thái và phân trang, rồi xây route/menu. Không dùng suggestion/discovery phụ thuộc checkout context để giả làm danh sách đầy đủ của ví.

### B02 — Chưa có giao diện Chat theo tài liệu thiết kế

Tài liệu Chat mô tả gửi tin nhắn, đọc lịch sử, cập nhật thời gian thực bằng WebSocket, đánh dấu đã đọc, presence/heartbeat và đồng bộ khi reconnect. Những chức năng này chưa có trong frontend; quét các marker triển khai Chat trong source production không có kết quả.

**Minh chứng:** [workflow Chat](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/chat/chat_workflow.md:10), [danh mục API thiết kế](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/chat/chat_workflow.md:454), [kết quả tìm marker](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20-evidence/source-probes.json). Tuy nhiên, catalog ghi `runtime=undecided`, `status=documented`, `contract_adoption=not_started`; sitemap nói rõ Chat ngoài phạm vi hiện tại. [Trạng thái backend](C:/Users/ASUS/MyProjects/e-commerce-microservices/contracts/catalog/services.yaml:132), [phạm vi frontend](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/sitemap.md:8).

**Kết luận:** nếu mục tiêu là bao phủ mọi ý tưởng trong toàn bộ tài liệu backend, Chat là một mảng chưa có. Nếu đánh giá phạm vi release hiện tại dựa trên contract đã triển khai, **không tính Chat là chức năng frontend đã được giao nhưng bỏ sót**. Tài liệu Chat còn dùng cả dạng `/api/conversations/...` và `/api/v1/chat/rooms/...`; cần chốt contract trước khi tích hợp.

## 4. Ma trận các nhóm đã khảo sát

“Có” trong bảng nghĩa là đã tìm được triển khai và đường gọi tương ứng trong source, không chứng nhận E2E hay toàn bộ trường hợp lỗi.

| Nhóm backend | Operations Buyer/public | Phần giao diện đã có | Kết quả đối chiếu |
|---|---:|---|---|
| Auth | 14 | Đăng ký, xác minh/gửi lại OTP, đăng nhập/refresh/đăng xuất, quên/reset/đổi mật khẩu, đổi email OTP, danh sách/thu hồi phiên, xóa tài khoản | Chưa phát hiện thiếu chức năng cấp operation trong phạm vi đọc source |
| User | 9 | Hồ sơ, tùy chọn thông báo, tạo/sửa/xóa/đặt mặc định địa chỉ | F03: phạm vi nhập địa chỉ chưa đủ |
| Search v2 | 4 | Search/suggestion, cây danh mục, facet, lọc giá/còn hàng/khuyến mãi, sort và cursor | Chưa phát hiện thiếu luồng chính theo contract |
| Product Detail BFF | 1 | Gallery ảnh/video, category breadcrumb, thông số, chọn biến thể, giá, availability/degrade, tóm tắt review, thêm giỏ | Có; đã phân biệt `UNKNOWN` với hết hàng |
| Cart | 3 | Đọc giỏ, tăng/giảm delta, xóa một/nhiều dòng, báo đổi giá/giá chưa xác minh | Có |
| Checkout | 4 | Preview, chọn địa chỉ/voucher, submit, recovery/status, hết hạn/conflict | Có; F04 nằm ở cách cung cấp thao tác lưu của Promotion |
| Order | 8 | Danh sách/tab/tìm tên, chi tiết, hủy trước thanh toán, trả selected lines, refund case, retry/read payment attempt, poll operation | F01, F02, F05, F06 |
| Review | 10 | Public list/aggregate/filter, báo cáo; pending/written, tạo/sửa một lần, signed media upload, owner read/recovery | Có |
| Notification | 5 | Inbox, badge chưa đọc, đổi trạng thái đọc, ẩn, đọc tất cả, tải thêm | Có |
| Promotion customer | 4 | Save/claim qua khay checkout; suggestion/discovery được phục vụ bằng BFF voucher-options | F04; B01 là API độc lập còn thiếu |
| **Tổng** | **62** | **60 có tích hợp; 2 API thay thế có chủ đích** | **6 phát hiện frontend + B01/B02 phân loại riêng** |

Đối chiếu từng operation, adapter, vị trí dòng, tham số và phát hiện liên quan nằm ở [operation-inventory.csv](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20-evidence/operation-inventory.csv) và [bản JSON](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20-evidence/operation-inventory.json).

## 5. Những trường hợp không nên báo nhầm là thiếu

| Trường hợp | Kết luận và minh chứng |
|---|---|
| Frontend không gọi trực tiếp 2 API suggestion/discovery của Promotion | Chủ đích kiến trúc: checkout dùng token-owned `voucher-options`, không dựng context giá/category tại browser. [Promotion ADR-018](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/promotion/decisions/ADR-018-checkout-voucher-options-and-context-free-save.md:38) |
| Tên/mô tả marketing của voucher không được in nguyên văn | Có chủ đích dùng rule có cấu trúc để tránh thông tin marketing mâu thuẫn mức giảm/minimum. Đã có test cho trường hợp này, không ghi thành phát hiện thiếu chức năng. [Test hiện hành](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/checkout/__tests__/checkout.test.tsx:91) |
| Chưa có COD hoặc nhiều payment provider để lựa chọn | Release hiện tại dùng Stripe; không có contract Buyer tương ứng để coi là bỏ sót. [Checkout UI](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/checkout/checkout-page-content.tsx:163), [Payment contract](C:/Users/ASUS/MyProjects/e-commerce-microservices/contracts/http/payment/v1/openapi.yaml:8) |
| Không có nút xác nhận đã nhận hàng cho Buyer | Xác nhận giao hàng thuộc Admin; Buyer return chỉ mở sau khi mọi line được giao. [Order domain](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/order/domain.md:87), [API Admin](C:/Users/ASUS/MyProjects/e-commerce-microservices/contracts/http/order/v1/openapi.yaml:374) |
| Không có nhiều yêu cầu refund hoặc trả một phần số lượng cùng dòng | Backend quy định một lifetime request/order và full quantity cho từng dòng được chọn. [Return form](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/orders/return-request-content.tsx:51), [Return contract](C:/Users/ASUS/MyProjects/e-commerce-microservices/contracts/http/order/v1/openapi.yaml:891) |
| Thiếu lựa chọn cửa sổ thời hạn trả hàng | Release 1 không đặt cửa sổ thời gian trả hàng sau hoàn thành; không được suy diễn thêm giới hạn từ thời gian review. [Order domain](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/order/domain.md:87) |
| Không có checkbox chấp nhận degraded pricing ở checkout | Contract hiện hành quy định không có degraded stock/pricing; acknowledgement gửi Order luôn false. ADR cũ không phải yêu cầu UI còn hiệu lực. [CHK-BR-016](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/checkout/domain.md:78) |
| Chuông thông báo không realtime/WebSocket | Phase hiện tại dùng polling; hook đã poll 45 giây. [Notification hook](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/hooks/use-notifications.ts:12) |
| Chưa có link PDP từ review/order snapshot | Snapshot chưa có product slug; đây là thiếu dữ liệu tích hợp, không có endpoint lookup Buyer sẵn để chỉ sửa đường dẫn. [Review ADR-012](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/review/decisions/ADR-012-owner-surface-product-snapshot-and-review-list.md), [sitemap](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/sitemap.md:223) |
| Không có UI Buyer cho Payment reconciliation, inventory commands, webhook replay, suppression/ops hoặc Analytics | Thuộc Admin/internal workload, provider callback hoặc phạm vi ngoài release; không phải chức năng người mua bị thiếu. [Ranh giới ops](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/sitemap.md:197), [Product API là Admin](C:/Users/ASUS/MyProjects/e-commerce-microservices/contracts/http/product/v1/openapi.yaml:5) |

Không tự bổ sung wishlist, so sánh sản phẩm, loyalty, tracking carrier hoặc yêu cầu tính năng phổ biến của một sàn khác vào kết luận khi chưa có contract/nghiệp vụ hiện hành làm căn cứ.

## 6. Thứ tự xử lý và tiêu chí nghiệm thu đề xuất

1. **F01:** có thể đi từ lịch sử đơn → chi tiết → tiếp tục active attempt còn hợp lệ; không tạo thêm PaymentIntent. Khi attempt/deadline không còn hợp lệ, trang payment vẫn chặn như hiện tại.
2. **F03:** thêm và sửa được địa chỉ ngoài bộ mẫu; mã/tên địa giới nhất quán; chấp nhận các độ dài hợp lệ 200/500 và đếm ký tự theo backend. Kiểm tra cả địa chỉ cũ có mã không còn trong danh mục.
3. **F02:** chọn được một khoảng thời gian chứa đơn hơn 90 ngày tuổi; gửi đúng params và tìm được đơn đó trong môi trường có fixture. Filter trạng thái/số tiền giữ được khi chuyển tab/phân trang.
4. **F04:** có thể chỉ lưu một voucher `PUBLIC_SAVE` còn cho lưu khi đơn dưới minimum; giỏ và báo giá đang áp dụng không tự thay đổi. Áp dụng vẫn chỉ mở khi đủ điều kiện.
5. **F05:** sau khi trả selected lines, xem lại đúng tập con, số lượng và phân bổ tiền backend; tổng net khớp tổng hồ sơ.
6. **F06:** đơn hết hạn thể hiện lý do và ngày hủy tại chi tiết đơn; các mốc paid/completed/refunded chỉ hiện khi có dữ liệu.
7. **B01:** chốt API đọc ví độc lập trước khi làm trang `/vouchers`. **B02:** chỉ triển khai khi Chat được đưa vào phạm vi và có contract/runtime thống nhất.

## 7. Bộ minh chứng và cách kiểm tra lại

| Tệp | Nội dung |
|---|---|
| [README bằng chứng](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20-evidence/README.md) | Lệnh tái chạy và phạm vi |
| [reproduce.test.tsx](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20-evidence/reproduce.test.tsx) | 6 phép tái hiện độc lập F01–F06 |
| [reproduce-results.txt](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20-evidence/reproduce-results.txt) | Kết quả 6/6 phép quan sát đạt |
| [render-observations.json](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20-evidence/render-observations.json) | Text DOM, link/nút, trạng thái disabled, params thực tế của hook và danh mục địa chỉ mẫu |
| [existing-tests-results.txt](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20-evidence/existing-tests-results.txt) | Kết quả 126/126 test sẵn có, 8 file |
| [source-excerpts.md](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20-evidence/source-excerpts.md) | Trích nguyên văn nguồn kèm số dòng, để đọc lại dù working tree thay đổi |
| [collect.py](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20-evidence/collect.py) | Tạo inventory 62 operations, kiểm tra route/marker và hash nguồn |
| [manifest.json](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20-evidence/manifest.json) | HEAD, phạm vi, thống kê và hash nguồn |

Báo cáo và bộ minh chứng là sản phẩm của đợt khảo sát; **chưa áp dụng bản sửa chức năng**. Những kết luận “chưa phát hiện thiếu” là kết quả đối chiếu trong phạm vi nêu trên, không phải tuyên bố frontend không còn bất cứ lỗi nào.
