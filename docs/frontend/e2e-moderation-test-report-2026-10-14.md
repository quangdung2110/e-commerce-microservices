# E2E luồng 18 — Report và Admin moderation — 14/10/2026

> Cập nhật sau sửa: **F18-01 đã sửa và deploy local ngày 14/10**, có migration V4, 50 backend tests, 36 frontend tests, 10 runtime checks và browser retest đạt. Xem [báo cáo sửa](./e2e-moderation-fix-report-2026-10-14.md). Nội dung bên dưới giữ kết quả phát hiện ban đầu; MOD03 vẫn còn một phần.

Đã chạy toàn bộ MOD01–MOD10, gồm retest bốn mục trước đây đạt một phần: MOD01, MOD05, MOD07, MOD08. **9 mục đạt các nhánh yêu cầu; MOD03 đạt một phần vì chưa chạy phân trang UI với hơn 25 hồ sơ. Phát hiện 1 lỗi hiển thị P2 chưa sửa (F18-01). Không phát hiện lỗi P0/P1 trong phạm vi đã chạy.**

“Đạt” trong ma trận dưới đây xác nhận expected result của từng mục; không có nghĩa toàn bộ giao diện không còn lỗi phụ. F18-01 ảnh hưởng cách diễn đạt lịch sử chỉnh sửa của owner, không làm sai các chuyển trạng thái/rating đã kiểm.

## Môi trường, dữ liệu và giới hạn

- Thời gian thực thi khoảng **11:00–11:30 ngày 14/10/2026, UTC+07**. Timestamp JSON evidence là UTC.
- Frontend production `http://localhost:3000`, build `EXDl7gmzgQYmEqPp_-RuA`; Gateway `http://localhost:8088`. Chromium của Codex IAB trên Windows.
- Review image `sha256:62c286374e1d524c8383bf2390e934ecce8c33ab59e1c37fcbadcae78c218d46`. PostgreSQL, Kafka, Debezium, MinIO, Auth, User, Notification, Product, PDP BFF và Search thật.
- Đầu phiên chỉ Gateway đang chạy; đã khởi động lại các container local cần thiết, giữ dữ liệu/volume. Auth/User/Notification phải khởi động lại sau khi Kafka sẵn sàng. Review CDC connector/task RUNNING. Không dùng SQL để tạo entitlement, đổi review status hay giả completed/deleted event.
- Dùng Product QA `01a13593-dab1-784a-83d0-ab76356e93ab`, slug `qa-review17-1791900242850`; năm review từ **đơn 770013** đã đi qua payment/dispatch/Admin delivery confirmation thật ở đợt trước. Lượt này kiểm moderation trên các review đó, không chứng nhận lại checkout/payment.
- Author QA `qa-promo16-20261013@technova.test`, UUID `a609992e-0195-470e-b361-ceec62130691`. Admin thật UUID `f2e8de58-130b-4ade-aec3-32e66ad3dc1d`.
- Đủ **10 reporter USER độc lập**: Buyer seed, step11, qa-cart và bảy `qa-mod18-{1..7}-20261014@technova.test`. Bảy account bổ sung được register và verify qua Auth API; không giả identity hay giảm threshold. OTP/password/token không đưa vào evidence.
- Ngưỡng runtime quan sát được là **10**. Public UI/API không lộ threshold, active count hay danh tính reporter.
- Người dùng đã xác nhận trong chat cho phép **gỡ tối đa hai review và xóa account QA trên**. Đã thực hiện đúng hai takedown. Account DELETED, hard-delete dự kiến **11:19:12 ngày 12/01/2027 UTC+07**; không đợi hoặc kích hoạt hard purge 90 ngày.
- Các tab IAB dùng chung cookie; không chứng nhận hai browser context độc lập. API dùng session/JWT thật riêng cho từng reporter. Chưa chạy Firefox/WebKit, full responsive/a11y hoặc load test.

Review references:

| Nhãn | Review ID | Rating/media ban đầu | Vai trò trong lượt test |
|---|---|---|---|
| A | `2a7ed091-c104-45cd-9820-f03448193c53` | 5 sao, 3 ảnh + 2 video | Hai chu kỳ report/hide; reply insert/update; dismiss ACTIONED; takedown có timeout sau commit; replay |
| B | `d4f7960f-2d98-4cc2-9b85-86eff769070a` | 3 sao, 1 ảnh + 1 video | Dismiss PENDING; report lại; takedown APPROVED sau author deletion |
| C | `c7144f8a-f3d4-4bff-a465-0080b8f446be` | 4 sao, không media | Queue/cursor; reply sau author deletion; bổ sung auto-hide trên PDP rồi dismiss phục hồi |

## Ma trận thực thi

