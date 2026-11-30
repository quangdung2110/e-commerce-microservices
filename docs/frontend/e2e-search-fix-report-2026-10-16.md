# Sửa ba lỗi Search F05-01–03 — 16/10/2026

**Đã sửa cả ba lỗi và xác nhận bản local đang chạy có bản sửa.** Full reindex thật đã COMPLETED; rename/move category hội tụ mà không cập nhật Product; deletion guard vẫn chặn event cũ sau cutover. Tài liệu và OpenAPI liên quan đã cập nhật.

[Tóm tắt kiểm chứng bằng máy](./e2e-search-fix-evidence-2026-10-16/verification-summary.json) đối chiếu kết quả test, cutover, replay, artifact và cleanup từ bằng chứng gốc.

## Thay đổi và kết quả

| Lỗi | Thay đổi | Retest |
|---|---|---|
| F05-01 P1 — URL giá sai bị bỏ qua | Phân biệt giá không nhập với giá sai; CatalogPage không gọi Search khi URL giá sai, hiện thông báo và giữ giá raw trong form để sửa. Kiểm cả min>max từ URL. | Local `/search?in_stock=false&price_min=-1`, `abc`, giá unsafe, min>max đều hiện “Khoảng giá không hợp lệ”, 0 card; `price_min=0` trả 20 card trang đầu bình thường. [HTML/HTTP](./e2e-search-fix-evidence-2026-10-16/http-prices.json) |
| F05-02 P2 — Breadcrumb thiếu cha | Tìm đường root→node từ cây category, render link cho từng ancestor và `aria-current=page` cho node hiện tại. | Fixture ba cấp hiện Trang chủ / Gốc A / Nhánh / Lá; sau rename/move hiện Gốc B / Nhánh / Lá Đổi tên, có link cha đúng. [Trước](./e2e-search-fix-evidence-2026-10-16/http-breadcrumb-before.json), [sau](./e2e-search-fix-evidence-2026-10-16/http-breadcrumb-after.json) |
| F05-03 P1 — Reindex mất tombstone và count drift | Copy tombstone SKU/Category trước build và tại VERIFY; PIT + keyset đầy đủ sort values, bulk throttle/retry, giữ revision/`deleted_at`. Count guard so `is_deleted=false`, vẫn ngưỡng 2%; timeout/shard/item failure chặn cutover. | Reindex thật `0d939716-248f-47bc-bec9-a0d6ba254265` COMPLETED. Giữ đủ 16 tombstone SKU và 9 category; phát lại 6 event ACTIVE revision 2 không đổi tombstone. [Kết quả run](./e2e-search-fix-evidence-2026-10-16/reindex-result.json), [cutover](./e2e-search-fix-evidence-2026-10-16/cutover-summary.json), [replay](./e2e-search-fix-evidence-2026-10-16/replay-result.json) |

Code chính: [parser/path](../../frontend/src/lib/storefront-search.ts), [CatalogPage](../../frontend/src/components/catalog/catalog-page.tsx), [form giá](../../frontend/src/components/catalog/catalog-filters.tsx), [ReindexTombstoneTransfer](../../java/services/search-service/src/main/java/com/ecommerce/search/worker/job/ReindexTombstoneTransfer.java), [verifier](../../java/services/search-service/src/main/java/com/ecommerce/search/worker/job/ReindexVerifier.java), [script chuẩn](../search/schema/scripts/reindex_tombstone_copy.painless).

## Chứng minh category-only hội tụ qua reindex

Đã tạo fixture riêng `s5fix-1792112180891`: Gốc A → Nhánh → Lá, thêm Gốc B; một Product ACTIVE/1 SKU giá 123.456₫, catalog revision 2. Đợi category projection có cây đúng trước khi tạo Product để không trộn với race enrichment ban đầu.

Sau đó chỉ rename Lá/slug và move Nhánh sang Gốc B, **không sửa Product/SKU**:

| Kiểm tra | Trước reindex sau move | Sau reindex |
|---|---:|---:|
| Browse Gốc A với q fixture, `in_stock=false` | 1 | 0 |
| Browse Gốc B với cùng query | 0 | 1 |
| Product catalog revision | 2 | 2 |

Run bắt đầu **07:58:15**, hoàn tất **07:59:10 ngày 16/10, UTC+7**; export 13 category, 41 Product, 23 stock snapshot, 6 rating aggregate; catch-up lag 0, failure null. [API log](./e2e-search-fix-evidence-2026-10-16/api.jsonl) lưu request/response và ETag, không lưu access token/password.

Tombstone Product/Category được đối chiếu từng ID: vẫn `is_deleted=true`, revision không giảm, `deleted_at` không đổi. Sau cutover phát lại hai lần ba event ACTIVE thật của fixture cũ; cả ba SKU vẫn tombstone revision 9/10/10. [Trước replay](./e2e-search-fix-evidence-2026-10-16/before-replay.json), [sau replay](./e2e-search-fix-evidence-2026-10-16/after-replay.json), [consumer lag 0](./e2e-search-fix-evidence-2026-10-16/consumer-lag-after-replay.txt).

## Kiểm tra tự động và bản đang chạy

