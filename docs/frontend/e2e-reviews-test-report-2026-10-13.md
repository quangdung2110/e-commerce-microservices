# E2E Review của Buyer và upload media — 13/10/2026

> Cập nhật sau báo cáo: F17-01–07 đã sửa và retest; F17-08 Product timeout được giữ nguyên theo yêu cầu. Xem [báo cáo sửa lỗi](./e2e-reviews-fix-report-2026-10-13.md). Nội dung dưới đây giữ kết quả của lần test trước sửa.

## Kết luận

Đã kiểm tra cả **REV01–REV16** và retest những nhánh trước đây đạt một phần. Có **5 mục đạt nhánh chính, 6 mục đạt một phần và 5 mục có lỗi**. Không chứng nhận toàn bộ nhóm 17 đã pass: còn các nhánh chỉ có integration test riêng, đặc biệt cửa sổ hết hạn 30 ngày, account deletion/race, HIDDEN và lost response ở một số boundary.

Phát hiện **8 vấn đề chính** dưới đây. Nghiêm trọng nhất là **P0: có thể ghi đè byte của media đã xác minh và attached**. Đã chứng minh trên runtime thật và trên source hiện tại với MinIO riêng. Không sửa mã ứng dụng hay triển khai bản mới trong lượt này.

Suite có sẵn đạt **48 frontend + 50 backend unit/contract + 99 backend integration = 197 test**. Bốn reproduction test bổ sung **đều fail đúng tại assertion nghiệp vụ**: hai test về upload sau unmount/pre-aborted signal, hai test về fractional rating và immutable media. Suite xanh trước đó chưa bao phủ những lỗi này.

## Môi trường và fixture

- Frontend `http://localhost:3000`; Gateway `http://localhost:8088`; Review, Kafka, PostgreSQL, MinIO và các backend thật. Trình duyệt Codex IAB trên Windows; các tab chung cookie, không chứng nhận hai browser context độc lập.
- Buyer: `qa-promo16-20261013@technova.test`, UUID `a609992e-0195-470e-b361-ceec62130691`. Admin và Buyer seed chỉ dùng cho chuẩn bị/ownership/quota/status tests.
- Product QA: `01a13593-dab1-784a-83d0-ab76356e93ab`, slug `qa-review17-1791900242850`, 5 SKU, mỗi SKU mua quantity 1 với giá 20.000 VND; tổng đơn **100.000 VND**, không voucher.
- Product/stock/cart được chuẩn bị qua API. Đơn **770013** được tạo từ UI; người dùng tự submit checkout và thanh toán Stripe Sandbox sau handoff của automatic approval review. Inventory physical dispatch đi qua API thật cho line 13–17; **Admin xác nhận giao qua UI**, không update SQL hay inject completed event.
- `completed_at=2026-10-13T14:14:37.769537Z`; cả 5 entitlement có `expires_at=2026-11-12T14:14:37.769537Z`, đúng 30 ngày. Review không xuất hiện khi đơn chỉ PAID hoặc DISPATCHED.
- File QA được tạo riêng: JPEG, PNG, WebP, MP4, WebM; video dài 1 giây. Fixture tại biên được padding để đạt đúng 10 MiB/100 MiB; kết quả chứng nhận byte-size guard và upload/display, không chứng nhận xử lý video dài. Runtime tạo video tạm và bốn file biên lớn local đã được dọn sau test; fixture nhỏ và bằng chứng kích thước attachment được giữ.
- Review runtime được tạo từ image ngày 06/10 và JAR khác bản build từ source hiện tại: [fingerprint](./e2e-reviews-evidence-2026-10-13/runtime-review-fingerprint.txt). Hai lỗi quan trọng vẫn tái hiện trên source hiện tại, nên không thể đóng chúng chỉ bằng rebuild.

## Ma trận REV01–REV16

