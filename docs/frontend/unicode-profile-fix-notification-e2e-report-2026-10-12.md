# Sửa tên Unicode và E2E hộp thông báo — 12/10/2026

**Cập nhật sau lượt báo cáo này:** lỗi P2 bộ lọc Chưa đọc bên dưới đã được sửa và retest đạt. Xem [bản sửa cache và bằng chứng retest](./notification-filter-fix-report-2026-10-12.md). Các quan sát Fail bên dưới là bằng chứng trước khi sửa.

**Đã sửa lỗi Unicode P2 và retest đạt trên frontend/backend thật.** Sau đó chọn phần chưa chạy chi tiết **NTF04 và nhánh badge NTF05** của [checklist](./e2e-test-checklist.md). Phát hiện **một lỗi UI P2 mới**: đánh dấu từng thông báo đã đọc không loại dòng đó khỏi danh sách đang lọc Chưa đọc. Backend vẫn lưu đúng và badge cập nhật đúng.

Thao tác UI chính chạy từ **23:56 ngày 11/10 đến 00:00 ngày 12/10/2026, Asia/Bangkok**. Bằng chứng nằm trong thư mục [e2e-notifications-evidence-2026-10-11](./e2e-notifications-evidence-2026-10-11/observations.json), đặt tên theo ngày bắt đầu; log backend dùng UTC.

## Bản sửa Unicode

