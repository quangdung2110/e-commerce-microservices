# Sửa bộ lọc storefront — 17/10/2026

## Kết quả

- Nhóm lọc đóng/mở, mở nhóm đầu và nhóm đã chọn. Mỗi nhóm dài hiện 6 lựa chọn chưa chọn, cùng những lựa chọn đang chọn; có Xem thêm/Thu gọn và tìm tiếng Việt không phân biệt dấu/hoa thường. Danh sách mở thêm có vùng cuộn riêng.
- Ẩn nhóm chỉ có một lựa chọn nếu chưa chọn. Chip cho từng thuộc tính đã chọn có nút bỏ; token cũ không còn trong facet vẫn giữ được và có thể bỏ. Điều kiện không bị mất khi nhóm đóng, option ngoài preview hoặc tìm trong nhóm.
- Hai ô giá nằm cùng hàng; dùng ô tìm kiếm chung trên header thay ô từ khóa lặp lại. Form giữ từ khóa hiện tại khi áp dụng. Tình trạng hàng/khuyến mãi đặt trong nhóm tùy chọn. Footer Áp dụng/Xóa luôn ở ngoài vùng cuộn của form; nút không bị đẩy xuống cuối danh sách dài.
- Search chỉ quảng bá nhóm phù hợp với danh mục; trang Tất cả sản phẩm có Thương hiệu và Màu sắc. Laptop có RAM/Ổ cứng, Nhà thông minh có độ phân giải/dung lượng/công suất/ánh sáng/trạm sạc; không trộn tất cả vào Cấu hình.
- Public Search local còn 28 sản phẩm trình diễn, không có 5 fixture QA. Cây category không có category QA. Tổng số và phân trang được tính ở backend sau exclusions.

## Backend và dữ liệu

Quyết định đầy đủ: [Search ADR-028](../search/decisions/ADR-028-storefront-facet-discovery-policy.md). Policy là cấu hình Search trong `application.yml`, không thêm API/cột DB cho Product. Response schema và opaque token không đổi. File cấu hình được biên tập theo catalog; chưa có màn quản trị policy.

`frontend/scripts/catalog-specifications.mjs` tách dữ liệu từ cấu hình cũ một cách tường minh cho 28 slug seed. `prepare-catalog-filters.mjs` chuyển 84 SKU qua API admin/ETag. Chỉ đổi `variant_attributes` và thêm attribute/mapping tùy chọn; Product tự tăng revision/timestamp, phát event và Inventory/Search thực hiện hội tụ bình thường. Không có lệnh ghi Inventory, không sửa SKU ID/code, giá hoặc trạng thái. Lượt kiểm chứng đối chiếu cả base/selling price, kiểm tra trục biến thể đầy đủ và biến thể không trùng nhau. Bản tiêu chuẩn tai nghe Orion được biểu diễn bằng nhãn Tiêu chuẩn để mọi SKU của cùng Product có đủ trục; không tự thêm thông số kỹ thuật ngoài cấu hình seed.

Seed mới dùng cùng bộ chuyển đổi nên không tạo lại Cấu hình gộp khi khởi tạo catalog mới. Với môi trường cũ phải chạy script chuyển đổi. `cau-hinh` vẫn tồn tại dưới dạng mapping tùy chọn để hoàn nguyên dữ liệu. Đơn hàng trước đây giữ snapshot cũ; giỏ/PDP đọc metadata mới ở lần tải tiếp theo. Báo giá đang mở vẫn tuân thủ guard của Checkout và có thể cần tải lại.

QA được loại khỏi **discovery**, không xóa dữ liệu: giỏ QA đã có, chi tiết trực tiếp, admin, gRPC và lịch sử vẫn truy cập được theo quyền hiện có. Khi tạo fixture mới, thêm ID tường minh vào exclusions; không có bộ dò tên `QA` tự động.

## Chạy lại và hoàn nguyên

Từ `frontend/`, gateway/backend local đã chạy:

```powershell
node scripts/prepare-catalog-filters.mjs
node scripts/prepare-catalog-filters.mjs --apply
node scripts/prepare-catalog-filters.mjs --verify
node scripts/verify-storefront-filters.mjs
node --test scripts/catalog-specifications.test.mjs
```

Lệnh đầu chỉ đọc và in kế hoạch. Admin local theo seed có thể được ghi đè bằng `ADMIN_EMAIL`/`ADMIN_PASSWORD`; gateway bắt buộc localhost. Script preflight toàn bộ slug và phát hiện trùng biến thể trước khi đổi SKU; thao tác không transactional trên cả catalog, nên lỗi giữa chừng cần đọc snapshot và metadata hiện tại, sửa nguyên nhân rồi chạy lại. Chạy lại sau thành công có 0 SKU cần đổi.

Snapshot trước thay đổi: [catalog-before.json](./catalog-filter-fix-evidence-2026-10-17/catalog-before.json). Kiểm chứng: [catalog-verification.json](./catalog-filter-fix-evidence-2026-10-17/catalog-verification.json). Không có token/mật khẩu trong evidence.

Hoàn nguyên metadata bằng `node scripts/prepare-catalog-filters.mjs --restore`: lấy ETag hiện tại, giữ giá/status hiện tại, phục hồi `variant_attributes` của SKU trong snapshot. Script từ chối nếu metadata hiện tại khác cả bản trước và kết quả chuyển đổi dự kiến, để không ghi đè chỉnh sửa mới. Attribute/mapping mới được để lại ở trạng thái tùy chọn, không xóa; không ảnh hưởng PDP khi SKU không dùng. Trước khi restore, xác nhận snapshot đúng môi trường. Không dùng SQL ghi vào Product hoặc ES. Nếu cần quay lại chính sách facet cũ, rollout cấu hình/Search artifact cũ tương ứng; bỏ exclusions sẽ đưa fixture trở lại discovery. Không hoàn nguyên snapshot đơn hàng.

## Kiểm chứng

- Frontend: 402 kiểm thử đầy đủ đạt, sau đó thêm hồi quy tìm `den` khớp `Đen`; bộ kiểm thử bộ lọc hiện 7/7. TypeScript và production build đạt, ESLint không có lỗi (3 cảnh báo có sẵn ở seed_search_data và AddressForm).
- Backend Search: 263 unit tests đạt; 29 integration tests đạt trên ES/Kafka Testcontainers thực, gồm fixture exclusions trước phân trang/count/facet/suggestion và category policy. Docker Desktop cần `-Dapi.version=1.44` khi chạy Maven trên host này.
- Metadata: 28 Product/84 SKU qua đối chiếu giữ ID/code, base/selling price/status; mọi trục có giá trị và không còn `cau-hinh`. Chạy lại dry-run báo 0 thay đổi.
- API live: 28 Product đi qua 6 trang không trùng/thiếu; ghép RAM 16GB + ổ cứng 512GB trả 4 Product và từng SKU đại diện đều thỏa cả hai điều kiện. Nhà thông minh không có facet RAM/Ổ cứng/Cấu hình. [Bằng chứng API](./catalog-filter-fix-evidence-2026-10-17/public-api-verification.json).
- Kiểm tra browser: chọn dung lượng 32GB, đóng nhóm rồi Áp dụng vẫn còn đúng lựa chọn và trả Camera; bỏ chip rồi áp dụng trả lại kết quả trước. Số đo/screenshot trong thư mục evidence cùng tên. Không tạo đơn hàng hay thanh toán.
