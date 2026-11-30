# Sửa FormMessage và E2E sổ địa chỉ — 11/10/2026

Đã sửa lỗi validation được phát hiện trong [lượt Auth](./e2e-auth-test-report-2026-10-11.md), build/restart frontend local và retest trên trình duyệt. Sau đó chạy phần **sổ địa chỉ** của [checklist](./e2e-test-checklist.md): các nhánh thêm/sửa/đổi mặc định và validation thuộc USER03–05. **Các nhánh đã chạy đạt; chưa phát hiện lỗi nghiệp vụ mới trong phạm vi này.**

## Bản sửa và kiểm chứng

[FormMessage](../../frontend/src/components/ui/form.tsx#L157) trước đây tạo paragraph tự đóng, bỏ mất `body` đã tính từ error hoặc children. Đổi thành `<p ...>{body}</p>` để hiển thị lỗi và cung cấp nội dung cho `aria-describedby` của field. Không thay đổi validation hay cách gửi API.

- Lint riêng `src/components/ui/form.tsx`: pass.
- Production build `npm run build` trong `frontend-step4`: pass, build ID `gHVG_jGujvLpQUC9Kcj0T`; đã restart container để UI dùng bản mới.
- `npm run typecheck`: pass sau khi dọn generated cache `.next/dev/types`. Lần đầu bị lỗi cú pháp tại `routes.d.ts` và `validator.ts` cũ; `routes.d.ts` có đoạn dư sau closing brace. Chỉ xoá thư mục type sinh tự động đã xác minh nằm trong workspace, không sửa source/tsconfig để bỏ kiểm tra.
- Retest đúng ca trước sửa: email `sai-email`, password ngắn và confirm khác → hiện “Email chưa đúng định dạng.”, “Mật khẩu cần ít nhất 12 ký tự.”, “Hai mật khẩu chưa khớp nhau.”
- Password 129 ký tự và 12 ký tự giống nhau → hiện đúng lỗi tối đa 128 ký tự và không được lặp một ký tự duy nhất.
- Login thiếu password → hiện “Vui lòng nhập mật khẩu.”
- Password chứa email → backend vẫn từ chối `400 VALIDATION_FAILED`; dưới password đã hiện “The password must not contain the email address.” Request ID `e052bfd3-a6fb-4e8c-a86e-c511f501edbf`.

![Validation sau sửa](./e2e-address-evidence-2026-10-11/form-message-fixed.png)

## Dữ liệu và các ca sổ địa chỉ đã chạy

Thao tác UI tại `http://localhost:3000/profile/addresses` → Next rewrite → Gateway → User thật, dùng account QA từ lượt Auth: `dcf867b2-4be7-46a4-8adf-10722c5c7821`. Người nhận, số điện thoại và address line là dữ liệu thử nghiệm. Ban đầu UI xác nhận sổ địa chỉ rỗng.

| Nhánh | Thao tác và kết quả | Đánh giá |
|---|---|---|
| Validation bắt buộc | Bấm thêm khi form trống: hiện lỗi rõ cho người nhận, phone, tỉnh, quận, phường, address line; không lưu địa chỉ. | Pass |
| Validation phone | Điền các field còn lại hợp lệ nhưng phone `123`: bị chặn với lỗi ví dụ số hợp lệ. | Pass |
| USER03 — tạo địa chỉ đầu | Tạo A qua UI, API `201`; A tự có badge Mặc định. Reload vẫn có A/default. | Pass nhánh create-first |
| USER04 — nhiều địa chỉ/phone | Tạo B bằng E.164, API `201`; A vẫn default, B không default. Phone nội địa của A được lưu dưới dạng quốc tế. | Pass nhánh create/format |
| USER05 — chặn xoá default trên UI | Khi có A+B, nút xoá A bị disabled và có hướng dẫn đặt địa chỉ khác làm mặc định. Không gửi DELETE. | Pass guard UI |
| USER05 — đổi default A → B | Bấm Đặt mặc định ở B: API `200`, B lên trước và có badge Mặc định; A mất badge. Reload vẫn giữ B/default; nút xoá B bị disabled. DB có đúng một default. | Pass nhánh set-default |
| USER04 — sửa recipient/phone/địa giới | Sửa A thành `QA Address A edited`, phone có khoảng trắng, address line mới; đổi HCM sang Hà Nội. Tỉnh mới làm quận/phường cũ bị reset. | Pass |
| Validation địa giới khi sửa | Sau đổi tỉnh, bấm Lưu trước khi chọn quận/phường: bị chặn và hiện hai message bắt buộc. | Pass |
| USER04 — persist sau sửa | Chọn Hoàn Kiếm/Đồng Xuân, lưu API `200`, reload. UI và DB đều có tên/address line/codes mới, phone `+84900000003`; B vẫn default. | Pass nhánh edit/reload |

DB cuối lượt: **2 address, 1 default**. B: `f3ac45f4-1871-47c1-be5f-f6682ae498ad`, mã `01/001/00001`, default=true. A đã sửa: `da3b3a27-4ef2-4848-8c20-2e3bbaafede6`, mã `01/002/00040`, default=false. UI sau reload khớp DB, không còn địa giới cũ của A.

Các request nghiệp vụ: POST A `cbf531f8-4802-49a1-9a83-e0904e3ef6de` (`201`), POST B `d262d7c0-4cfa-4d36-8dea-681912074338` (`201`), set-default B `0e5f1217-0e11-474b-ba47-957982c8d181` (`200`), PUT A `56ab2da1-f6ec-454e-8fcf-ecb2d6b0d497` (`200`).

## Phạm vi chưa chạy và trạng thái cuối

Chưa chạy nhánh xoá địa chỉ cuối/tạo lại của USER03; chưa gửi DELETE để kiểm server `409` hoặc xoá A của USER05. Chưa kiểm checkout/snapshot đơn cũ, hai tab concurrency, giới hạn 50, ownership chéo account hoặc Redis fault. Không kết luận toàn bộ USER03–05 đã pass chỉ từ các nhánh trên.

Giữ hai địa chỉ thử nghiệm và phiên QA để có thể xem lại kết quả. Tab sổ địa chỉ và tab PDP từ lượt trước được giữ; không tạo đơn/thanh toán hoặc thay đổi dữ liệu account khác. Bản sửa nghiệp vụ duy nhất trong lượt này là `frontend/src/components/ui/form.tsx`.

## Bằng chứng

- [Ảnh validation sau sửa](./e2e-address-evidence-2026-10-11/form-message-fixed.png), [DOM message](./e2e-address-evidence-2026-10-11/form-message-fixed-dom.txt), [password dài/lặp](./e2e-address-evidence-2026-10-11/password-retest.json), [password policy từ server](./e2e-address-evidence-2026-10-11/server-password-policy-fixed-dom.txt).
- [Sổ địa chỉ ban đầu rỗng](./e2e-address-evidence-2026-10-11/empty-address-book-dom.txt), [validation trống](./e2e-address-evidence-2026-10-11/address-validation-dom.txt), [phone sai](./e2e-address-evidence-2026-10-11/invalid-phone-dom.txt).
- [A mặc định sau reload](./e2e-address-evidence-2026-10-11/first-address-default-dom.txt), [A+B](./e2e-address-evidence-2026-10-11/two-addresses-default-a-dom.txt), [B mặc định sau reload](./e2e-address-evidence-2026-10-11/default-b-after-reload-dom.txt).
- [Đổi tỉnh reset địa giới](./e2e-address-evidence-2026-10-11/province-change-clears-descendants-dom.txt), [chặn lưu thiếu địa giới](./e2e-address-evidence-2026-10-11/edit-missing-district-ward-dom.txt), [A đã sửa sau reload](./e2e-address-evidence-2026-10-11/edited-address-after-reload-dom.txt).
- [Ảnh sổ địa chỉ sau test](./e2e-address-evidence-2026-10-11/address-book-tested.png), [log API User đã lọc](./e2e-address-evidence-2026-10-11/user-address-requests.json), [DB cuối lượt](./e2e-address-evidence-2026-10-11/address-db-state.txt).
