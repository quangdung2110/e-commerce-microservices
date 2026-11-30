# Sửa F18-01 — thời gian tác giả chỉnh sửa review — 14/10/2026

**F18-01 đã sửa, deploy local và retest đạt.** Backend lưu riêng
`reviews.content_edited_at`; owner API và UI dùng đúng thời gian author PATCH thay vì
timestamp cập nhật bản ghi chung. [Báo cáo phát hiện ban đầu](./e2e-moderation-test-report-2026-10-14.md)
được giữ làm lịch sử; MOD03 vẫn thiếu pagination UI >25 case, không được đóng bởi bản sửa này.

## Hành vi sau sửa

| Tình huống | `content_edited_at` và UI |
|---|---|
| Tạo review | Null; không hiện nhãn đã chỉnh sửa |
| Author PATCH được chấp nhận | Ghi transaction time, cùng transaction tăng edit quota và ghi `REVIEW_UPDATED`; áp dụng cho rating/content/media |
| PATCH bị từ chối hoặc lượt sửa đã dùng | Không thay timestamp, không cấp thêm quota |
| Report/hide/dismiss/reply/takedown/privacy | Không thay timestamp tác giả; `updated_at` tiếp tục phản ánh cập nhật record chung |
| Review cũ có event sửa gốc rõ ràng | Backfill từ transaction time của `REVIEW_UPDATED` còn trong outbox |
| Review cũ thiếu/mâu thuẫn lịch sử | Giữ null; nếu `edit_count=1`, UI chỉ ghi “Đã chỉnh sửa”, không phỏng đoán ngày giờ |
| Frontend mới đọc backend cũ thiếu field | Cùng fallback không có ngày giờ; tuyệt đối không dùng `updated_at` |

## Backend, contract và migration

- [Migration V4](../../java/services/review-service/src/main/resources/db/migration/V4__review_content_edited_at.sql)
  thêm cột TIMESTAMPTZ nullable và CHECK cho phép timestamp khác null chỉ khi
  `edit_count=1`. [Schema tài liệu 0004](../review/schema/0004_review_content_edited_at.sql)
  byte-identical, được SchemaSyncTest kiểm tra.
- Backfill chỉ áp dụng cho `edit_count=1` có một transaction time duy nhất trong
  outbox `com.ecommerce.review.updated.v1`. Không dùng `reviews.updated_at` hoặc thời
  gian migration thay bằng chứng; các row thiếu/mâu thuẫn event giữ null.
- Migration PostgreSQL chạy trong một transaction. ALTER TABLE giữ lock trong lúc
  tạm ngưng trigger `trg_review_updated_at` để backfill không làm đổi timestamp cũ;
  trigger được bật lại trước commit. Test nâng cấp V3→V4 riêng chứng minh điều này.
- Repository/domain/row mapper mang field mới trên mọi query lấy Review; author edit
  đặt timestamp bằng cùng TransactionClock của event. Owner single/list và create/PATCH
  responses đều trả field, kể cả null.
- [OpenAPI](../../contracts/http/review/v1/openapi.yaml) khai báo field mới **optional,
  nullable, read-only** trên `OwnerReview`, hỗ trợ rolling clients. Các request không
  được tự đặt nó; public/Admin/event DTO không thêm field. TypeScript Review types được
  sinh từ contract.
- [UI owner detail](../../frontend/src/components/reviews/review-detail-content.tsx)
  đọc `content_edited_at`. Không đổi quyền tạo/sửa, trạng thái moderation, rating event
  hoặc notification policy.

Tài liệu liên quan đã đồng bộ: [domain](../review/domain.md), [data](../review/data.md),
[workflows](../review/workflows.md), [interfaces](../review/interfaces.md),
[development/schema](../review/development.md), [operations/rollout](../review/operations.md)
và [contract README](../../contracts/http/review/v1/README.md).

## Kiểm chứng

**50 test backend duy nhất đạt** (không cộng trùng lần chạy lại HTTP):

