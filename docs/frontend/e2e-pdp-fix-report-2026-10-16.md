# Sửa và retest hai lỗi PDP — 16/10/2026

**F06-01 (P2) và F06-02 (P3) đã sửa, deploy local và retest đạt qua trình duyệt cùng backend thật.** Lỗi timeout Product **F17-08 / REV12** không nằm trong phạm vi sửa theo yêu cầu. Báo cáo này bổ sung cho [lượt E2E toàn bộ phần 6 ngày 15/10](./e2e-pdp-test-report-2026-10-15.md), không thay thế bằng chứng và giới hạn của lượt đó.

Thời gian retest cuối: **16/10/2026, khoảng 07:54–07:57 UTC+7**; timestamp trong [runtime.jsonl](./e2e-pdp-fix-evidence-2026-10-16/runtime.jsonl) là UTC. Môi trường: frontend production `:3000`, Gateway `:8088`, Product/BFF/Cart/Redis/PostgreSQL thật; không mock response cho các kết quả browser dưới đây.

## 1. F06-01 — Mất số lượng sau đăng nhập

**Nguyên nhân ở frontend:** đường quay lại sau login chỉ giữ SKU; trang PDP khởi tạo quantity bằng 1. Backend Cart nhận đúng delta 1 do giao diện gửi, nên không phải lỗi cộng số lượng của Cart.

**Bản sửa:** đưa cả SKU và quantity vào return URL; trang sản phẩm đọc quantity và phục hồi khi render. Quantity phải là số nguyên từ 1 đến 100; query thiếu hoặc không hợp lệ dùng 1. Việc login hoặc reload chỉ khôi phục lựa chọn; người mua vẫn bấm thêm giỏ để gửi lệnh. Khi chọn SKU khác, quantity về 1 như UX hiện hành.

Source chính: [AddToCartButton](../../frontend/src/components/product/add-to-cart-button.tsx), [ProductPage](../../frontend/src/app/(site)/products/[slug]/page.tsx), [ProductDetailPageContent](../../frontend/src/components/product/product-detail-page-content.tsx), [pdpQuantity](../../frontend/src/lib/product-detail.ts).

**Retest browser đạt:**

1. Từ phiên chưa đăng nhập, mở `qa-pdp6-20261015`, chọn **256GB / Bạc**, quantity **3**.
2. Link login chứa đúng SKU C và `quantity=3` trong `next`.
3. Login QA Buyer, quay lại PDP vẫn chọn **256GB / Bạc**, input **3**; GET Cart trước khi bấm thêm vẫn chỉ có dòng Voucher cũ, không tự ghi Cart.
4. Bấm **Thêm vào giỏ hàng** đúng một lần: Cart SKU C từ **0 → 3**, toast xác nhận 3; dòng Voucher vẫn quantity 1.
5. Reload PDP: input vẫn **3**. Kiểm tra Cart lần nữa vẫn SKU C quantity **3**, không thêm trùng.

[DOM trước login](./e2e-pdp-fix-evidence-2026-10-16/login-before-ui.txt), [DOM sau login](./e2e-pdp-fix-evidence-2026-10-16/login-return-ui.txt), [sau bấm thêm](./e2e-pdp-fix-evidence-2026-10-16/login-add-ui.txt), [sau reload](./e2e-pdp-fix-evidence-2026-10-16/login-reload-ui.txt). Assertion API nằm ở `cart-check`, `after-browser-add`, `login-assertions` trong runtime log.

![Giữ số lượng 3 sau đăng nhập](./e2e-pdp-fix-evidence-2026-10-16/login-return.png)

## 2. F06-02 — Cart in mã thuộc tính thay nhãn

**Nguyên nhân gồm contract/backend và frontend:** Product gRPC/Cart HTTP trước đây chỉ cung cấp map thuộc tính keyed by code; giao diện dùng key đó làm tên hiển thị. Backend không trả sai contract cũ, nhưng contract chưa có dữ liệu nhãn để frontend hiển thị thống nhất với catalog.

