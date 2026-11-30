# Cải thiện storefront sau review có backend — 17/10/2026

Phạm vi theo yêu cầu: xử lý các phát hiện trong [live review](./storefront-live-review-2026-10-17.md), **giữ nguyên bộ lọc dài**. Không thay đổi API contract, migration, logic tính tiền, SKU, tồn kho hoặc vòng đời đơn hàng.

## Nguyên nhân và cách sửa

| Vấn đề | Nguồn gốc | Thay đổi |
|---|---|---|
| Header mobile chiếm khoảng 369px | Frontend: danh mục dùng flex-wrap, tất cả liên kết xuống nhiều hàng | Dưới 1024px dùng nút Danh mục mở Sheet có focus trap, đóng bằng Escape và đóng khi chọn liên kết; vẫn có đường tắt Tất cả sản phẩm. Desktop giữ điều hướng trực tiếp. |
| Sản phẩm xuất hiện muộn trên trang chủ | Frontend: header cao và hero mobile lớn | Rút gọn tiêu đề, khoảng cách và tỷ lệ hero mobile; giữ ảnh và nguồn ảnh. |
| Placeholder ảnh, mô tả mẫu, tên QA ở vị trí nổi bật | Dữ liệu backend local: bộ seed trình diễn dùng chung với fixture QA; frontend lấy danh sách mới nhất trực tiếp | Manifest biên tập trang chủ và danh mục điều hướng. Bổ sung 8 ảnh SVG minh họa tự tạo cùng mô tả tiếng Việt qua Product API và MinIO; ghi rõ là minh họa cho sản phẩm trình diễn. |
| Tên voucher nói 10%/200K, điều kiện thực tế 15%/100K | Metadata tự do `name`/`description` độc lập với `discount_rule` và `min_order_amount`; frontend trước đây hiển thị đồng thời | Tiêu đề buyer được dựng từ quy tắc có cấu trúc; mã voucher là định danh. Điều kiện tối thiểu và mức giảm dự kiến vẫn từ API. Không dùng tên/mô tả tự do làm lời hứa giảm giá trong khay checkout. |
| Nút mua/thanh toán nằm sâu | Frontend: CTA nằm cuối luồng nội dung | Một `MobileActionDock` cố định dưới màn hình mobile/tablet, hiện giá và CTA. Desktop vẫn trong panel. Có safe-area và phần đệm theo chiều cao thực để không che footer. |
| Copy kỹ thuật ở bước mua | Frontend | Rút gọn hướng dẫn, giữ rõ báo giá có hạn/chưa giữ hàng, phí vận chuyển hiện tại 0₫, trạng thái cần kiểm tra và lỗi có thể phục hồi. |

Không có bằng chứng trong lượt này rằng thuật toán giảm giá backend sai. Tổng thanh toán tiếp tục lấy từ Checkout Preview; khi áp dụng voucher phải nhận Preview mới. Các guard hết hạn, pending, kết quả chưa rõ, retry/idempotency và giá stale vẫn được giữ.

## Ranh giới dữ liệu trình diễn

`frontend/src/content/storefront-collection.json` chọn 8 sản phẩm và 8 danh mục gốc cho **trang chủ/điều hướng**, không lọc kết quả Search chuẩn, tổng số, facet hay URL trực tiếp. Fixture QA và giao dịch cũ vẫn còn để kiểm thử và tra cứu. Vì vậy trang Tất cả sản phẩm hoặc giỏ QA có thể vẫn chứa tên QA; đây không phải giải pháp tách môi trường production.

Trang chủ biên tập từ tối đa 100 kết quả mới nhất ở mỗi section, phù hợp bộ local hiện tại 33 sản phẩm. Khi catalog lớn hơn cần endpoint bộ sưu tập/merchandising hoặc truy vấn theo danh sách ID; không tăng số rồi bỏ qua giới hạn phân trang một cách ngầm định. Sản phẩm chưa trả về được bỏ qua, không tạo giá hay tồn kho giả.

8 ảnh mới là **minh họa**, không phải ảnh chụp SKU thật. Badge và gallery hiển thị nhãn minh họa. Các thương hiệu trong seed là dữ liệu trình diễn; trước triển khai thương mại cần thay bằng ảnh, thông số và chính sách đã được chủ cửa hàng xác nhận.

## Chuẩn bị hoặc chạy lại nội dung local

Tại `frontend/`:

```powershell
node scripts/prepare-storefront-showcase.mjs
node scripts/prepare-storefront-showcase.mjs --apply
```

Lệnh đầu chỉ tạo asset SVG và in kế hoạch. `--apply` giới hạn gateway localhost, yêu cầu catalog seed có sẵn, dùng admin local (có thể truyền `ADMIN_EMAIL`/`ADMIN_PASSWORD`) và MinIO local đang chạy. Không dùng cho production. Không ghi token hoặc thông tin đăng nhập vào evidence.

