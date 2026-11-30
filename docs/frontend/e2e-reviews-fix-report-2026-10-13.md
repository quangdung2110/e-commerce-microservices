# Sửa lỗi Buyer Review và upload media — 13–14/10/2026

Đã sửa **F17-01 đến F17-07**, build và triển khai lên runtime local. **F17-08 Product timeout giữ nguyên theo yêu cầu**; không thay source/config/budget Product hoặc PDP. Báo cáo [E2E ban đầu](./e2e-reviews-test-report-2026-10-13.md) được giữ như lịch sử phát hiện lỗi.

## Kết quả retest

| Lỗi | Sửa đổi | Bằng chứng |
|---|---|---|
| F17-01 — ghi đè media | Thay MinIO cũ bằng source release chính thức `RELEASE.2025-10-15T17-29-55Z`, archive ghim SHA-256; compose và Testcontainers cùng image. Review ký `If-None-Match: *`. | Integration thật: attach rồi PUT lại **412**, byte giữ nguyên; bỏ header ký bị 400/403 và không đổi byte. Runtime: PUT đầu 200, PUT lại 412, bỏ header 400; CORS preflight 204. **7 attachment cũ vẫn GET 200** sau upgrade. |
| F17-02 — rating bị cắt | HTTP mapper từ chối decimal token (kể cả 1.0) và chuỗi số với integer/long. Event mapper giữ compatibility riêng. | Source HTTP: rating 1.5 trả **400/PENDING**; numeric string/decimal size không issue asset. Runtime sai số trả 400; reviews và edit quota không thay. |
| F17-03 — unknown fields/duplicate IDs | Deploy Review source hiện hành đã có unknown-field và uniqueness guard. Bổ sung regression upload kèm actor field, duplicate asset đã upload. | Runtime extra actor/email → 400; duplicate unknown hoặc **valid uploaded asset** → 400 trước attach. Contract test xác nhận rejected upload không giữ quota asset. |
| F17-04 — Java internals trong lỗi | Deploy handler hiện hành dùng detail cố định và errors theo tên wire field; thêm case content dài chứa marker riêng. | Contract/runtime rating range, content >5000 và unknown fields trả 400; không phản chiếu content hoặc Java/Spring internals. |
| F17-05 — thiếu variant snapshot | Checkout tạo label từ attributes của purchase snapshot. Order lưu label và fallback cho line cũ thiếu label lúc completion. Không lookup live catalog. | Checkout payload/hash/contract tests; Order checkout → payment → dispatch → delivery → completed event có label. Repair **5 variant NULL** của QA order 770013 từ snapshot Order; chạy lại không có mapping cần sửa. Browser hiện đủ 5 biến thể riêng. |
| F17-06 — PUT sau unmount/abort | Truyền signal vào issue-upload; kiểm cancellation sau mỗi await; không send XHR nếu signal đã abort; thu hồi listener/controller/preview khi rời form, remove, reset hoặc đổi account. | Component tests tái hiện unmount, remove, reset, account switch và pre-aborted signal: không bắt đầu PUT muộn. |
| F17-07 — toast/navigation, sai quyền xem | Hook success callback chạy trước invalidation có thể unmount form; guard theo account của mutation và lifecycle intent. GET owner lỗi dùng câu “không có quyền xem”. | Test với **QueryClient thật**, entitlement refetch lập tức CLAIMED và pending invalidation trì hoãn: toast + replace đúng một lần. Rời form/đổi account trước response không điều hướng. Browser foreign-owner GET hiện đúng câu quyền xem. |

## Validation

**270 test khác nhau đạt** trên source cuối:

- Frontend: **56** test, bao gồm hai reproduction abort ban đầu và QueryClient lifecycle regression.
- Review: **50** unit/contract + **102** integration với PostgreSQL, Kafka, MinIO thật. Retest mở rộng HttpContractIT (**13**) và ReviewBoundaryIT (**3**) cũng đạt; hai số này đã nằm trong 102, không cộng trùng.
- Order: **31** test (19 unit + 12 CheckoutFlowIT), toàn bộ nhóm cuối đạt.
- Checkout: **31** SubmitApiTest với Redis thật và providers theo contract, bao gồm payload variant và hash không đổi.
- Frontend TypeScript `--noEmit`, lint các file Review đã sửa và **production build** đạt; đã restart container `frontend-step4` để phục vụ bundle mới.
- Hai OpenAPI đã sửa lint đạt, còn warning sẵn có về license/tag metadata và đường dẫn có thể mơ hồ; không thay route hay quyền runtime. Public GET được ghi explicit `security: []` đúng behavior anonymous hiện hành.
- CI smoke validator contract exit 0. `Test-Json` của smoke script bỏ qua example schemas có absolute `$id`, các optional CLI không nằm trên PATH; không chứng nhận toàn bộ semantic lint từ smoke. Các schema event Order/Review và response HTTP liên quan được backend integration tests validate bằng resolver thật; Redocly của hai OpenAPI được chạy riêng.