| ID | Kết quả | Bằng chứng và giới hạn |
|---|---|---|
| REV01 | **Đạt** | 5 entitlement từ completed event thật; PAID và DISPATCHED chưa cấp quyền. Reset consumer `review-order-sync` về offset 0 để replay event Kafka thật: bắt kịp **11/11, lag 0**; entitlement/review/outbox không tăng. Duplicate pair còn được kiểm bằng EntitlementIT. [Replay](./e2e-reviews-evidence-2026-10-13/replay-assertions.json) |
| REV02 | **Có lỗi** | Pending → written, URL `tab=written`, reload, filter sao/SKU/media qua UI và API cursor đạt; đổi tên Product sau mua vẫn giữ tên snapshot. Nhưng cả 5 card/detail thiếu variant snapshot, không phân biệt được 5 SKU (**F17-05**). Chưa xóa live Product và chưa có >20 owner reviews để bấm Load more qua UI. |
| REV03 | **Đạt** | Create qua UI đủ rating 1–5, có/không text/media. Whitespace thành null, text 5000 ký tự được nhận; APPROVED, entitlement CLAIMED một lần; alias server `Khách hàng #37PLJE2RHP2R`, không dùng profile/email làm tên công khai. Extra-field contract được báo riêng tại F17-03. |
| REV04 | **Có lỗi** | UI thiếu sao/5001/type guard đạt; server 0, 6, -1 và 5001 trả 400; foreign 403, unknown 404, absent 400. Nhưng `rating=1.5` trả 201, thành 1 sao và CLAIMED (**F17-02**); error detail lộ Java internals (**F17-04**). Expired entitlement/late completed được kiểm trong integration riêng, chưa qua UI runtime. |
| REV05 | **Đạt một phần** | Double click UI chỉ sinh một review/outbox; create replay trên cả 5 entitlement trả 409 ALREADY_REVIEWED. Submit review 5000 ký tự rồi rời khi UI còn “Đang gửi…”; quay lại thấy CLAIMED và đúng review, không POST mới. Concurrent create và recovery reads đạt trong integration; chưa cắt response sau commit trên UI. Có lỗi điều hướng/toast F17-07. |
| REV06 | **Đạt** | Chọn/upload cả JPEG, PNG, WebP, MP4, WebM → signed instruction → PUT storage → create → owner/public hiện đủ 3 ảnh + 2 video. Không gọi verify API, không submit arbitrary URL/storage key. [Owner](./e2e-reviews-evidence-2026-10-13/owner-five-media-ui.txt) |
| REV07 | **Đạt** | UI từ chối txt, ảnh 10 MiB+1, video 100 MiB+1; nhận đúng biên 10/100 MiB. Chọn 10 ảnh chỉ nhận 9; create với 9 đạt. API type/zero/negative/oversize/>9 guards đạt. Quota count: 18 được issue, lượt kế 429; quota bytes: 5×100 MiB được issue, lượt kế 429; đều có Retry-After. Quota được kiểm qua API bổ sung. |
| REV08 | **Đạt một phần** | Tạm stop MinIO: form giữ rating/text/file, hiện lỗi, chặn submit; restart → Retry → upload/create đạt. Signed upload hết hạn theo TTL thật được kiểm riêng; unattached hết hạn vào DELETE_PENDING/UNATTACHED_EXPIRED, attached vẫn ATTACHED sau deadline. Normal CORS đạt; chưa fault riêng CORS hay abort giữa PUT dài. Race abort trước PUT fail tại REV16. |
| REV09 | **Có lỗi** | Foreign/unknown cùng 409 INVALID_MEDIA_REFERENCE với cùng detail; missing object, size mismatch, MIME/signature mismatch, checksum mismatch, attached và expired đều không dùng được. Các request media invalid trên entitlement thật không consume quyền. Nhưng immutable bytes fail **F17-01**, duplicate IDs bị xử lý sai error/phase **F17-03**. |
| REV10 | **Đạt** | UI sửa lần đầu: rating/text giữ nguyên 5 media; `content=null` và `media_asset_ids=[]` gỡ media; list mới replace 9 ảnh bằng ảnh 10 MiB + video 100 MiB. Final edit_count=1; asset cũ detach/REPLACED. Content-only và rating-only giữ các trường không đổi. |
| REV11 | **Đạt một phần** | Double edit UI không sinh thêm update; không còn nút sửa; backend cả 5 review trả 409 EDIT_QUOTA_EXHAUSTED. Seed REMOVED không cho edit qua UI/API. Hidden và recovery sau lost edit response có integration/component coverage; chưa UI HIDDEN hoặc drop response sau commit. |
| REV12 | **Có lỗi** | Cuối cùng public review/PDP/Search UI cùng hiển thị **3.6/5, 5 review, 2 có media**. Content-only không thay aggregate/revision/updated_at; event `affects_aggregate=false`. Rating edit cuối hội tụ trên 3 API trong **13.324 s** tính từ submit UI, gồm thời gian dispatch tool, không phải latency thuần backend. Nhưng nhiều lần mở/retry public page bị Product timeout (**F17-08**), sau đó phục hồi. |
| REV13 | **Đạt một phần** | Signed read TTL thật 300 s: URL cũ 403, owner GET cấp URL mới 200; reload owner hiện đủ media. Owner seed REMOVED thấy trạng thái và không có nút edit/legal reason. Seed REMOVED không có media; non-APPROVED media signing/HIDDEN được kiểm bằng AdminMediaIT riêng, chưa có UI runtime fixture đó. |
| REV14 | **Đạt một phần** | Live 5 entitlement có expiry đúng completed_at+30 ngày, giữ sau reload. EntitlementIT kiểm late event, expired business window và duplicate pair. Chưa có entitlement workflow thật quá 30 ngày để kiểm UI 410/EXPIRED; không hạ production guard hoặc sửa clock/SQL để tạo pass. |
| REV15 | **Đạt một phần — integration riêng** | PrivacyIT, PrivacyConsumerIT, GuardedWriteIT và concurrency tests đạt với DB/Kafka/storage thật trong Testcontainers. Bao phủ anonymization, late completed, guard create/edit/upload/report, giữ rating/content. Chưa tạo Buyer QA mới có review từ đơn thật rồi delete account qua runtime; không chứng nhận E2E erasure của image đang chạy. |
| REV16 | **Có lỗi** | Rời create pending → re-enter CLAIMED và account switch không lộ owner detail cũ đạt. Nhưng response xin upload về sau unmount vẫn gọi storage upload; helper vẫn `send()` khi signal đã abort (**F17-06**, 2 component reproduction tests fail). |

