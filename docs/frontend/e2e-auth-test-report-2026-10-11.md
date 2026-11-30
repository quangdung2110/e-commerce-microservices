# Báo cáo E2E Auth — 11/10/2026

Đã chạy thao tác thật trên trình duyệt tại `http://localhost:3000`, qua Gateway và backend local. Phần được chọn: đăng ký, xác minh email, đăng nhập, khôi phục và thu hồi phiên, return URL trong mục 3 của [checklist](./e2e-test-checklist.md). Kết quả: hành trình đăng ký → OTP → verify → login → profile hoạt động; phát hiện **một lỗi P1 về hiển thị validation (AUTH02)**. Các dòng có nhiều biến thể chỉ được đánh giá theo nhánh đã chạy dưới đây.

**Cập nhật sau yêu cầu sửa lỗi:** đã render `{body}` trong `FormMessage`, build/restart frontend và retest UI thành công: email sai, password ngắn/dài/lặp, confirm mismatch và password chứa email do server từ chối đều đã có message. Lỗi P1 phía dưới là kết quả trước sửa; xem [báo cáo sửa và test sổ địa chỉ](./e2e-address-test-report-2026-10-11.md) để đọc bằng chứng sau sửa.

## Môi trường và dữ liệu

- Frontend đang chạy trong `frontend-step4`; không rebuild frontend hoặc sửa mã nghiệp vụ trong lượt test này.
- Auth ban đầu đã dừng do không kết nối được Kafka khi khởi động trước đó. Khởi động lại `auth-service`, `user-service`, `notification-service`, `localstack`, `mailpit`; các dependency cần cho hành trình này healthy khi kiểm tra cuối lượt.
- Notification dùng SMTP Mailpit local; OTP được đọc trong Mailpit qua UI, không gửi email thật ra ngoài.
- Tạo tài khoản QA qua form đăng ký: `qa-e2e-auth-20261011-1791731891105@example.com`, ID `dcf867b2-4be7-46a4-8adf-10722c5c7821`. Không seed account/profile bằng SQL; SQL chỉ dùng đối chiếu sau thao tác UI.
- Trình duyệt ban đầu có phiên Admin sẵn. Đã đăng xuất phiên đó trước đăng nhập QA để tránh nhầm kết quả với account đang có. Không sửa dữ liệu Admin.
- Kết thúc: QA `ACTIVE`, không còn refresh record hợp lệ; tài khoản QA được giữ lại. Mật khẩu, OTP, cookie và token không được đưa vào báo cáo/evidence. Tab đăng ký được giữ ở trạng thái tái hiện lỗi; tab PDP từ lượt trước được giữ lại.

## Các nhánh đã chạy

| Checklist / nhánh | Kết quả thực tế | Đánh giá |
|---|---|---|
| AUTH01 — đăng ký mới, nhận OTP, verify, login | Register `202`; Mailpit nhận `REGISTRATION_VERIFICATION`; OTP đúng trả `204`; login `200`; profile đọc được đúng QA, role USER. DB cuối lượt có đúng 1 account cùng email, 1 profile và 1 preferences. | Pass nhánh thông thường; chưa chủ động trì hoãn bootstrap. |
| AUTH02 — bỏ trống, email sai, password ngắn | Form chặn submit, input có `aria-invalid=true`, nhưng thông báo lỗi dưới field trống. | **Fail phần thông báo field.** |
| AUTH02 — password 129 ký tự, lặp một ký tự, confirm không khớp | Client chặn đúng field; các paragraph dành cho lỗi không có chữ. | **Fail phần thông báo field.** |
| AUTH02 — password chứa phần định danh email | Server từ chối `400 VALIDATION_FAILED`, lỗi password “The password must not contain the email address.” UI có banner validation chung nhưng thông báo riêng field không hiển thị. | Server enforce ở nhánh đã chạy; **Fail phần thông báo field.** |
| AUTH02 — đăng ký trùng email QA | `409`; UI báo “Email này đã được đăng ký. Bạn có muốn đăng nhập không?”; vẫn chỉ một account cùng email. | Pass nhánh duplicate. |
| AUTH03 — OTP sai một lần | `422`; UI báo mã không đúng hoặc đã hết hạn, có mã tra cứu. | Pass nhánh OTP sai. |
| AUTH03 — OTP đúng, dùng lại sau verify | Đúng: `204`. Dùng lại: `409`, UI báo tài khoản ở trạng thái không thể thực hiện thao tác này. Profile/preferences cuối lượt vẫn mỗi loại một dòng. | Pass hai nhánh đã chạy; chưa test hết hạn, đủ 5 lần sai hoặc double click. |
| AUTH05 — ACTIVE, sai/đúng password | Sai một lần: `401`, “Email hoặc mật khẩu không đúng.” Đúng: `200`, vào profile QA. | Pass nhánh ACTIVE; chưa test PENDING/LOCKED/lockout. |
| AUTH08 — reload profile | Session restore qua refresh `200`; profile vẫn đúng QA, không bị đẩy về login sớm. | Pass reload; chưa test hai tab refresh đồng thời/expiry tự nhiên. |
| AUTH09 — logout hiện tại rồi login QA | Logout trả `204`; mở profile khi anonymous vào login; đăng nhập tiếp không hiện định danh account cũ. | Pass nhánh logout/định danh profile; chưa đánh giá toàn bộ cache cart/orders/inbox giữa hai Buyer. |
| AUTH10 — list sessions, revoke thiết bị hiện tại | UI có một session “Chrome trên Windows / Thiết bị này”; revoke `204`, tab thực hiện về login và báo đã đăng xuất thiết bị. | Pass nhánh current session; chưa test hai thiết bị độc lập/session account khác. |
| AUTH11 — logout-all, reload tab cũ | Delete toàn bộ sessions `204`; tab thực hiện về login; reload tab cũ không restore lại được, refresh `401`. | Pass nhánh hai tab cùng browser. |
| AUTH11 — tab cũ giữ access token, gọi tiếp API protected | Sau logout-all, tab cũ bấm “Bảo mật”; Gateway trả `401` cho `GET /api/v1/auth/sessions`, không chuyển tới upstream. UI về login và báo phiên đã bị thu hồi; refresh tiếp cũng `401`. | Pass nhánh access token cũ; chưa test browser/thiết bị độc lập. |
| AUTH18 — trang được bảo vệ và return URL | Anonymous mở `/profile` → `/login?next=%2Fprofile`; login xong về profile. `next=https://example.com` và `next=//example.com` đều về `/` cùng origin. | Pass các dạng URL đã chạy; chưa bao phủ mọi biến thể mã hóa URL. |