Xem [test summary](./e2e-reviews-fix-evidence-2026-10-13/test-results.txt), [runtime assertions](./e2e-reviews-fix-evidence-2026-10-13/runtime-retest.json), [snapshot repair](./e2e-reviews-fix-evidence-2026-10-13/snapshot-repair.json), [dry-run sau repair](./e2e-reviews-fix-evidence-2026-10-13/snapshot-after.json), [card UI](./e2e-reviews-fix-evidence-2026-10-13/written-variants.png) và [quyền xem UI](./e2e-reviews-fix-evidence-2026-10-13/foreign-owner-read.png).

[Checkpoint dữ liệu cuối](./e2e-reviews-fix-evidence-2026-10-13/final-data-state.json) và [runtime services](./e2e-reviews-fix-evidence-2026-10-13/runtime-services.txt) xác nhận trạng thái sau deploy.

Lỗi setup test Order đầu tiên thiếu dispatch nên delivery guard từ chối 409; thêm dispatch đúng workflow và chạy lại toàn bộ nhóm 31 đạt. Probe bỏ signed header ban đầu kỳ vọng 403; MinIO trả **400**, vẫn từ chối request và giữ byte, nên sửa assertion theo provider-neutral 400/403. Đây là sửa setup/assertion test, không hạ business guard.

## Runtime và dữ liệu

MinIO volume đã được backup trước upgrade và giữ nguyên khi recreate container. Các upload instruction cũ đều hết hạn trước khi nâng: max expiry `2026-10-13T15:45:24.504647Z`, upgrade sau `16:45Z`. Chỉ Review/Order/Checkout/MinIO và frontend được rebuild/restart. Không reset offset Kafka, không phát completed event giả, không tạo/thanh toán đơn mới trong lượt sửa.

Repair QA là **sửa metadata**, không phải bằng chứng tạo entitlement E2E mới: chỉ cập nhật variant NULL của 5 entitlement đúng buyer/order/product/SKU từ order COMPLETED đã có. Quyền vẫn CLAIMED, mỗi review edit_count=1; expiry vẫn giữ 30 ngày, aggregate vẫn 3.60/5 reviews/2 có media. Script có dry-run mặc định và điều kiện NULL/owner khi apply, không ghi review/rating/outbox. Các asset issue cho runtime overwrite test chưa attach tự đi theo cleanup policy.

Race/callback được chứng minh bằng component/QueryClient tests; overwrite **sau attach** bằng isolated integration thật, runtime overwrite bằng asset chưa attach. Không nhận chúng là lượt UI create mới từ đơn mới. Các nhánh E2E còn thiếu của báo cáo đầu (30 ngày thật, privacy deletion từ đơn mới, lost-response fault, HIDDEN UI, pagination >20) vẫn giữ **Đạt một phần** trong checklist.

## Tài liệu và contract đã cập nhật

- [Review HTTP OpenAPI](../../contracts/http/review/v1/openapi.yaml), [README](../../contracts/http/review/v1/README.md): strict numeric tokens, unknown-field/errors, signed conditional upload semantics.
- [Order submission OpenAPI](../../contracts/http/order/internal/v1/openapi.yaml), [completed event schema](../../contracts/events/order/v1/schemas/order-completed.schema.json): label từ purchase snapshot và legacy fallback.
- [Checkout mapping](../checkout/interfaces.md), [Order interfaces](../order/interfaces.md), [ADR-022](../order/decisions/ADR-022-purchase-variant-snapshot-fallback.md) cập nhật ADR-020 item 2.
- Review [interfaces](../review/interfaces.md), [development](../review/development.md), [operations](../review/operations.md): storage image build prerequisite, upgrade/TTL và null-only snapshot repair.

**Còn mở: F17-08 Product/PDP timeout**, đúng phạm vi được loại khỏi lượt sửa này.
