# Sửa cache bộ lọc Chưa đọc — 12/10/2026

**Đã sửa lỗi P2: thông báo vừa đánh dấu đã đọc còn nằm trong tab Chưa đọc.** Retest trên browser và backend local thật đạt ở cả hai chiều đổi trạng thái, badge và reload.

## Nguyên nhân và bản sửa

Trước đây `useInboxActions.setRead` thay row bằng response server trong mọi list cache nhưng không loại row `read=true` khỏi cache lọc; sau mutation chỉ invalidate unread count. Vì thế backend và badge đúng, còn danh sách chỉ đúng sau reload.

[use-notifications.ts](../../frontend/src/hooks/use-notifications.ts) hiện cập nhật hai cache theo account và filter:

- Tab Tất cả giữ row, cập nhật trạng thái theo response server.
- Tab Chưa đọc cập nhật row rồi loại các row đã đọc trên mọi page ngay khi PATCH thành công, không chờ GET tiếp theo.
- Sau mutation, invalidate cả count và inbox lists. Cache chưa đọc đang không được hiển thị cũng trở thành stale, nên chuyển lại tab sẽ tải trạng thái mới; thông báo vừa đổi thành chưa đọc được đưa lại vào tập lọc bằng dữ liệu server. Giữ metadata page/cursor trong lúc cập nhật cache.

## Kiểm tra tự động

Chạy trong container `frontend-step4`:

| Kiểm tra | Kết quả |
|---|---|
| `npm test -- src/components/notifications/__tests__/notifications.test.tsx` | 13/13 pass, gồm 3 regression test mới |
| ESLint riêng hook và file test | Pass |
| `npm run build` | Pass, gồm TypeScript và prerender |
| `npm run typecheck` | Pass |
| `git diff --check` riêng hai file source/test | Pass |

Ba regression test mới kiểm: dòng cuối biến mất và hiện empty state dù GET refetch còn pending; row trên page thứ hai bị loại khỏi Chưa đọc nhưng vẫn được cập nhật ở Tất cả và giữ pageParams; đổi read→unread ở Tất cả rồi chuyển về cache Chưa đọc đã rỗng phải hiện lại row.

Build đã restart và retest: `kHfDo2If8yA3jcfyBBV5k`.

## Retest UI thật

Thời gian **00:11–00:12 ngày 12/10/2026, Asia/Bangkok**; timestamp bằng chứng/log dùng UTC ngày 11/10. Browser `localhost:3000` → Gateway → Notification thật. Account Buyer local `9a97160c-02ab-44d8-bd6e-f3fae894fef9`, dữ liệu sẵn có: 3 thông báo visible, 2 chưa đọc.

| Ca đã chạy | Quan sát | Kết quả |
|---|---|---|
| Chọn Chưa đọc | Hai row review mới, badge 2 | Pass |
| Đánh dấu row đầu đã đọc | Row bị gỡ khỏi bộ lọc ngay; chỉ còn một row, badge 1; không reload | Pass |
| Đánh dấu row cuối đã đọc | Hiện Bạn đã đọc hết thông báo ngay; badge biến mất, mark-all disabled; không reload | Pass |
| Đọc lại DB và reload | DB 3 visible/0 unread; UI giữ bộ lọc và empty state | Pass |
| Chuyển Tất cả | Vẫn đủ 3 row, cả ba đã đọc | Pass |
| Đổi row đầu sang chưa đọc ở Tất cả rồi chuyển về Chưa đọc | Badge 1 và row xuất hiện lại trong cache lọc từng rỗng, không reload | Pass |
| Khôi phục row review thứ hai về chưa đọc | Badge 2; bộ lọc có đúng hai row; reload vẫn đúng | Pass |

Bốn PATCH đều 200: `a86d91e7-6492-4f69-975f-35709bf3631a`, `4d599f76-7f32-43e7-9600-dc8d50f5858e`, `4d5173e0-ada3-48dc-ba32-98533f863ac3`, `79797c24-f429-4002-8569-d3cb430e4672`. Log inbox trong khoảng retest gồm 25 GET 200 và 4 PATCH 200.

![Chưa đọc rỗng ngay sau đánh dấu dòng cuối](./notification-filter-fix-evidence-2026-10-12/unread-empty-fixed.png)

## Phạm vi và trạng thái cuối

Retest xác nhận các nhánh read/unread/filter/reload của NTF04 và badge sau mutation của NTF05. Pagination cache có regression test mô phỏng hai page; chưa chứng nhận tải thêm E2E vì dữ liệu live chỉ có 3 row. Không kết luận toàn bộ NTF04/NTF05 đã pass: idempotency, concurrency, polling sau sự kiện mới và account isolation chưa chạy trong lượt sửa này.

Hai row review mới được khôi phục unread qua UI, row Order completed vẫn read. Row fixture đã archive ở lượt trước giữ trạng thái đó. DB cuối: **4 row vật lý, 3 visible, 2 unread**, khớp UI sau reload. Không sửa DB bằng SQL.

Bằng chứng:

- [Các quan sát UI theo thời gian](./notification-filter-fix-evidence-2026-10-12/observations.json).
- [Row đầu biến mất không reload](./notification-filter-fix-evidence-2026-10-12/03-first-read-removed-without-reload.txt), [dòng cuối về empty state](./notification-filter-fix-evidence-2026-10-12/04-last-read-empty-without-reload.txt).
- [DB lúc đã đọc hết](./notification-filter-fix-evidence-2026-10-12/05-all-read-db.txt), [row xuất hiện lại trong cache lọc](./notification-filter-fix-evidence-2026-10-12/09-cached-unread-repopulated-without-reload.txt).
- [UI cuối sau reload](./notification-filter-fix-evidence-2026-10-12/13-final-persists-filter-two.txt), [DB cuối](./notification-filter-fix-evidence-2026-10-12/14-final-restored-db.txt), [request log đã lọc](./notification-filter-fix-evidence-2026-10-12/15-notification-request-log.json).
