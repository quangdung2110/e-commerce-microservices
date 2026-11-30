# Review giao diện với backend local — 17/10/2026

## Kết luận

Desktop có nền tảng thị giác tốt: phong cách Terra nhất quán, hero có ảnh thật,
CTA và giá có phân cấp, bộ lọc và trang hỗ trợ hoạt động. Mobile chưa đủ thuận tiện
để xem là hoàn thiện: menu cố định chiếm quá nhiều màn hình, nút mua nằm sâu và bộ
lọc thuộc tính dài. Dữ liệu local hiện có nhiều fixture QA/placeholder; không đánh
đồng các vấn đề nội dung này với lỗi render hoặc ảnh bị HTTP lỗi.

## Runtime đã khởi động

- Khởi động lại container hiện hữu bằng `docker compose start`, theo nhóm hạ tầng
  rồi nghiệp vụ. Không rebuild backend, xóa volume, seed dữ liệu hoặc reset offset.
- **26 container running; 24 có health check đều healthy.** Gateway và Search không
  có Docker health check; API Search qua gateway trả 200.
- Auth, Gateway Auth, User, Product, Inventory, Promotion, Review, Search, Cart,
  Product Detail BFF, Order, Payment, Checkout và Notification đều chạy.
- Sáu connector Product/Inventory/Promotion/Review/Order/Payment và mọi task đều
  `RUNNING`. Không cần đăng ký lại hoặc đổi cấu hình CDC.
- Frontend chuyển từ `next dev` sang bản production đã build, chạy
  `node .next/standalone/server.js` tại `http://127.0.0.1:3000` với
  `PORT=3000`, `HOSTNAME=127.0.0.1`, `API_UPSTREAM=http://localhost:8088`.
  Đã copy `public` và `.next/static` vào standalone theo cấu trúc Next.
  Máy có 16 GB RAM; tránh dev watcher khi bật toàn bộ stack.
- Để các service và frontend chạy sau kiểm tra cho người dùng tiếp tục xem.

[Container cuối lượt](./storefront-live-review-evidence-2026-10-17/backend-containers-final.json),
[API và connector](./storefront-live-review-evidence-2026-10-17/backend-probes.json).

## Những việc đã kiểm tra trực tiếp

| Phạm vi | Kết quả |
|---|---|
| Trang chủ | Search trả 33 sản phẩm; categories trả 9 danh mục; hết banner lỗi do backend dừng |
| Responsive trang chủ | Light/dark tại CSS viewport 375, khoảng 768 và 1280px; không tràn ngang |
| Tìm kiếm/bộ lọc mobile | Mở Sheet, nhập Laptop, giá 10–30 triệu, sắp xếp tăng dần; URL đúng và Sheet đóng |
| Kết quả lọc | 4 laptop theo thứ tự 14.990.000 → 21.990.000 → 24.990.000 → 28.990.000₫ |
| Chi tiết sản phẩm | Laptop Nova Air 13 hiển thị giá, phân loại, trạng thái hàng, số lượng và nút thêm giỏ |
| Giỏ hàng | Đọc giỏ QA đã tồn tại: 1 sản phẩm, tạm tính 100.001₫; nút sang checkout khả dụng |
| Checkout | Tải địa chỉ, Preview, voucher, tổng 100.001₫ và nút đặt hàng khả dụng; chỉ xem, không Submit |
| Hỗ trợ | Điều hướng từ footer tới `/help` hoạt động trên runtime có backend |
| Console | Không ghi nhận error/warn ở lượt đọc cuối |

Các số đo viewport xác nhận bằng DOM; có bù scale 80% khi đặt override. `innerWidth`
có thể làm tròn ở mốc 768px, nên không dùng lượt đó để chứng nhận chính xác breakpoint.
Các kết luận mobile dựa trên 375px; desktop dựa trên 1280px.

Không thêm/xóa/chỉnh số lượng giỏ, lưu/claim/apply voucher, gửi đơn, thanh toán hay
hủy/hoàn tiền. Mở checkout tạo Preview tạm thời theo cơ chế sẵn có. Không thay phiên
đăng nhập đang có. Không chứng nhận Stripe webhook/payment E2E hoặc toàn bộ admin.

## Nhận xét và ưu tiên

### 1. Cao — menu mobile quá cao

Ở viewport 375×900, header sticky cao **369px**, khoảng 41% màn hình. Chín danh mục
cùng liên kết tất cả xuống nhiều dòng, có cả danh mục QA. Sản phẩm đầu tiên trên
trang chủ bắt đầu ở khoảng **1359px** tính từ đầu trang.