Các ô “integration riêng” không thay cho UI end-to-end của runtime hiện tại.

## Lỗi cần xử lý

### F17-01 — P0: ghi đè media sau verification/attachment

**Tái hiện runtime:** issue asset PNG QA → PUT byte ban đầu (200) → PATCH attach vào review QA (200) → dùng lại đúng signed upload URL PUT byte khác cùng MIME/length. PUT lần hai **200**; signed GET của attached media trả byte mới, SHA-256 đổi từ `8871eeb0fd2d…` sang `3da380c7ab1a…`. Sau kiểm tra đã khôi phục byte QA ban đầu. [HTTP + hashes](./e2e-reviews-evidence-2026-10-13/immutable-1791902105352.json).

Runtime instruction không có `If-None-Match`. Tuy nhiên **source hiện tại đã thêm và ký header đó**, và reproduction với source + MinIO Testcontainers vẫn trả **200**, byte ATTACHED bị thay đổi. [2 backend reproductions](./e2e-reviews-evidence-2026-10-13/backend-boundary-repro-retry.log), [test source](./e2e-reviews-evidence-2026-10-13/ReviewBoundaryReproIT.java). Thử trực tiếp MinIO local với `If-None-Match: *` cũng được 200/200.

**Ảnh hưởng:** verification/checksum ở lúc attach không còn bảo đảm byte công khai sau đó. Cần storage thực sự enforce write-once/conditional PUT và integration test PUT lần hai sau attach. Test có sẵn `theUploadInstructionIsSingleWrite` chỉ assert header, chưa thử overwrite; không đủ đóng lỗi. Không chỉ rebuild Review rồi coi là đã sửa.