Lưu ý kết quả AUTH10: khi tab thứ hai đã refresh, nó có access token với `jti` khác. Sau revoke một session, tab đó vẫn đọc được preferences bằng access token đã cấp. Điều này phù hợp [WF-AUTH-004](../auth/workflows.md): revoke refresh session và denylist `jti` của request hiện tại; không phải marker toàn account. Logout-all đã được kiểm tra riêng với token đang giữ ở tab cũ và bị từ chối đúng. Không gộp hai cơ chế để kết luận sai về bảo mật.

## Lỗi P1: FormMessage không render nội dung lỗi

**Tái hiện:** mở `/register`, nhập email `sai-email`, password ngắn và confirmation khác, bấm “Tạo tài khoản”. Các ô chuyển viền đỏ; không có câu giải thích email sai, password chưa đủ dài hoặc confirmation không khớp.

**Expected:** hiển thị thông báo rõ ngay dưới từng field theo AUTH02. **Actual:** DOM có ba input `aria-invalid=true`, `aria-describedby` trỏ tới ID thông báo tương ứng, nhưng cả ba paragraph có `textContent=""`. Điều này cũng khiến công nghệ hỗ trợ không đọc được lý do lỗi từ phần message.

**Nguyên nhân đã đối chiếu source:** [FormMessage](../../frontend/src/components/ui/form.tsx#L145) lấy lỗi của React Hook Form và tính `body` tại dòng 150, nhưng return thẻ `<p ... />` tự đóng ở dòng 157–162, không chèn `{body}` làm children. Form đăng ký đã định nghĩa message và gọi `<FormMessage />`; dữ liệu validation có, bị mất tại bước render của component chung.

**Hướng sửa:** render `{body}` bên trong paragraph của `FormMessage`, rồi kiểm tra lại các nhánh validation trên đăng ký/login và những form khác dùng component chung. Chưa sửa mã trong lượt này vì phạm vi yêu cầu là chạy test và báo nguyên nhân. Không suy rằng mọi form khác đã được E2E kiểm tra chỉ từ việc dùng chung component.

![Các ô có viền đỏ nhưng không có thông báo lỗi](./e2e-auth-evidence-2026-10-11/field-errors-missing.png)

## Bằng chứng và đối chiếu backend

- [DOM field errors](./e2e-auth-evidence-2026-10-11/field-errors-dom.json), [các ca password client](./e2e-auth-evidence-2026-10-11/client-validation-cases.json).
- [Profile QA trên UI](./e2e-auth-evidence-2026-10-11/qa-profile-dom.txt), [trạng thái account/refresh](./e2e-auth-evidence-2026-10-11/account-state.txt), [số dòng bootstrap](./e2e-auth-evidence-2026-10-11/bootstrap-state.txt).
- [Auth request/status đã lọc](./e2e-auth-evidence-2026-10-11/auth-requests.json), [log OTP delivery](./e2e-auth-evidence-2026-10-11/notification-delivery.txt).
- [Gateway chặn token cũ](./e2e-auth-evidence-2026-10-11/gateway-revocation.txt), [UI thu hồi phiên](./e2e-auth-evidence-2026-10-11/logout-all-live-token-dom.txt), [ảnh thu hồi phiên](./e2e-auth-evidence-2026-10-11/logout-all-live-token.png), [đăng ký duplicate](./e2e-auth-evidence-2026-10-11/duplicate-email-dom.txt).

Request ID chính: register `621aa6bb-b564-460d-bb72-67edd7834002`; OTP sai `27527627-8ff0-48c0-8ebf-52d1c7ceec59`; verify đúng `c9edba76-911e-406d-8613-a9c2f90591d9`; OTP replay `f4948b7c-7755-4839-ad99-fa782243a3ac`; login sai `7e02493d-8fff-4f38-9a39-38a52013f0ea`; login đúng đầu tiên `0ea047bd-4995-49be-912d-c7667c1c053b`; duplicate `91b931ba-4ca8-4eaa-b873-a2712c5e54dc`.

Không thực hiện AUTH04, AUTH06–07, AUTH12–17 trong lượt này. Chưa đổi password/email, reset hay xóa tài khoản; không cố tình khóa account và không fault-inject service. Đây là báo cáo các nhánh thực sự đã chạy, không phải chứng nhận pass toàn bộ nhóm Auth.
