# E2E profile và tùy chọn thông báo — 11/10/2026

**Cập nhật 12/10/2026:** lỗi độ dài tên Unicode đã sửa cho cả họ và tên; retest UI, reload và DB đạt. Xem [báo cáo sửa lỗi và E2E hộp thông báo](./unicode-profile-fix-notification-e2e-report-2026-10-12.md). Nội dung dưới đây giữ nguyên kết quả lượt phát hiện lỗi.

Đã chọn phần **USER02 và các nhánh USER10** của [checklist](./e2e-test-checklist.md), sau khi đối chiếu các báo cáo Auth, Search/PDP, Cart, sổ địa chỉ và live-local đã có. Các thao tác được chạy trên trình duyệt tại `http://localhost:3000`, qua frontend production → Gateway → backend thật. **Phát hiện một lỗi validation P2 ở biên Unicode của tên.** Các nhánh lưu/reload, nullable, ngày tương lai và preferences đã chạy còn lại đạt.

## Môi trường và dữ liệu

- Thời gian thao tác chính: khoảng **23:43–23:49 ngày 11/10/2026, Asia/Bangkok**. Log backend dùng UTC.
- Account QA có sẵn: `dcf867b2-4be7-46a4-8adf-10722c5c7821`; email thử nghiệm `qa-e2e-auth-20261011-1791731891105@example.com`. Phiên được khôi phục sẵn trong trình duyệt.
- Ban đầu profile rỗng, gender `UNKNOWN`; preferences `email=true`, `in_app=true`, `marketing=false`.
- Frontend `frontend-step4`, User, Auth, Notification, Gateway và dependency đang chạy. User/Auth/Notification/Postgres/Kafka/Redis/Mailpit healthy khi kiểm tra.
- Không mock API, seed profile/preferences, sửa source nghiệp vụ hoặc thay cấu hình để đạt ca test. Chỉ đọc DB/log để đối chiếu kết quả thao tác UI.

## Kết quả theo nhánh đã chạy

| Nhánh | Thao tác và quan sát | Kết quả |
|---|---|---|
| USER02 — tên, khoảng trắng, display name | Nhập họ `  QA  `, tên `  Hồ Sơ E2E  `, chọn `Khác`, lưu; reload còn `QA` / `Hồ Sơ E2E`. Tên hiển thị do server trả về là `Hồ Sơ E2E QA`, field disabled. | Pass |
| USER02 — hoàn tác | Đổi tên thành `Không được lưu`, bấm Hoàn tác; trở về tên đã lưu, nút lưu disabled. | Pass |
| USER02 — ngày tương lai | Nhập ngày hoàn chỉnh `2100-01-01` bằng input date, bấm lưu; hiện “Ngày sinh không thể ở tương lai.” | Pass guard client |
| USER02 — ngày hợp lệ | Lưu `1994-06-20`; reload vẫn hiển thị đúng ngày. PATCH `474027ea-8c88-405f-91e8-8099b923587b` trả `200`. | Pass |
| USER02 — tên 101 ký tự ASCII | Nhập `A` lặp 101 lần, lưu; hiện “Tối đa 100 ký tự.” | Pass guard client |
| USER02 — tên đúng 100 Unicode code point | Nhập 99 ký tự `A` + `𠮷`, lưu; vẫn hiện lỗi quá 100 dù chỉ có 100 code point. | **Fail — P2** |
| USER02 — tên 100 ký tự ASCII | Nhập `A` lặp 100 lần, lưu và reload; giữ đủ tên. PATCH `81bf9208-744f-4c65-99e3-11eef497defa` trả `200`. | Pass |
| USER02 — xóa trường tùy chọn | Xóa họ/tên/ngày sinh, chọn không tiết lộ, lưu rồi reload; field rỗng, display name `Người dùng`, gender `UNKNOWN`. DB xác nhận cả ba field nullable là NULL. | Pass |
| USER10 — hoàn tác | Tắt email/in-app trong bản nháp rồi bấm Hoàn tác; trở về `true/true/false`, nút lưu disabled. | Pass |
| USER10 — tắt các kênh | Lưu `false/false/false`, reload vẫn giữ ba cờ. Notification projection đọc được cùng giá trị sau event User thật. | Pass nhánh persist/projection |
| USER10 — tổ hợp khác | Lưu `true/false/true`, reload vẫn giữ; User DB và Notification projection cùng `true/false/true`; language/currency vẫn `vi/VND`. | Pass nhánh persist/projection |
| USER10 — khôi phục | Lưu lại `true/true/false`, reload và đọc DB hai service; cùng giá trị ban đầu. | Pass |
| USER10 / NTF07 — critical email | Khi cả ba cờ đang false và projection đã hội tụ, mở Quên mật khẩu trên tab khác, gửi cho email QA. UI hiện Kiểm tra hộp thư; Notification có `PASSWORD_RESET`, lane critical, channel email, status SENT; Mailpit nhận đúng email. | Pass nhánh critical email |

Không kết luận toàn bộ USER02, USER10 hoặc NTF07 đã đạt chỉ từ các nhánh trên. Chưa chạy request tự sửa payload để kiểm field lạ, enum sai, server guard ngày tương lai; chưa kiểm tất cả tổ hợp preferences, transactional Order/Review milestone, critical in-app, bulk marketing hay các race/fault.

## Lỗi P2: frontend đếm độ dài tên khác contract/backend

**Cách tái hiện:** vào `/profile`, nhập field Tên bằng `"A".repeat(99) + "𠮷"`, bấm Lưu thay đổi. Chuỗi có **100 Unicode code point**, nhưng UI báo “Tối đa 100 ký tự.” và chặn lưu. Cùng thao tác với 100 ký tự ASCII lưu được. Dữ liệu biên Unicode bị chặn không thay thế tên đã lưu.