| ID | Kết quả lượt này | Thao tác và kết quả quan sát |
|---|---|---|
| MOD01 | **Đạt** | Buyer khác report A qua UI thành công. Report lại qua UI hiển thị “Bạn đã báo cáo đánh giá này rồi”; API 409 `ALREADY_REPORTED`. Author tự report qua UI bị chặn với thông báo tiếng Việt; API 403 `REVIEW_REPORT_FORBIDDEN`. Dữ liệu không tăng thêm. Anonymous đọc Admin trả 401; USER với đầy đủ query `status` trả 403; Buyer vào `/admin/reviews` bị client guard chặn. Public response không có reporter/count/threshold. |
| MOD02 | **Đạt** | Chín reporter còn lại report A qua API thật, đạt 10: A thành HIDDEN_BY_REPORT, public list còn 4, aggregate giảm 3,60 → 3,25 và media count 2 → 1. UI public hiển thị 3,3/5 và 4 review. Lặp lại đủ 10 reporter sau dismissal vẫn hide đúng. Bổ sung C: public/BFF còn hai review, aggregate 3,00; **PDP UI chỉ hiện hai preview còn APPROVED**, không hiện C hoặc hai review REMOVED. |
| MOD03 | **Đạt một phần** | UI REPORTED có A/B/C, một row/case cho mỗi review dù có nhiều report. API `limit=1` duyệt ba case đúng longest-open first, không trùng/mất; trang cuối có thể rỗng theo cursor contract. Hidden UI vẫn giữ đúng một case với 10 ACTIONED reports, không mất case sau hide. **Chưa có >25 case để bấm Trang sau/Trang trước trên UI**; không dùng mock hay unit test để thay bằng chứng này. |
| MOD04 | **Đạt** | Hidden Admin case A có signed media; ba ảnh DOM `complete=true`, `naturalWidth=320`, video controls xuất hiện. Reply bị disabled trên hidden. Owner read trả HIDDEN_BY_REPORT và `media=[]`; public không có A. TTL Admin khoảng 120 giây, public khoảng 300 giây, cùng asset, Admin ngắn hơn 180 giây. Không lấy chữ ký URL làm evidence công khai. Chưa kiểm phát hết video hoặc chờ URL hết hạn thực tế. |
| MOD05 | **Đạt** | Admin dismiss **10 ACTIONED reports A qua UI**: toast, hidden queue rỗng, cùng review APPROVED lại, đủ năm attachment, aggregate/media count phục hồi 3,60/5/2. Admin dismiss **hai PENDING reports B qua UI**: count=0, B vẫn APPROVED, không tạo approval event mới. C được hide/dismiss thêm qua UI sau deletion; final aggregate phục hồi đúng. Lỗi thời gian owner F18-01 được ghi riêng bên dưới. |
| MOD06 | **Đạt** | Chính 10 reporter cũ gửi lại A sau dismissal, tất cả 202. Chu kỳ 1 `first_reported_at=04:07:41.525039Z`; chu kỳ 2 `04:12:19.358438Z`. Cùng review ID; 10 DISMISSED lịch sử và 10 ACTIONED mới trước takedown. Không bị dedupe vĩnh viễn; lần hai vẫn ẩn và chỉ có một case. B cũng được cùng Buyer report lại sau dismissal PENDING. |
| MOD07 | **Đạt** | Admin insert reply A rồi sửa qua UI; public/owner đọc được nội dung lần 2. DB có một reply, đúng created/updated admin identity; chỉ **một** reply-notification-requested event và một `REVIEW_REPLIED` inbox item trước erasure. Hidden reply disabled trên UI và PUT trả 409 `REVIEW_NOT_REPLYABLE`; REMOVED PUT cũng 409. Admin reply lần đầu cho C sau author deletion vẫn thành công, không sinh notification event. |
| MOD08 | **Đạt** | UI legal form: `WRONG-ID` khóa Xác nhận; đúng UUID mở nút; bắt buộc case/reason. Takedown A thực thi qua UI/proxy: upstream **201**, proxy thay response bằng **504 sau commit**. UI báo outcome unknown, khóa submit/fields, cho tải lại queue; tải lại không còn case. Replay POST trả 409 `TAKEDOWN_ALREADY_EXISTS`, chỉ một audit và một removal event. Năm asset A detach → DELETE_PENDING/TAKEDOWN. Owner thấy REMOVED, không media/legal reason/admin ID; removal event và notification chỉ có các reference hợp lệ. A vốn hidden nên removal không trừ metric lần hai. B vốn APPROVED được takedown qua UI sau deletion, trừ đúng một review/rating và hai media. |
| MOD09 | **Đạt** | Dismiss A sau takedown trả 200, giữ REMOVED, reset report count; reply trả 409; A không trở lại queue/public. Replay **nguyên event APPROVED cũ thật**, giữ event ID `8740ff92-80ce-4702-8aa2-4c99d765a7b0`, vào Kafka sau takedown. Consumer bắt kịp, lag=0; aggregate và revision không đổi (final revision 14), A/B vẫn vắng public. Đây là late duplicate replay; không chứng nhận việc tự tạo một approval event mới sai nghiệp vụ hoặc đổi ID event để vượt dedup. |
| MOD10 | **Đạt** | Xóa account QA qua Auth Admin API, 202; Review guard ANONYMIZED quan sát sau khoảng 268ms. Token cũ gọi Inbox trả 401. Trên tab author đã mở Inbox, bấm reply notification cũ → `/login?next=...`, thông báo phiên bị thu hồi, không mở dữ liệu review. Sau đó Admin reply C và takedown B **qua UI** vẫn thành công; không ghi reply/removal notification outbox cho hai thao tác sau deletion. Public author thành “Khách hàng ẩn danh”, không tạo lại account, không hồi sinh review. |