[ProfileForm](../../frontend/src/components/profile/ProfileForm.tsx#L44) dùng chung `nameSchema` cho `first_name` và `last_name`: trim rồi kiểm `[...value].length <= 100`. Cách đếm này khớp `len([]rune(trimmed))` của backend; không đếm ký tự ngoài BMP thành hai đơn vị UTF-16. Ô trống tiếp tục được `buildPatch` chuyển thành null.

- Lint riêng `src/components/profile/ProfileForm.tsx`: đạt.
- Production `npm run build`: đạt, gồm kiểm TypeScript và prerender.
- `npm run typecheck`: đạt; `git diff --check` của file thay đổi đạt.
- Restart riêng `frontend-step4`; build đang phục vụ là `1iGRsESr6lTUpssHzrKO2`. Đã reload trình duyệt trước retest.

Retest dùng account QA `dcf867b2-4be7-46a4-8adf-10722c5c7821`:

| Ca | Kết quả |
|---|---|
| Họ 99 chữ B + `𠮷`, tên 99 chữ A + `𠮷`, cả hai có khoảng trắng đầu/cuối | Lưu được, trim đúng; PATCH `947b468b-280b-4897-8f40-af6a9044ac35` trả 200. Reload giữ đúng hai field. DB xác nhận `char_length=100` và ký tự cuối `𠮷` ở cả họ/tên. |
| 100 chữ ASCII + `𠮷` = 101 code point, cho cả hai field | Cả hai field hiện lỗi Tối đa 100 ký tự. |
| 101 ký tự ASCII, cho cả hai field | Cả hai field hiện lỗi Tối đa 100 ký tự. |
| 100 ký tự ASCII, cho cả hai field | Lưu thành công; PATCH `0a710ede-0eb6-40a5-bee8-955ce73bae2b` trả 200. |
| Xóa họ/tên sau retest | PATCH `12de492a-adc3-41f9-9ad0-700db5462ba5` trả 200; reload/DB xác nhận NULL, display name Người dùng. Ngày sinh vẫn NULL, gender UNKNOWN. |

![Unicode đã lưu được](./e2e-notifications-evidence-2026-10-11/unicode-fixed.png)

## Phần E2E mới: inbox NTF04 và badge NTF05

Đăng xuất QA và đăng nhập tài khoản phát triển có sẵn `buyer@technova.test`, ID `9a97160c-02ab-44d8-bd6e-f3fae894fef9`, bằng UI. Luồng đi qua browser → frontend `:3000` → Gateway → Notification thật. Không seed hay phát notification giả trong lượt này.

Ban đầu có **4 thông báo chưa archive**, gồm hai thông báo review ngày 11/10 chưa đọc và hai fixture cũ ngày 06/10 đã đọc. Nhánh này kiểm hành vi inbox trên dữ liệu đã có; không dùng fixture để chứng nhận sự kiện Order completed hoặc entitlement của một hành trình mới.

| Nhánh thực sự chạy | Quan sát | Đánh giá |
|---|---|---|
| NTF04 — danh sách ban đầu | Tất cả hiện 4 dòng; badge 2. Tab Chưa đọc hiện đúng 2 dòng. URL có `?filter=unread`. | Pass |
| NTF04 — mark read một dòng trong Chưa đọc | Backend PATCH 200; DB đúng read=true; badge 2→1. Dòng đã đọc vẫn ở danh sách Chưa đọc và có nút Đánh dấu chưa đọc. | **Fail UI — P2** |
| NTF04 — reload sau mark read | URL giữ filter, danh sách chỉ còn 1 dòng chưa đọc, khớp DB. | Pass persist/read-back |
| NTF04 — mark read dòng cuối | PATCH 200, badge về 0, nút mark-all disabled, nhưng dòng đã đọc vẫn nằm trong Chưa đọc. Reload mới hiện Bạn đã đọc hết thông báo. | **Cùng lỗi P2** |
| NTF04 — đổi hai dòng về chưa đọc ở Tất cả | Hai PATCH 200, badge 0→1→2; reload vẫn có 2 dòng chưa đọc. | Pass |
| NTF04 — Đánh dấu tất cả đã đọc | POST `ec971e23-94ee-43b7-a60c-626673f3e0a9`, 204; tab Chưa đọc về rỗng, badge biến mất, nút mark-all disabled; reload vẫn rỗng. | Pass |
| NTF04 — ẩn một thông báo đã đọc cũ | DELETE `22ae4b61-d309-41a9-85a9-6c40ab1b991a`, 204; dòng biến mất và reload chỉ còn 3 dòng. DB vẫn có đủ 4 row, một row có archived_at. | Pass archive |
| NTF05 — badge sau các mutation | Theo chuỗi 2→1→0→1→2→0→1→2; các trạng thái quan sát khớp số unread tương ứng. Ẩn một row đã đọc không làm badge âm hay giảm sai. | Pass nhánh mutation/count |

Không kết luận đầy đủ NTF04/05 đã đạt. Chưa kiểm pagination/tải thêm vì chỉ có 4 row, không đủ trang mặc định 20; chưa replay cùng request để chứng nhận idempotency, concurrency, outage, poll sau sự kiện mới hoặc isolation giữa nhiều account. Việc chuyển từ QA sang Buyer trong lượt này không thay thế test ownership NTF06.

## Nguyên nhân lỗi inbox P2

Tái hiện tại `/notifications?filter=unread`: chọn một dòng chưa đọc → bấm Đánh dấu đã đọc. Response thành công và số chưa đọc giảm, nhưng danh sách vẫn chứa row có trạng thái read=true. Với dòng cuối, người dùng thấy tab Chưa đọc còn một thông báo trong khi badge bằng 0 và mark-all bị disabled.

Nguyên nhân nằm tại [useInboxActions.setRead](../../frontend/src/hooks/use-notifications.ts#L74):

1. `onSuccess` cập nhật mọi list cache bằng `items.map`, thay row bằng response server. Nó không xét `unreadOnly` trong query key để bỏ row read=true khỏi cache lọc.
2. `onSettled` chỉ invalidate unread count, không invalidate inbox lists. Vì vậy badge đúng nhưng danh sách chưa đọc không được tải lại ngay.
3. [NotificationsPageContent](../../frontend/src/components/notifications/notifications-page-content.tsx#L27) render thẳng các items đã flatten, không lọc lại theo `unreadOnly`.

DB sau lần đầu xác nhận row `e96dabf1-c13b-4f31-9742-a8a78ec38fed` đã đọc, 4 row visible nhưng chỉ 1 unread. Reload giữ filter và trả đúng một row, chứng minh đường đọc backend không mất mutation. Sau mark-all, code có invalidate list nên danh sách rỗng đúng. Lỗi không phải delivery lag hoặc badge eventual consistency.

Hướng sửa đề xuất: cập nhật cache theo từng query key, loại row read=true khỏi list `unreadOnly=true`, rồi invalidate inbox lists khi đổi trạng thái để tập lọc/cursor hội tụ. Kiểm cả chiều read→unread vì một row có thể chưa nằm trong cache lọc. **Lỗi mới chỉ được báo cáo trong lượt này; bản sửa source hiện tại chỉ xử lý Unicode.**

![Badge về 0 nhưng tab Chưa đọc còn row đã đọc](./e2e-notifications-evidence-2026-10-11/last-unread-still-listed.png)

## Trạng thái cuối và bằng chứng

- Profile QA được khôi phục về trạng thái ban đầu; không đổi password/email hay preferences.
- Hai thông báo review mới của Buyer được khôi phục về unread. Thông báo Order completed cũ vẫn read. Thông báo review fixture cũ `918900b4-c957-4f7d-9098-ea79079b7be9` được archive qua UI lúc `2026-10-11T16:59:27.255446Z`; không xóa vật lý hoặc sửa SQL để khôi phục archive.
- Cuối lượt: **4 row vật lý, 3 visible, 2 unread**; badge 2 và UI sau reload khớp DB. Trình duyệt hiện đăng nhập Buyer local, giữ tab inbox để xem lại. Không thay đổi giỏ/đơn/review nghiệp vụ của Buyer.

Các bằng chứng chính:

- [Unicode persist DB](./e2e-notifications-evidence-2026-10-11/03-unicode-persisted-db.txt), [Unicode sau reload](./e2e-notifications-evidence-2026-10-11/04-unicode-reload-pass.txt), [101 Unicode bị chặn](./e2e-notifications-evidence-2026-10-11/05-unicode-101-both-rejected.txt), [101 ASCII bị chặn](./e2e-notifications-evidence-2026-10-11/06-ascii-101-both-rejected.txt).
- [Inbox baseline DB](./e2e-notifications-evidence-2026-10-11/10-buyer-inbox-baseline-db.txt), [lọc ban đầu](./e2e-notifications-evidence-2026-10-11/12-unread-filter-initial.txt), [UI giữ row đã đọc](./e2e-notifications-evidence-2026-10-11/13-mark-read-unread-filter.txt), [DB sau mark read](./e2e-notifications-evidence-2026-10-11/14-after-mark-read-db.txt).
- [Dòng cuối vẫn hiện](./e2e-notifications-evidence-2026-10-11/16-last-unread-marked-still-listed.txt), [reload về rỗng](./e2e-notifications-evidence-2026-10-11/17-unread-empty-after-reload.txt), [mark-all persist](./e2e-notifications-evidence-2026-10-11/22-mark-all-read-persists.txt), [archive persist](./e2e-notifications-evidence-2026-10-11/25-archive-persists-reload.txt).
- [Inbox DB cuối](./e2e-notifications-evidence-2026-10-11/27-final-inbox-db.txt), [QA profile DB cuối](./e2e-notifications-evidence-2026-10-11/28-profile-restored-db.txt), [log Notification đã lọc](./e2e-notifications-evidence-2026-10-11/29-notification-request-log.json), [log User đã lọc](./e2e-notifications-evidence-2026-10-11/30-profile-request-log.json), [UI cuối](./e2e-notifications-evidence-2026-10-11/31-final-inbox-after-reload.txt).