Script cập nhật mô tả Product bằng API admin với ETag mới và thêm product-level media namespace `showcase-v1/`, sort_order 0. Không xóa media cũ, không sửa SKU/giá/stock. Search nhận thay đổi qua CDC; PDP dùng dữ liệu Product. Lần chạy đầu thêm 8 media, lần chạy lại thêm 0 media.

Product tự tính `thumbnail_storage_key` hiệu lực của SKU từ media Product khi SKU chưa có ảnh riêng. Trường trả về này thay đổi sang ảnh minh họa; đối chiếu [kết quả kiểm chứng](./storefront-ux-fix-evidence-2026-10-17/catalog-verification.json) cho thấy SKU ID/code, giá, trạng thái, phân loại, media riêng và timestamp SKU đều giữ nguyên.

- [Snapshot trước cập nhật](./storefront-ux-fix-evidence-2026-10-17/catalog-before.json)
- [Journal media đã thêm](./storefront-ux-fix-evidence-2026-10-17/catalog-changes.json)

Nếu cần hoàn nguyên nội dung, đọc snapshot, lấy ETag **hiện tại**, cập nhật lại các trường metadata của từng Product qua API, rồi xóa đúng media ID trong journal qua API với ETag mới. Không khôi phục nguyên snapshot trực tiếp vào DB và không tái sử dụng ETag cũ. Giữ object MinIO nếu còn tham chiếu; kiểm tra CDC sau thay đổi. Manifest frontend có thể chỉnh riêng mà không xóa fixture.

## Kiểm chứng

- TypeScript và production build thành công.
- Vitest: **400/400**, 49 file; bao gồm hồi quy tên voucher mâu thuẫn, giá authoritative, các nhánh lỗi cart/checkout và luồng thêm giỏ.
- ESLint: 0 lỗi; 3 cảnh báo có sẵn ở seed_search_data và AddressForm.
- Backend local: 26 container chạy, 24 container có healthcheck đều healthy.
- Kiểm tra browser và số đo sau chỉnh được ghi trong thư mục evidence cùng tên; không submit đơn hàng hoặc thanh toán trong lượt kiểm tra giao diện.

### Kết quả browser

- Viewport 375px: header khoảng **169px**, so với khoảng 369px ở review trước. Card sản phẩm đầu tiên trên trang chủ ở khoảng 956px, trước khoảng 1359px (số đo phụ thuộc viewport/font).
- Không tràn ngang ở 375px, 768px và 1280px. Dock cố định ở mobile/tablet, trở lại trong panel ở desktop. Cuộn đến cuối trang vẫn đọc và chạm được liên kết footer.
- Menu mở được, Escape đóng và trả focus về nút Danh mục; chọn Nhà thông minh đóng Sheet và mở đúng trang danh mục.
- 8 ảnh bộ sưu tập tải được qua Search/MinIO. Laptop hết hàng khóa CTA; Camera còn hàng bật CTA. Không đổi giỏ để kiểm tra ảnh và không submit thanh toán.
- Voucher `GIAM10` hiển thị **Giảm 15%, tối đa 50.000₫**, đơn tối thiểu **100.000₫**, đúng rule API. Mã chương trình được giữ nguyên; điều kiện eligibility vẫn do backend quyết định.
- Light/dark mode đã xem trực tiếp. Khi rời màn mua hàng, dock và phần đệm được gỡ.

Bằng chứng: [số đo](./storefront-ux-fix-evidence-2026-10-17/ui-metrics.json), [trang chủ desktop](./storefront-ux-fix-evidence-2026-10-17/home-desktop-light.jpg), [menu mobile](./storefront-ux-fix-evidence-2026-10-17/menu-mobile-light.jpg), [sản phẩm mobile](./storefront-ux-fix-evidence-2026-10-17/product-mobile-dark.jpg), [giỏ mobile](./storefront-ux-fix-evidence-2026-10-17/cart-mobile-light.jpg), [checkout mobile](./storefront-ux-fix-evidence-2026-10-17/checkout-mobile-light.jpg), [voucher](./storefront-ux-fix-evidence-2026-10-17/checkout-voucher-desktop-light.jpg).

Khi chạy standalone ngoài Docker, đặt `API_UPSTREAM=http://localhost:8088` **cả lúc build lẫn lúc chạy**. Next đóng gói rewrite trong build; chỉ đặt khi chạy không thay được rewrite đã trỏ vào hostname Docker `api-gateway`. Đây là cấu hình môi trường frontend, không phải backend ngừng hoạt động.
