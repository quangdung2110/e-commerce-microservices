# Sửa integer Promotion, badge sau PAID và Stripe dark mode

Ngày: **13/10/2026**. Đã sửa ba lỗi theo yêu cầu, áp dụng backend/frontend vào local. API số thập phân đã retest qua Gateway thật; Stripe Payment Element đã kiểm trên form Sandbox thật ở sáng/tối. Badge được xác minh bằng regression với hook Order/Cart và cache thật; **chưa chạy thêm một giao dịch PAID Sandbox sau sửa**.

## 1. Promotion: từ chối số thập phân trước persist

Nguyên nhân: Jackson mặc định cho phép chuyển JSON float thành `int`/`long` bằng cách cắt phần lẻ, trước khi domain validation nhận giá trị. Đặt `spring.jackson.deserialization.accept-float-as-int: false` trong [application.yml](../../java/services/promotion-service/src/main/resources/application.yml). Cấu hình dùng chung cho request DTO và `treeToValue` ở merge-patch, bao phủ tiền, basis points và quota; không tự làm tròn. Tham chiếu chính thức: [Jackson coercion](https://github.com/FasterXML/jackson-databind/wiki/Deserialization-Features).

Retest local trên campaign DRAFT riêng: fixed1.5, bps1234.9, cap20000.9, min-order100.9, claim2.9, redemption3.9, total-budget100000.9. **14 request tạo/PATCH đều trả400 INVALID_REQUEST**; payload integer hợp lệ vẫn201. Đọc lại: revision và definition giữ nguyên sau các request bị reject. [Raw API](./promotion-cart-payment-fix-evidence-2026-10-13/README.md).

[IntegerHttpContractIntegrationTest](../../java/services/promotion-service/src/test/java/com/platform/promotionservice/integration/IntegerHttpContractIntegrationTest.java): 7 biến thể voucher và 3 markdown; mỗi biến thể kiểm typed create bị từ chối, create integer đạt, PATCH bị từ chối, readback và ETag không đổi. Kết hợp 7 HTTP regression hiện có: **17 test đạt**, PostgreSQL/Redis riêng, không truncate hay flush dependency local nghiệp vụ.

## 2. Badge: làm mới giỏ khi có proof PAID

Nguyên nhân: header dùng cache account-scoped của `useCart`; payment complete/detail chỉ đọc Order và không làm mới cache giỏ. Header tồn tại qua chuyển route, nên mount/focus refetch không đủ để nhận paid cleanup.

[useOrder](../../frontend/src/hooks/use-orders.ts) gọi [usePaidOrderCartSync](../../frontend/src/hooks/use-paid-order-cart-sync.ts). Khi Order trả **PAID** và buyer đúng tài khoản hiện tại, hook đọc Cart từ backend vào cùng query key của header. Nếu SKU đã mua vẫn còn do consumer `order.paid` chưa hội tụ, đọc lại mỗi2 giây, tối đa15 lượt và không lên lịch thêm sau cửa sổ30 giây. Dừng khi SKU đã mua không còn, khi rời component hoặc đổi account. Kiểm account trước/sau request để response đến muộn không ghi vào cache account cũ.

Không xóa SKU hay đặt badge0 theo redirect Stripe. Giữ SKU ngoài đơn và lấy số lượng thực từ backend. Nếu read lỗi, giữ snapshot cũ và retry có giới hạn. Consumer bị treo lâu hơn cửa sổ này vẫn cần cơ chế refetch mount/focus hoặc điều tra backend; sửa frontend không bảo đảm backend cleanup luôn trong30 giây.

[Regression](../../frontend/src/hooks/__tests__/paid-order-cart-sync.test.tsx): PENDING không trigger cleanup; PAID cập nhật shared count; consumer lag; giữ SKU ngoài đơn; mở order đãPAID; read503/recover; đổi account và late response; giới hạn retry. Đã kiểm cùng Cart screen và Order review regression. **Chưa có E2E payment/webhook mới sau sửa**, nên CART11 giữ chứng nhận một phần trong checklist.

## 3. Payment Element: theme Stripe theo theme ứng dụng

[payment-content.tsx](../../frontend/src/components/orders/payment-content.tsx) dùng `resolvedTheme`, truyền `appearance.theme` night/stripe và màu nền/text/secondary/placeholder/primary/error rõ ràng. Theme thay đổi cập nhật options trên cùng Elements instance, giữ client secret và attempt; không remount bằng theme key. Cơ chế update đã đối chiếu source `@stripe/react-stripe-js` đang cài và [Stripe Appearance API](https://docs.stripe.com/elements/appearance-api).

Kiểm UI trên đơn QA **770012**,100000 VND, chưa nhập thẻ/chưa bấm thanh toán. Form thật tải đầy đủ card/expiry/CVC/country. Dark→light→dark: labels và placeholders đọc rõ, input đổi nền phù hợp; iframe name giữ nguyên `__privateStripeFrame2314`. Chuyển màu iframe có một khoảng cập nhật ngắn; ảnh bằng chứng được chụp sau khi màu đã hội tụ. Không chứng nhận toàn bộ a11y/viewport X10.

![Stripe tối sau sửa](./promotion-cart-payment-fix-evidence-2026-10-13/Stripe-dark-viewport.png)

[Ảnh form tối đầy đủ](./promotion-cart-payment-fix-evidence-2026-10-13/Stripe-dark.png), [ảnh sáng](./promotion-cart-payment-fix-evidence-2026-10-13/Stripe-light.png).

## 4. Validation và cleanup

- **25 test frontend đạt**: hook badge7, theme1, cùng regression Cart/Order17. [Kết quả JSON](./promotion-cart-payment-fix-evidence-2026-10-13/frontend-tests.json).
- **17 HTTP Promotion test đạt**: [integer10](./promotion-cart-payment-fix-evidence-2026-10-13/integer-http-tests.txt), [HTTP7](./promotion-cart-payment-fix-evidence-2026-10-13/http-regression-tests.txt).
- Typecheck, lint các file sửa và build frontend production đạt; Promotion image build đạt. Frontend và Promotion đã restart với source mới, Promotion healthy.
- Đơn770012 được Admin cancel trước thanh toán; backend xác nhận CANCELLED và khôngPAID. SKU riêng đã bỏ khỏi giỏ, Product disposable đã xóa; giữ campaign DRAFT integer để audit. Không phát sinh capture/refund mới. Container DB/Redis và network regression riêng đã dọn.

Lần Testcontainers đầu không chạy do Docker API không tương thích; rerun bằng cơ chế external dependencies của harness trên container riêng đạt. Vitest trong sandbox Windows gặp EPERM ở cache tạm; chạy với quyền cần thiết đạt. Đây là lỗi môi trường tooling, không phải regression sản phẩm.

Checkout vẫn có một lần gián đoạn khi mở quote QA (trace `0a0a014640217a0f3bbecaed71a1b970`), retry cùng báo giá thành công. Latency không thuộc ba sửa này. Các khoảng trống PROMO04 (empty campaign policy), PROMO13 (initial confirm timeout sau capture), và các nhánh a11y/viewport khác giữ nguyên.
