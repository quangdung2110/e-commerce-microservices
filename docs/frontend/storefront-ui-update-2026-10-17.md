# Cải thiện storefront — 17/10/2026

Lượt kiểm tra tiếp theo đã bật backend và ghi nhận các điểm UX còn lại tại
[review live 17/10/2026](./storefront-live-review-2026-10-17.md). Giới hạn backend dừng
bên dưới là trạng thái của lượt triển khai ban đầu, không phải trạng thái hiện tại.

## Phạm vi

Thực hiện ba hạng mục từ review giao diện: bộ lọc mobile, liên kết hỗ trợ/chính sách,
trang chủ có ảnh thật. Không thay đổi backend, database, contract hoặc logic giao dịch.
Giữ các thay đổi có sẵn trong workspace, gồm validation giá ở CatalogFilters.

## Thay đổi

- Search/category: dưới 1024px, bộ lọc thành nút mở Sheet bên phải (toàn chiều ngang
  trên mobile), kèm số bộ lọc và cách sắp xếp hiện tại. Từ 1024px giữ sidebar.
- Form trong Sheet có nhãn riêng, ID duy nhất, vùng thao tác sticky, nút đóng có tên
  tiếng Việt. Lỗi khoảng giá giữ bảng mở; áp dụng hợp lệ cập nhật URL và đóng bảng.
  Giữ các opaque facet token chưa tải được; giá trị `0` và `false` không bị bỏ mất.
- Xóa bộ lọc giữ từ khóa và route category, bỏ giá/facet/khuyến mãi/sort và đặt
  `in_stock=false` để xem tất cả. Counter không tính từ khóa, sort hoặc category cố định.
- `/help` và tám bài `/help/{about,contact,returns,warranty,shipping,terms,privacy,cookies}`:
  metadata riêng, prerender, điều hướng chủ đề, CTA đến các luồng thật. Slug lạ trả 404.
- Footer liên kết đến đúng trang. Bỏ các link Tuyển dụng/Tin tức không có nội dung;
  bỏ câu khẳng định đăng ký Bộ Công Thương vì repo không cung cấp căn cứ xác nhận.
- Trang chủ: hero hai cột với ảnh chụp công nghệ, CTA khám phá và link ưu đãi. Đưa sản
  phẩm mới lên trước danh mục, thêm lối vào trợ giúp. Hero độc lập API; các bộ sưu tập
  dùng Suspense/skeleton và xử lý lỗi/rỗng từng khu vực.
- Ảnh JPEG local 1400×933, khoảng 67 KiB; `next/image` preload, khai báo kích thước và
  sizes responsive. Nguồn/ghi công tại [asset README](../../frontend/public/images/README.md).
  Đây là ảnh lifestyle; ảnh các SKU vẫn lấy từ Search, không thay bằng ảnh minh họa.

## Căn cứ nội dung hỗ trợ

| Nội dung công bố | Nguồn đã đọc |
|---|---|
| Chỉ hủy khi `PENDING_PAYMENT` | `OrderCommandService.cancel`, `OrderQueryService.available_actions.can_cancel` |
| Chỉ trả khi `COMPLETED`, mọi line `DELIVERED`, chưa có refund case/quyền đã dùng | `OrderCommandService.requestReturn`, `OrderQueryService.available_actions.can_return` |
| Một yêu cầu trả hàng/đơn; chọn tập con các line nhưng đủ số lượng từng line | `OrderCommandService.scope`, CAS `buyer_return_locked_at`; `docs/order/workflows.md` WF-ORDER-007 |
| Hoàn tiền dựa trên net amount của selected lines; chờ kiểm tra hàng | `OrderCommandService.requestReturn`, `RefundSaga`; WF-ORDER-008 |
| Phí giao hàng hiện 0₫ | `NotificationComposer`: `shipping_fee_minor=0`; `docs/order/interfaces.md`, Checkout/Cart UI hiện hữu |
| Cookie phiên, email hint và theme local | Auth client, `useAuthStore.ts`, `next-themes` trong root layout |
| Tùy chọn thông báo, hồ sơ, địa chỉ và xóa tài khoản | User/Auth và các trang profile hiện hữu |

Không tìm thấy cấu hình hotline/email hỗ trợ chính thức hay thời hạn bảo hành chung.
`no-reply@ecommerce.local` là địa chỉ gửi kỹ thuật, không đưa lên làm kênh hỗ trợ.
Các trang liên hệ/bảo hành nói rõ thông tin chưa công bố; không tạo biểu mẫu giả nhận
tin nhắn, không tự đặt thời hạn bảo hành/đổi trả hoặc cam kết giao trong ngày.
Mốc 30 ngày của RefundSaga là thời gian chờ bằng chứng kho nội bộ, **không** phải
thời hạn người mua được trả hàng; không đưa mốc này vào chính sách khách hàng.

## Kiểm chứng

- TypeScript và production build: đạt; tám bài trợ giúp được dựng tĩnh.
- ESLint toàn frontend: 0 lỗi; 3 cảnh báo có sẵn ở `seed_search_data.mjs` và
  `profile/AddressForm.tsx`, không thuộc thay đổi này.
- Vitest liên quan: 26/26 đạt (`catalog-filters`, `catalog-page`, `storefront`).
  Bao gồm apply/close drawer, opaque token, giá 0, stock false, giá đảo ngược,
  xóa bộ lọc giữ từ khóa/category và ID nhãn duy nhất.
- Browser local: kiểm tra hero ảnh tải được, bộ lọc mobile mở/áp dụng/đóng và URL
  chứa đúng keyword/sort/price; điều hướng footer đến trang trả hàng.
- Trang chủ và bài trả hàng: đo đúng CSS viewport 375×800, 768×1024, 1280×800
  trong light/dark; không tràn ngang, ảnh hero tải thành công. Viewport override đã
  bù zoom 80% của IAB và xác nhận bằng `innerWidth`, không suy từ kích thước ảnh.
- Bảng lọc: focus nằm trong dialog khi mở; Escape đóng và trả focus về trigger.
  Khi đóng trên 375px, không có form lọc nào chiếm diện tích nội dung.
- HTTP trên bản production `:3001`: `/help` và cả 8 bài trả 200 với heading/title
  tương ứng; chủ đề lạ trả 404 (`dynamicParams=false`). Lưu kết quả trong
  [routes.json](./storefront-ui-evidence-2026-10-17/routes.json).
- [Ảnh và số đo](./storefront-ui-evidence-2026-10-17/visual-metrics.json):
  [trang chủ desktop](./storefront-ui-evidence-2026-10-17/home-desktop-dark.jpg),
  [bảng lọc mobile](./storefront-ui-evidence-2026-10-17/filters-mobile-open.jpg),
  [hướng dẫn trả hàng](./storefront-ui-evidence-2026-10-17/help-returns-1280-light.jpg).

Giới hạn: các backend nghiệp vụ đang dừng trong phiên kiểm tra (Docker chỉ có gateway),
vì vậy không coi lượt này là kiểm chứng live Search/Checkout/Order. Không thay đổi hay
seed dữ liệu backend để tạo bằng chứng. Các bài hướng dẫn không gọi API nên vẫn đọc
được trong trạng thái này.