**Nguyên nhân đã xác minh:**

- [ProfileForm](../../frontend/src/components/profile/ProfileForm.tsx#L45) dùng `z.string().trim().max(100)` cho cả tên và họ.
- Zod đang cài trong `frontend/node_modules/zod/v4/core/checks.js`, dòng 331, kiểm `input.length`. JavaScript tính chuỗi theo đơn vị UTF-16; `𠮷` chiếm hai đơn vị, nên ca trên có `length=101`.
- [Backend normalizeName](../../go/services/user-service/internal/domain/entity/profile.go#L190) kiểm `len([]rune(trimmed))`, đếm Unicode code point, phù hợp giới hạn 100 của [contract](../../contracts/http/user/v1/openapi.yaml).
- Chạy trực tiếp Zod đang cài xác nhận: `codePoints=100`, `utf16Units=101`, `zodMax100=false`, trong khi `ascii100=true`. Xem [bằng chứng validator](./e2e-profile-preferences-evidence-2026-10-11/29-unicode-validator.json).

Đây là lỗi client từ chối một tên nằm trong giới hạn, ảnh hưởng ký tự Unicode ngoài BMP ở biên độ dài. Chưa gửi ca Unicode này trực tiếp vào API để chứng nhận acceptance của binary backend đang chạy; kết luận sự khác biệt backend dựa trên source validator và contract, kết luận lỗi UI dựa trên thao tác thực và thư viện Zod đang cài.

Hướng sửa: đếm code point của chuỗi đã trim bằng `[...value].length` cho cả `first_name`/`last_name`, thống nhất với validator backend. Nên giữ ca 100 ASCII, 101 ASCII và 100 code point chứa ký tự ngoài BMP khi retest. **Chưa sửa source trong lượt này.**

![Tên đúng 100 code point bị chặn](./e2e-profile-preferences-evidence-2026-10-11/unicode-name-rejected.png)

## Bằng chứng thông báo và trạng thái cuối

- Tắt các cờ: PUT `066ddd29-fb29-46fa-8839-d1dcf2074c79`, `200`; projection Notification `false/false/false`, version `1791737183516`, synced `2026-10-11T16:46:23.528357Z`. Đây là quan sát DB tại lúc chạy, được chép vào [observed states](./e2e-profile-preferences-evidence-2026-10-11/30-projection-observed-states.json).
- PASSWORD_RESET delivery `5765df80-d122-4759-9704-d89577f5dd12`, tạo `16:47:11.029413Z`; Mailpit message `A3Zi7eBsEfAjMr8hB2AiJW`, nhận `16:47:11.508Z`. Chỉ lưu metadata; không lưu reset token hoặc nội dung email.
- Tổ hợp khác: PUT `e0ad4445-342d-4836-8c14-49b12159c612`, `200`; projection `true/false/true`, version `1791737274113`. Thời điểm User updated và Notification synced chênh khoảng 18,7 ms trong lần quan sát này; không dùng một mẫu để chứng nhận SLO.
- Khôi phục: PUT `08d84386-b2f3-4ecf-9db8-de773f7caed2`, `200`; User và Notification trở về `true/true/false`.
- Profile đã trở lại NULL họ/tên/ngày sinh, `UNKNOWN`; không đổi password, email đăng nhập hoặc sổ địa chỉ. Một email reset QA đã được tạo trong Mailpit; không mở link hoặc thực hiện reset. Tab preferences được giữ để xem lại.

Các file chính:

- [Profile sau reload](./e2e-profile-preferences-evidence-2026-10-11/05-profile-reload-ready.txt), [ngày tương lai](./e2e-profile-preferences-evidence-2026-10-11/09-future-date-rejected.txt), [ngày hợp lệ sau reload](./e2e-profile-preferences-evidence-2026-10-11/11-valid-date-after-reload.txt).
- [Tên Unicode bị chặn](./e2e-profile-preferences-evidence-2026-10-11/13-name-100-unicode-rejected.txt), [100 ASCII đã lưu](./e2e-profile-preferences-evidence-2026-10-11/14-name-100-ascii-saved.txt), [nullable sau reload](./e2e-profile-preferences-evidence-2026-10-11/15-null-fields-after-reload.txt).
- [Preferences đều tắt sau reload](./e2e-profile-preferences-evidence-2026-10-11/18-preferences-all-disabled-reload.txt), [User DB mixed](./e2e-profile-preferences-evidence-2026-10-11/21-user-preferences-mixed-db.txt), [Notification DB mixed](./e2e-profile-preferences-evidence-2026-10-11/22-notification-preferences-mixed-db.txt).
- [Delivery critical](./e2e-profile-preferences-evidence-2026-10-11/23-critical-delivery-db.txt), [Mailpit metadata](./e2e-profile-preferences-evidence-2026-10-11/24-mailpit-reset-metadata.json), [log request đã lọc](./e2e-profile-preferences-evidence-2026-10-11/26-user-request-log.json).
- [User DB cuối](./e2e-profile-preferences-evidence-2026-10-11/27-final-user-db.txt), [Notification DB cuối](./e2e-profile-preferences-evidence-2026-10-11/28-final-notification-db.txt), [ảnh trạng thái cuối](./e2e-profile-preferences-evidence-2026-10-11/preferences-final-restored.png).

Lưu ý thao tác tự động: `fill()` của công cụ với input date có lần chỉ đổi giá trị hiển thị mà chưa làm React nhận thay đổi; những lần đó không được tính là ca ngày sinh. Đã dùng phím mũi tên trên ngày hoàn chỉnh, kiểm form dirty, rồi gửi/reload để lấy kết quả xác nhận ở bảng. Không quy hạn chế thao tác công cụ này thành lỗi ứng dụng.