| Suite | Tests | Phạm vi |
|---|---:|---|
| ContentEditedAtIT | 2 | Create/PATCH, lỗi ownership, lần sửa thứ hai, hide/dismiss, reply, takedown và privacy không làm sai thời gian |
| ContentEditedAtMigrationIT | 1 | V3→V4 trên DB riêng; event rõ ràng/thiếu/mâu thuẫn, row chưa edit, giữ updated_at/quota và bật lại trigger |
| ReviewCommandIT | 19 | Create/edit/recovery/owner/public reads |
| HttpContractIT | 13 | HTTP thật và strict OpenAPI; assert server emit null lúc create, đúng event time sau PATCH và giữ nguyên sau report |
| IndexUsageIT | 11 | Query/index paths sau khi thêm cột vào row mapper |
| SchemaSyncTest | 4 | Các migration và schema tài liệu đồng bộ |

HttpContractIT 13 test được chạy lại sau khi thêm assertion HTTP cụ thể và đều đạt.
**36 frontend tests đạt**, gồm hai nhánh legacy null/absent và review REMOVED có
`updated_at` mới nhưng author timestamp cũ. TypeScript, ESLint các file sửa và Next
production build đều đạt. Lần frontend test đầu trên Windows sandbox bị EPERM trước
khi chạy test; chạy lại trong Node container của dự án đã đạt, không phải lỗi sản phẩm.

**10 kiểm tra runtime qua Gateway thật đạt:** migration V4, trigger enabled, giữ các
metadata/quota/status/rating trước migration, backfill đúng event gốc, owner field có
giá trị, report 202, record time đổi mà author time giữ nguyên, dismiss 200, quota và
visibility giữ đúng, owner list/single trả cùng timestamp.

Retest UI dùng account QA còn ACTIVE `step11@technova.test`, review
`a19d1ee0-45c3-4b70-a8f4-34bf3cd52a4f` của đơn 770009. API sau report/dismiss trả:

```json
{
  "content_edited_at": "2026-10-12T11:33:57.207800Z",
  "updated_at": "2026-10-14T04:53:18.907940Z"
}
```

UI thực tế hiển thị **“Đã chỉnh sửa lúc 18:33 12/10/2026”** (UTC+07), đúng thời gian
tác giả, không dùng 11:53 ngày 14/10. Browser kiểm trên `127.0.0.1:3000` để có cookie
riêng với phiên `localhost` đang tồn tại. [Ảnh sau sửa](./e2e-moderation-fix-evidence-2026-10-14/owner-correct-edit-time.jpg),
[DOM text](./e2e-moderation-fix-evidence-2026-10-14/owner-correct-edit-time.txt).

Review A của lỗi gốc (`2a7ed091-c104-45cd-9820-f03448193c53`) cũng được migration khôi
phục `content_edited_at=2026-10-13T14:38:27.907031Z`, bằng event gốc; giữ nguyên
REMOVED và `updated_at=2026-10-14T04:19:12.255764Z`. Không khôi phục account tác giả đã
xóa, không tạo review/order mới, không cấp lại quyền sửa hoặc thay retention.

## Runtime local và giới hạn

- Review image `sha256:5a584c3436706e319e3a5e88fb9f4d08a16aad17a96cc6653a3700282bde04f8`,
  Flyway version 4 success, readiness/health UP.
- Frontend production build `p4tXF_i_GykBHwBQwXvnF`, đã restart và browser retest.
- Chỉ triển khai local. Production cần migration/rollout theo operations; với lịch sử
  outbox đã hết retention, thời gian author edit không thể khôi phục và sẽ để null.
- Chưa chạy lại toàn bộ MOD01–10 hoặc toàn bộ test của repository; regression được chọn
  theo phạm vi timestamp. Các giới hạn còn mở của lượt E2E trước giữ nguyên.

Toàn bộ bằng chứng: [evidence README](./e2e-moderation-fix-evidence-2026-10-14/README.md).