### F17-02 — P1: fractional rating bị cắt thành integer và tiêu quyền

Gửi `{"eligibility_id":"…","rating":1.5}` trên entitlement seed còn PENDING: **201**, rating **1**, APPROVED và CLAIMED. [Runtime guards](./e2e-reviews-evidence-2026-10-13/guards-1791900751780.json). Reproduction source hiện tại cũng 201/CLAIMED thay vì 400/PENDING. HTTP mapper/Integer coercion cần từ chối số không nguyên trước transaction; không chỉ kiểm 1–5 sau coercion. Review seed phát sinh bởi lỗi được giữ làm bằng chứng, không dùng làm chứng nhận completed-order chain.

### F17-03 — P1: request shape/duplicate IDs không enforce đúng runtime contract

- Upload issue kèm `author_name` ngoài schema vẫn **201**, thay vì 400 INVALID_REQUEST.
- Create trên entitlement đã claimed kèm `author_name`/`email` đi tới **409 ALREADY_REVIEWED**, thay vì reject unknown fields tại parsing. Không quan sát impersonation; alias vẫn do server sinh.
- Hai asset ID trùng nhau nhưng object chưa upload trả **409 MEDIA_NOT_VERIFIED**, thay vì 400 INVALID_REQUEST trước verification. Chưa chứng nhận duplicate valid asset sau upload.

Xem [guards2](./e2e-reviews-evidence-2026-10-13/guards2-1791902147328.json) và runtime guards. Source đã có strict unknown-field handling; running JAR khác source. Cần deploy đúng bản rồi retest runtime, gồm duplicate ID guard.

### F17-04 — P1: public validation error lộ Java internals

Rating 0/6/-1, content 5001 và media >9 trả `detail` chứa `BuyerReviewController`, signature method, DTO/constraint class và toàn bộ rejected value; thiếu field errors theo contract hiện hành. Có request 5001 ký tự bị phản chiếu cả nội dung trong error. HTTP 400/code đúng chưa đủ pass error catalog. [Runtime guards](./e2e-reviews-evidence-2026-10-13/guards-1791900751780.json).

### F17-05 — P1: completed entitlement mất snapshot biến thể

Order 770013 có `snapshot_attributes` cho QA 1–5 / Review 1–5. Nhưng 5 entitlement đều `variant_name_snapshot=null`; pending/written/create/owner cards chỉ hiện cùng “QA Review 17 Media”. Buyer không phân biệt được SKU đang đánh giá. Tên Product snapshot vẫn đúng sau đổi tên live Product; filter public dùng live SKU cũng hoạt động. Cần producer completed event điền variant từ purchase snapshot, không sửa bằng cách bắt Review phụ thuộc live catalog. [Pending UI](./e2e-reviews-evidence-2026-10-13/pending-five-ui.txt), [final DB](./e2e-reviews-evidence-2026-10-13/final-live-review-state.txt).

### F17-06 — P1: upload có thể bắt đầu sau khi rời form

Deferred `issueUpload` → unmount hook → resolve instruction: vẫn gọi `uploadToStorage` với signal đã aborted. Helper đăng ký abort listener sau khi signal đã abort, rồi vẫn gọi `xhr.send()`. Hai reproduction test source fail; đây là **component evidence**, chưa phải quan sát PUT sau unmount qua browser fault proxy. [Spec](./e2e-reviews-evidence-2026-10-13/unmount-race-repro.test.ts), [log](./e2e-reviews-evidence-2026-10-13/unmount-race-repro.log). Cần kiểm cancellation sau mỗi await và trước send, đồng thời xử lý signal đã aborted.

### F17-07 — P2: phản hồi UI sau create không nhất quán