Các bằng chứng chính nằm trong [thư mục evidence](./e2e-moderation-evidence-2026-10-14/README.md), đặc biệt [runtime HTTP](./e2e-moderation-evidence-2026-10-14/runtime.jsonl), [audit cuối](./e2e-moderation-evidence-2026-10-14/final-audit.json) và [request timeout sau commit](./e2e-moderation-evidence-2026-10-14/fault-requests.jsonl).

## Lỗi F18-01 — P2 — Moderation làm sai thời gian “Đã chỉnh sửa” của tác giả

**Trạng thái:** tái hiện trên runtime/UI thật, chưa sửa. **Ảnh hưởng:** lịch sử trình bày của owner bị sai; không phát hiện đổi content/rating/edit quota trái phép.

**Điều kiện:** review A đã được tác giả chỉnh sửa một lần trước lượt test, `edit_count=1`.

**Bước tái hiện:**

1. Owner mở `/reviews/2a7ed091-c104-45cd-9820-f03448193c53`, hoặc đọc owner API. Đầu lượt test, `updated_at=2026-10-13T14:38:27.907031Z` — 21:38 ngày 13/10.
2. Các Buyer khác report A đến ngưỡng ẩn; Admin dismiss, rồi takedown/dismiss report trên review REMOVED. Tác giả không gửi PATCH nội dung/rating trong lượt này.
3. Owner mở lại detail từ reply notification cũ.

**Thực tế:** `edit_count` vẫn 1, nhưng `updated_at` lần lượt thành `2026-10-14T04:11:25.112019Z` khi hide, `04:11:57.123749Z` khi restore và `04:17:11.620207Z` sau dismissal trên REMOVED. UI hiển thị **“Đã chỉnh sửa lúc 11:17 14/10/2026”**, khiến người dùng tưởng nội dung được sửa tại thời điểm moderation.

**Mong đợi:** nhãn chỉ thời điểm tác giả sửa nội dung phải giữ thời gian của tác giả; hoặc đổi nhãn thành “Cập nhật lần cuối” nếu chỉ có timestamp chung của record.

**Nguyên nhân đã đối chiếu code:**

- `frontend/src/components/reviews/review-detail-content.tsx:94` gán nhãn “Đã chỉnh sửa” cho `review.updated_at` khi `edit_count>0`.
- `ReviewRepository.recordReport`, `hideByReport`, `applyDismissal`, `markRemoved` đều UPDATE review; trigger `trg_review_updated_at` tại `java/services/review-service/src/main/resources/db/migration/V1__init_review_schema.sql:533` cập nhật timestamp trên mọi UPDATE. Privacy anonymization cũng đổi timestamp chung.
- Ngay cả dismissal không còn report để đóng vẫn UPDATE record; vì vậy metadata này không thể đại diện riêng cho lần author edit.

**Bằng chứng:** [owner UI sau takedown](./e2e-moderation-evidence-2026-10-14/removed-owner-detail.jpg), [DOM text](./e2e-moderation-evidence-2026-10-14/removed-owner-detail.txt), `finalized.edit_timestamp_evidence` trong [final-audit.json](./e2e-moderation-evidence-2026-10-14/final-audit.json). Request owner read `04:17:11.662Z` có trace/request trong runtime log.

**Hướng xử lý đề nghị:** đổi label theo đúng nghĩa timestamp chung, hoặc bổ sung `content_edited_at` riêng vào storage/contract/UI nếu sản phẩm cần hiển thị lịch sử tác giả. Không thay `edit_count` hoặc cấp lại quyền sửa để chữa lỗi hiển thị.