Đề xuất: dưới `lg`, dùng một nút Danh mục mở Sheet hoặc một hàng cuộn ngang; giữ
thanh tìm kiếm dễ tiếp cận. Thu gọn hero mobile để khách sớm nhìn thấy sản phẩm.
Nguồn: `components/layout/mega-menu.tsx`, `header.tsx`, `catalog/home-hero.tsx`.

### 2. Cao — dữ liệu trình diễn chưa tạo được sự tin cậy

**8/9 ảnh card sản phẩm trên trang chủ dùng URL placeholder**, ảnh còn lại là ảnh
fixture QA. Tên sản phẩm mới có nhiều tiền tố QA; mô tả Laptop Nova Air 13 chỉ là
“Sản phẩm mẫu cho môi trường phát triển”. Đây là dữ liệu thực từ backend local,
không phải bộ dữ liệu thương mại đã được biên tập.

Đề xuất: tách dữ liệu QA khỏi bộ catalog trình diễn, bổ sung ảnh thật theo từng SKU,
mô tả và thông số có ích. Không gắn ảnh stock vào SKU mà không xác nhận đúng sản phẩm.

### 3. Cao — nội dung voucher mâu thuẫn

Checkout hiển thị tên **“Giảm 10% đơn từ 200K”**, nhưng mô tả điều kiện là **giảm
15%, tối đa 50.000₫, đơn tối thiểu 100.000₫**. Có cả đoạn mô tả fixture bằng tiếng Anh.
Đây là lỗi nhất quán nội dung hiển thị; lượt này chưa kết luận thuật toán tính tiền
hay điều kiện eligibility của backend sai.

Đề xuất: đồng bộ tiêu đề/mô tả chương trình với dữ liệu giảm giá có cấu trúc và
biên tập lại voucher trình diễn. Làm trước khi demo hay đưa cho khách sử dụng.

### 4. Vừa — khay lọc vẫn quá nhiều lựa chọn

Ở trang tất cả sản phẩm, Sheet có **75 checkbox**, nội dung cuộn cao khoảng **4300px**.
Nút Áp dụng vẫn hiện trong vùng nhìn thấy (top khoảng 816px ở màn cao 900px): phần
ghim thao tác hoạt động đúng. Vấn đề còn lại là số lượng lựa chọn và cách nhóm.

Đề xuất: đóng/mở từng nhóm; đưa Thương hiệu lên trước Cấu hình; tìm nhanh trong nhóm
dài; hiển thị vài lựa chọn phổ biến và nút Xem thêm. Ưu tiên facet theo danh mục.

### 5. Vừa — thao tác mua nằm sâu trên mobile

Với dữ liệu đang có và viewport 375px, tọa độ từ đầu trang của các nút:

| Màn | Nút | Vị trí khoảng |
|---|---|---|
| Laptop Nova Air 13 | Thêm vào giỏ | 1421px |
| Giỏ có 1 sản phẩm | Thanh toán | 1360px |
| Checkout có 2 địa chỉ, 2 voucher, 1 sản phẩm | Đặt hàng và thanh toán | 2578px |

Đề xuất: thanh tổng tiền và CTA cố định cuối màn hình; voucher thu gọn theo nhu cầu.
Chỉnh lại lời hướng dẫn “báo giá”, “phiên bản hiện tại” thành ngôn ngữ người mua,
vẫn giữ rõ việc kiểm tra lại giá/tồn kho và không làm mất các guard nghiệp vụ.

## Bằng chứng

- [Số đo DOM](./storefront-live-review-evidence-2026-10-17/ui-metrics.json)
- [Trang chủ đầy đủ](./storefront-live-review-evidence-2026-10-17/home-full-live-dark.jpg)
- [Trang chủ mobile](./storefront-live-review-evidence-2026-10-17/home-375-light.jpg)
- [Bộ lọc có dữ liệu](./storefront-live-review-evidence-2026-10-17/filters-mobile-live-light.jpg)
- [Kết quả lọc Laptop](./storefront-live-review-evidence-2026-10-17/filtered-laptops-mobile-light.jpg)
- [Chi tiết sản phẩm](./storefront-live-review-evidence-2026-10-17/product-desktop-light.jpg)
- [Giỏ hàng](./storefront-live-review-evidence-2026-10-17/cart-desktop-light.jpg)
- [Checkout](./storefront-live-review-evidence-2026-10-17/checkout-desktop-light.jpg)

Không sửa source giao diện hoặc dữ liệu kinh doanh trong lượt review này. Báo cáo này
bổ sung kiểm tra có backend cho [lượt cải thiện UI](./storefront-ui-update-2026-10-17.md).