Một số create thành công (review 1, 3, 5) vẫn ở `/reviews/new?eligibility=…` với “Bạn đã đánh giá sản phẩm này”, không chuyển owner detail/toast theo success callback; link recovery dùng được, không tạo trùng. Review 2 chuyển detail đúng. [Create UI](./e2e-reviews-evidence-2026-10-13/first-review-created-ui.txt). Khả năng liên quan invalidate eligibility làm CreateForm unmount trước callback; cần retest bằng query lifecycle thật. Ngoài ra GET owner review của Buyer khác hiển thị “Bạn không có quyền **sửa** đánh giá này” trên màn hình đọc.

### F17-08 — P1: Product dependency timeout làm public Review/PDP gián đoạn

Các lần mở/retry public Review gặp Product timeout tại BFF với budget **400 ms**; log có duration **528, 410, 425, 1192 ms**, UI trả “Thông tin sản phẩm đang tạm gián đoạn”. Có một Inventory timeout 303 ms/budget 300 ms. Sau đó PDP/public page phục hồi, Search/PDP/public UI hiển thị đúng aggregate; sự cố chưa được sửa trong lượt này. Chuẩn bị Cart cũng từng 503 PRODUCT_UNAVAILABLE rồi retry đạt. [BFF traces](./e2e-reviews-evidence-2026-10-13/pdp-dependency-errors.jsonl).

## Bằng chứng và kết quả cuối

- [197 tests có sẵn](./e2e-reviews-evidence-2026-10-13/README.md), [2 backend reproduction failures](./e2e-reviews-evidence-2026-10-13/backend-boundary-repro-retry.log), [2 frontend reproduction failures](./e2e-reviews-evidence-2026-10-13/unmount-race-repro.log).
- [Content-only neutrality](./e2e-reviews-evidence-2026-10-13/content-only-neutrality.json), [outbox flag](./e2e-reviews-evidence-2026-10-13/content-only-outbox.txt), [convergence 13.324 s](./e2e-reviews-evidence-2026-10-13/convergence-1791905064681.json).
- [Owner 5 media](./e2e-reviews-evidence-2026-10-13/owner-five-media.png), [replace boundary](./e2e-reviews-evidence-2026-10-13/edit-replace-boundary.png), [public 5 reviews](./e2e-reviews-evidence-2026-10-13/public-reviews-final.png), [Search](./e2e-reviews-evidence-2026-10-13/search-rating-final.png), [PDP](./e2e-reviews-evidence-2026-10-13/pdp-rating-final.png).
- Final Order 770013: COMPLETED/PAID. Cả 5 entitlement CLAIMED, 5 review APPROVED, edit_count=1; rating cuối theo SKU là **3,4,4,2,5**, aggregate **3.60 / 5 review / 2 có media**, 7 attachment (5 ở review đầu, 2 boundary ở review replace).
- Asset detached được queue REPLACED; unattached hết hạn được queue UNATTACHED_EXPIRED. Daily storage deletion không bị chạy sớm bằng tay; DELETE_PENDING chưa có nghĩa object đã DELETED. Review consumer và MinIO đã khôi phục healthy; consumer lag 0; phiên Buyer QA ban đầu được khôi phục.
- Giữ Product/order/reviews QA làm bằng chứng; không refund/xóa chúng. Quota fixtures chỉ issue instruction, không upload 500 MiB byte; tự hết hạn theo policy.

Các lỗi harness đã sửa/loại khỏi kết luận nghiệp vụ: Docker API version không tương thích ở lần integration đầu; tham số Maven có dấu chấm chưa quote; checkpoint đầu dùng field eligibility_id không có trong OwnerReview; lần signed-read-expiry đầu trùng outage MinIO chủ động. Snapshot harness đầu dùng sai PATCH Product: Product trả 500 do unsupported method (đáng lẽ 405); đổi tên bằng PUT đúng contract đạt. Lỗi phương thức này là phát hiện ngoài luồng Review, không phải lỗi đổi tên Product.

Các reproduction spec được lưu trong thư mục evidence, không nằm trong test discovery mặc định của ứng dụng. Không lưu token/password/client_secret/PAN/CVC hay chữ ký signed URL trong bằng chứng bàn giao.