## Một nội dung cần làm rõ, chưa tính thành lỗi chức năng độc lập

Thông báo `REVIEW_REMOVED` hiển thị: **“Bạn vẫn có thể viết đánh giá mới cho sản phẩm.”** Trong fixture này, năm entitlement đều đã CLAIMED, và takedown không cấp lại quyền cho lần mua cũ. Câu này thiếu điều kiện cần có entitlement mới và dễ khiến Buyer nghĩ có thể viết lại ngay review vừa gỡ. Đây là nhận xét UX về cách diễn đạt; chưa có bằng chứng backend cấp lại quyền sai.

Nguồn hiển thị: [Inbox trước deletion](./e2e-moderation-evidence-2026-10-14/author-inbox-before-delete.jpg); nội dung trong `go/services/notification-service/internal/templates/REVIEW_REMOVED/vi/inapp.yaml:3`, `email.txt:7` và `email.html:4`. Nên nêu rõ review bị gỡ không tự cấp lại quyền đánh giá cho cùng lần mua.

## Kiểm chứng bổ sung và sự cố harness

**55 integration tests đạt**, không fail/error/skip, với PostgreSQL/Kafka/MinIO riêng qua Testcontainers:

| Suite | Tests |
|---|---:|
| ModerationIT | 11 |
| AdminCommandIT | 8 |
| AdminMediaIT | 5 |
| ConcurrencyIT | 5 |
| PrivacyIT | 17 |
| RatingAggregateIT | 9 |

Các test này bổ sung kiểm chứng atomicity, guard/privacy/concurrency và dedup; không được cộng thành 55 scenario E2E mới. [Kết quả](./e2e-moderation-evidence-2026-10-14/test-results.txt).

Đã phân biệt các lỗi harness với lỗi sản phẩm:

- Lần Maven đầu không khởi tạo được Docker environment (Docker API mismatch). Chạy lại với `-Dapi.version=1.44`, đúng named pipe Docker Desktop: toàn bộ 55 test đạt.
- Probe USER đầu thiếu query bắt buộc `status`, nhận 400 validation trước role check. Retest cùng endpoint với `status=REPORTED` nhận đúng 403. Không kết luận bypass quyền từ 400.
- Probe đầu dùng `/notifications` thay vì `/notifications/inbox`, nhận 404; đã sửa đường dẫn.
- Poll removal notification ban đầu yêu cầu `deep_link` chứa review ID. Template REMOVED chủ động không có deep link; inbox item đã tồn tại. Đã sửa điều kiện và retest đạt; lỗi poll cũ không phải notification delivery fail.
- Một lần nút đổi queue chưa chuyển sau chuỗi đóng modal; điều hướng trực tiếp rồi retest trên trang mới chuyển đúng. Không tái hiện ổn định, không tính là lỗi đã xác nhận. DOM quan sát lưu trong `queue-toggle-stuck.txt`.
- Backend 504 trong ca takedown là fault chủ động của proxy local, **không phải timeout tự phát** của Review. Log chứng minh upstream 201 trước response 504.

## Trạng thái dữ liệu sau test

- Hai review A/B **REMOVED**, hai audit takedown; tổng bảy asset detach, trạng thái quan sát DELETE_PENDING với reason TAKEDOWN. Chưa chứng nhận worker đã xóa bytes khỏi MinIO; checklist yêu cầu detach/delete pending đã đạt.
- Ba review còn lại APPROVED, tác giả public ẩn danh; final rating buckets: một 2 sao, hai 4 sao → **3,33/5, 3 review, 0 review có media**. UI làm tròn thành 3,3/5.
- REPORTED và HIDDEN_BY_REPORT đều không còn case ở cuối lượt test. Các report lịch sử vẫn tồn tại theo chính sách audit.
- Account QA đã DELETED; giữ raw identity trong retention window theo contract không được coi là account được phục hồi. Notification erasure dọn các request/inbox của account này; việc suppress sau deletion được chứng minh thêm bằng việc không có notification outbox mới ở Review.
- Bảy reporter QA mới vẫn ACTIVE để phục vụ retest. Không tạo order/payment mới, không thay quota/expiry, không hạ threshold hoặc tắt authorization.
- Không sửa source nghiệp vụ. Chỉ thêm báo cáo/harness/evidence và cập nhật checklist. Những thay đổi source đã tồn tại trước phiên được giữ nguyên.

**Phần còn thiếu để chứng nhận trọn MOD03:** thêm ít nhất 26 case QA thật cùng một trạng thái, kiểm UI Trang sau/Trang trước và đổi bộ lọc khi đang ở trang sau. API cursor hiện đã được kiểm với dữ liệu thật.