**Bản sửa backend:**

- Thêm field tương thích ngược `Sku.variant_name` số **13** trong Product gRPC. Product resolve tên attribute và label của SELECT option theo batch, tối đa hai truy vấn metadata cho mỗi batch; BOOLEAN hiển thị Có/Không, các scalar khác giữ giá trị văn bản, thứ tự theo attribute code.
- Product và Checkout dùng proto copy đồng bộ nguồn chuẩn; protobuf Go được sinh lại và cập nhật checksum.
- Cart lưu `variant_name` trong snapshot khi ghi. GET Cart CURRENT của SKU còn bán lấy nhãn catalog hiện tại trong response; DEGRADED hoặc SKU không còn bán giữ snapshot nhãn đã lưu. GET không ghi lại Redis và không gia hạn TTL.
- Thêm field HTTP tùy chọn `CartItem.variant_name`. Raw `variant_attributes`, SKU, giá và quantity giữ nguyên; đây là trường phục vụ hiển thị, không thay snapshot Checkout nội bộ.

**Bản sửa frontend:** ưu tiên `variant_name`; khi làm việc với Cart legacy hoặc provider cũ chưa có field thì hiển thị các value thuộc tính, không in code làm tên. Không hardcode bảng dịch dành riêng cho fixture.

**Retest browser/API đạt:**

1. Thêm fixture **QA PDP6 Price** qua API thật; Cart trả **QA Label sau: Một**, giá hiện tại **222223 VND**.
2. Đổi tên attribute `qa-pdp6-axis` thành **QA Label kiểm lại 16/10** qua admin API thật.
3. PDP API và giao diện cùng hiện axis **QA Label kiểm lại 16/10**.
4. GET Cart trả CURRENT, `variant_name` = **QA Label kiểm lại 16/10: Một**; reload Cart UI hiển thị đúng nhãn này. Raw map vẫn `qa-pdp6-axis: Một`; giá và số lượng không đổi do đổi nhãn.
5. Các dòng khác cũng hiện **Cấu hình / Màu sắc**, không hiện `cau-hinh` hoặc `mau-sac` làm tên thuộc tính.

[PDP sau đổi tên](./e2e-pdp-fix-evidence-2026-10-16/pdp-renamed-ui.txt), [Cart sau đổi tên](./e2e-pdp-fix-evidence-2026-10-16/cart-renamed-ui.txt), [ảnh Cart](./e2e-pdp-fix-evidence-2026-10-16/cart-renamed.png). Runtime labels: `label-before-rename`, `rename-attribute`, `pdp-renamed`, `cart-renamed`, `label-assertions`.

## 3. Contract và tài liệu đã đồng bộ

| Tài liệu | Thay đổi |
|---|---|
| [Product gRPC proto](../../contracts/grpc/ecommerce/product/v1/product_service.proto) và [README](../../contracts/grpc/ecommerce/product/v1/README.md) | `variant_name` field 13, quy tắc nhãn/giá trị, tương thích consumer cũ |
| [Cart OpenAPI](../../contracts/http/cart/v1/openapi.yaml) và [README](../../contracts/http/cart/v1/README.md) | Field tùy chọn, giới hạn độ dài và policy CURRENT/DEGRADED/legacy |
| [Product interfaces](../product/interfaces.md) | Dữ liệu nhãn gRPC |
| [Cart interfaces](../cart/interfaces.md), [workflows](../cart/workflows.md), [data](../cart/data.md) | Snapshot khi ghi, enrich khi đọc, GET không write/không gia hạn TTL |
| [Contracts changelog](../../contracts/CHANGELOG.md) | Ghi nhận thay đổi tương thích ngược ngày 16/10 |

## 4. Kiểm thử và build