| Kiểm tra | Kết quả |
|---|---|
| Toàn frontend | **395/395 pass** ở lượt cuối giới hạn 2 worker. [JSON](./e2e-search-fix-evidence-2026-10-16/frontend-tests.json) |
| Regression Search trực tiếp | 24 test trong storefront/parser, CatalogPage và CatalogResults pass, đã nằm trong tổng frontend. Bao gồm không gọi Search khi giá sai, ba cấp, rename/move/slug 404. |
| Backend unit | **222 test pass**. [Kết quả](./e2e-search-fix-evidence-2026-10-16/backend-unit-results.txt) |
| Backend integration ES/Kafka thật | 10 case đã chạy: 9 pass ở lượt đầu, ca resume hết lease thêm lần nữa khiến expectation `1` nhận `2`. Sau tăng **lease của test** từ 6→30 giây, chạy lại ca resume và nhánh tombstone: **2/2 pass**. Không thay lease production 2 phút. [Lượt đầu](./e2e-search-fix-evidence-2026-10-16/backend-integration-first.log), [rerun](./e2e-search-fix-evidence-2026-10-16/backend-integration-retry.log) |
| TypeScript/lint | `tsc --noEmit --incremental false` và ESLint các file Search thay đổi đạt. |
| Production frontend | Build thành công, TypeScript đạt, tạo đủ 38 trang static. Font download có TLS retry ban đầu rồi phục hồi. [Build log](./e2e-search-fix-evidence-2026-10-16/frontend-build.log) |
| Contract validation | `validate-contracts.ps1` đạt; runner có cảnh báo công cụ optional và một số JSON Schema `$id` không được `Test-Json` resolve. Không ghi đây là strict lint đầy đủ. [Log](./e2e-search-fix-evidence-2026-10-16/contracts-validation.log) |

Integration ép `export-page-size=1` để scan nhiều trang PIT; kiểm deletion trước watermark, deletion trong build, Category tombstone, copy lặp/older revision không đổi timestamp, alias cutover, và upsert cũ qua live writer. Guard vẫn chặn export có revision cũ và unit test vẫn chặn mất 10% catalog chưa xóa.

Build/test backend được tách vào `.tools/search-fix-build-20261016` để tránh tranh chấp target với chat khác đang deploy. Docker Desktop cần pin API `1.44` trong runner Testcontainers; timeout startup ES của test tăng lên 3 phút. Các lỗi khởi tạo Docker/ES trước đó không được tính là lỗi business hoặc test pass.

Bản local do đợt deploy dùng chung đã chứa bản sửa: **6 class backend và script copy trong JAR được đối chiếu SHA-256 trùng bản đã test**. [Artifact match](./e2e-search-fix-evidence-2026-10-16/runtime-artifact-match.json). Không cần thêm lần restart ghi đè deploy của chat khác. Frontend đang chạy trả HTML đúng nhánh mới trên cổng 3000.

Lượt chạy toàn frontend ban đầu dưới tải build đồng thời có 6 timeout/async failure; chạy lại riêng tuần tự 69 test đều đạt, sau đó chạy lại toàn bộ với 2 worker đạt 395/395. Những fixture Cart/PDP/typecheck đang thay đổi ở chat khác được giữ nguyên; lượt sửa này không ghi đè chúng.

## Tài liệu và contract đã đồng bộ

- [ADR-026](../search/decisions/ADR-026-reindex-preserves-tombstones.md) và [danh sách ADR](../search/decisions/README.md).
- [Workflow reindex](../search/workflows.md), [ràng buộc dữ liệu](../search/data.md), [runbook](../search/operations.md), [hướng dẫn test](../search/development.md), [danh mục script](../search/schema/scripts/README.md).
- [Search v2 OpenAPI](../../contracts/http/search/v2/openapi.yaml) và [contract changelog](../../contracts/CHANGELOG.md): mô tả bảo toàn deletion guard, count chưa xóa và fail-closed khi copy/count không đầy đủ. Không thêm field/status, không đổi Product/Inventory/Review schema.

## Dọn dữ liệu và giới hạn xác nhận

Product/SKU và cả bốn category fixture mới đã xóa bằng API nghiệp vụ; query fixture về 0. Không nhập tồn trong lượt này, không tạo đơn/đổi giỏ hoặc sửa fixture của chat khác. Giữ tombstone theo thiết kế.

**Giới hạn browser:** công cụ CUA lỗi `failed to write kernel assets ... path specified` sau khi môi trường khởi động lại; reset runner vẫn lỗi. Retest frontend sau sửa dùng HTTP/HTML từ app thật (đã chọn nội dung main sau SSR streaming), component regression và production build. **Không ghi nhận đã lặp click/back hoặc kiểm ảnh giao diện qua browser sau bản sửa này.** Bằng chứng UI tương tác trước sửa vẫn ở [báo cáo E2E gốc](./e2e-search-test-report-2026-10-15.md).

I05-02 Gateway 503 thoáng qua ở báo cáo gốc là vấn đề riêng; lượt sửa ba lỗi này không tự đóng điều tra availability đó. SYS03/SYS06/J12 cũng không tự được chứng nhận trọn luồng chỉ từ kết quả reindex ở mục 5.