| Kiểm tra | Kết quả |
|---|---|
| Full frontend suite | **395 test / 48 file đạt** |
| Full Product suite | **206 test đạt**, 0 failure/error/skipped |
| Full Cart Go suite | **Toàn bộ package đạt**, gồm mapping gRPC, HTTP wire, Redis roundtrip, refresh nhãn/current/degraded/unavailable và GET không write |
| TypeScript và ESLint phạm vi sửa | Đạt |
| Frontend production build | Đạt; đã đưa build vào `frontend-step4` và retest browser |
| Docker build Product + Cart | Đạt; runtime gRPC → Cart HTTP có field mới được kiểm tra thực tế |
| Proto lint/drift, Cart OpenAPI lint | Đạt; OpenAPI có 3 warning metadata, không có lỗi |
| Contract validation script | Đạt với giới hạn công cụ tùy chọn và schema `$id` nêu trong log; buf/Cart OpenAPI đã được chạy riêng |

Regression mới kiểm qua đúng boundary `ProductPage.searchParams`, không chỉ test hàm parser: anonymous → login URL → authenticated remount → manual delta 3 một lần. Có quantity 1/100, giá trị không hợp lệ và đổi SKU. Product kiểm batch SELECT/BOOLEAN/NUMBER, thiếu metadata và đổi tên trong DB; Cart kiểm legacy fallback và response khi dependency không sẵn sàng.

[Tóm tắt frontend](./e2e-pdp-fix-evidence-2026-10-16/frontend-tests.txt), [tóm tắt Product](./e2e-pdp-fix-evidence-2026-10-16/product-tests.txt), [OpenAPI lint](./e2e-pdp-fix-evidence-2026-10-16/openapi-lint.txt), [verification summary](./e2e-pdp-fix-evidence-2026-10-16/verification-summary.json).

Full Product suite ban đầu vướng cấu hình connection-age không được gRPC in-process hỗ trợ. Lần chạy cuối dùng cấu hình riêng ở test in-process hiện có trong workspace, không override policy kết nối toàn cục, và đạt đủ 206 test. Phần cấu hình test này được cập nhật đồng thời trong workspace; không tính là bản sửa nghiệp vụ F06.

## 5. Môi trường, cleanup và giới hạn

Khi tiếp tục công việc, phần lớn container local đã dừng với mã 255. Đã khởi động lại các container hiện có theo dependency; Kafka lần đầu gặp znode broker cũ, BFF lần đầu khởi động sớm hơn Product bị warm-up connection-refused. Sau khôi phục, các dịch vụ liên quan healthy và toàn bộ retest cuối ở trên đạt. Route Product từng trả 404 Gateway trong lúc service chưa sẵn sàng; không dùng lần đó làm kết luận Product không tồn tại. Chưa kết luận nguyên nhân sâu của việc cả stack dừng.

**Cleanup đã xác nhận qua API và UI:** trả attribute về **QA Label sau**; bỏ đúng hai dòng Cart QA thêm trong lượt này, khôi phục toàn bộ map SKU/quantity bằng baseline. Giỏ cuối còn dòng **QA Voucher Buyer 9, quantity 1** như trước test; [DOM sau cleanup](./e2e-pdp-fix-evidence-2026-10-16/cleanup-ui.txt), runtime `cleanup-assertions`. Không tạo order/payment hoặc thay đổi tồn kho. Build cũ được giữ trong `.tools/pdp-fix-frontend-backup-20261016` để có thể quay lại khi cần.

**Trạng thái checklist sau sửa:** PDP09 **Đạt sau sửa**; PDP10 **Đạt một phần** vì lỗi nhãn đã hết nhưng browser clock-skew chưa chạy. PDP05 vẫn một phần ở UI inventory flagfalse. PDP06/F17-08 vẫn có lỗi timeout lịch sử và không được chứng nhận đã sửa. Lượt này không chạy lại toàn bộ PDP01–10 hoặc fault toàn stack; nhánh degraded/unavailable mới được kiểm bằng regression backend/frontend, không coi là browser fault retest mới.
