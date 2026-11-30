# Rà soát nguyên nhân ba lỗi Search — 15–16/10/2026

**Cập nhật 16/10: cả ba lỗi đã sửa và retest local.** Xem [báo cáo sửa, contract và bằng chứng cutover/replay](./e2e-search-fix-report-2026-10-16.md). Nội dung dưới đây giữ kết quả điều tra trước sửa.

Đối chiếu mã nguồn, API thật, dữ liệu PostgreSQL/Elasticsearch và lần reindex tự động. **F05-01 và F05-02 thuộc frontend. F05-03 thuộc pipeline full reindex của backend Search.** Không sửa/deploy mã nghiệp vụ trong lượt điều tra.

| Lỗi | Thành phần chịu trách nhiệm | Nguyên nhân |
|---|---|---|
| F05-01 — Giá âm bị bỏ qua | **Frontend** | Parser biến giá sai thành `undefined`, mất thông tin validation; request đi backend không còn tham số sai. |
| F05-02 — Breadcrumb thiếu cha | **Frontend** | Trang chỉ tìm node hiện tại rồi render Home + node đó, không dựng đường tổ tiên từ cây category. |
| F05-03 — Reindex bị chặn | **Backend Search** | Index mới không mang các tombstone cũ từ index đang phục vụ, trong khi guard so tổng document gồm cả tombstone. Hai tập dữ liệu khác nhau về vòng đời, nên bị coi là drift quá ngưỡng. |

## 1. F05-01: mất thông tin lỗi khi parse URL

Chuỗi xử lý xác nhận từ mã hiện tại:

1. `CatalogPage` nhận raw query URL và gọi `parseSearchParams()`.
2. [storefront-search.ts](../../frontend/src/lib/storefront-search.ts), hàm `price()` dòng 25: chuỗi không khớp `^\d+$` hoặc không phải safe integer đều trả `undefined`. Không phân biệt “không nhập” với “đã nhập nhưng sai”.
3. `price_min`/`price_max` ở dòng 38–39 trở thành `undefined`; `CatalogFilters` nhận giá trị này nên ô giá trống.
4. [server.ts](../../frontend/src/lib/api/server.ts), `buildUrl()` bỏ query có giá trị `undefined`; backend nhận một truy vấn không có filter giá, trả kết quả bình thường. `searchQueryString()` dùng cho phía client cũng bỏ giá trị tương tự.
5. Không có lỗi parse được truyền sang `CatalogPage`/`CatalogFilters` để hiển thị. Validation HTML `min=0` và kiểm min>max khi submit chỉ bảo vệ đường nhập form, không bảo vệ URL trực tiếp/back/reload.

Đã chạy trực tiếp **chính module TypeScript hiện tại** với `-1`, `abc`, `1.5`, `1e3`, `9007199254740992`: tất cả đều trở thành `undefined` và request query chỉ còn `in_stock=false&sort=relevance&size=20`. Giá `0` và `150000` vẫn được giữ đúng. [Kết quả parser](./e2e-search-diagnosis-evidence-2026-10-15/frontend-parser-cases.json).

**Backend validation hoạt động đúng:** kiểm lại API thật lúc `2026-10-15T16:55:24Z`, `price_min=-1` trả 400 `INVALID_QUERY_PARAMETER`, `errors[0].field=price_min`, `must not be negative`. [Response gốc](./e2e-search-diagnosis-evidence-2026-10-15/negative-price-api.json). [ProductSearchController.java](../../java/services/search-service/src/main/java/com/ecommerce/search/controller/api/ProductSearchController.java), dòng 182–190 kiểm cả giá âm và min>max.

**Vì sao test không bắt được:** [storefront.test.tsx](../../frontend/src/lib/__tests__/storefront.test.tsx), dòng 40–42 đang kỳ vọng giá âm/unsafe thành `undefined`. Test mô tả “rejects” nhưng assert thực tế là bỏ filter, không assert người dùng nhìn thấy lỗi. Chạy bộ test đúng cấu hình frontend: **9/9 pass**, bao gồm expectation này; [log](./e2e-search-diagnosis-evidence-2026-10-15/storefront-unit-results.txt).

**Hướng sửa:** frontend giữ kết quả parse theo ba trạng thái absent/valid/invalid; hiển thị lỗi của URL không hợp lệ thay vì gửi truy vấn đã bỏ filter. Bổ sung regression cho URL trực tiếp và chuyển expected test hiện tại sang hành vi có lỗi hiển thị. Không cần nới validation backend để xử lý lỗi này.

## 2. F05-02: breadcrumb chưa triển khai đường tổ tiên

[catalog-page.tsx](../../frontend/src/components/catalog/catalog-page.tsx):

- Dòng 11–13 đã tải cây category, flatten rồi `.find()` node đúng slug/id.
- [flattenCategories()](../../frontend/src/lib/storefront-search.ts), dòng 47–48 giữ node và depth, không trả ancestry path của node đã tìm.
- **Dòng 19 render cố định một link Trang chủ và một span `category?.name`.** Không có vòng lặp render parent, không có logic tìm root→leaf, không dùng depth để tạo breadcrumb.

Backend có khả năng trả cây nhiều cấp: [CategoryTreeService.java](../../java/services/search-service/src/main/java/com/ecommerce/search/service/CategoryTreeService.java) gom `parent_id` rồi tạo node `children` đệ quy. Projection fixture đã ghi cả `parent_id`, `ancestor_ids`, `ancestor_slugs`; [bằng chứng backend](./e2e-search-evidence-2026-10-15/projection-categories-1792082427330.json). UI menu từng hiện root có nhánh con trong cùng capture, còn breadcrumb thiếu cha: [DOM](./e2e-search-evidence-2026-10-15/category-renamed.txt), [ảnh](./e2e-search-evidence-2026-10-15/category-renamed.png).

**Kết luận:** với lỗi breadcrumb đã quan sát, dữ liệu phân cấp có sẵn nhưng frontend không render. Reindex/backend cache không thể tự bổ sung parent vào JSX cố định này. Cache 60 giây có thể làm tên cũ tồn tại ngắn hạn sau rename, nhưng không giải thích việc luôn thiếu toàn bộ cha.

**Vì sao test chưa bảo vệ:** test hiện tại kiểm `flattenCategories()` đi đúng thứ tự root/leaf và depth; chưa kiểm breadcrumb của `CatalogPage` với cây nhiều cấp/move. Fixture PDP trong test cũng chỉ có path một cấp; không bao phủ lỗi này.

**Hướng sửa:** tìm đường root→node từ cây category, render ancestor có link và node hiện tại ở cuối. Regression cho ít nhất ba cấp, slug/id, rename và move đổi cha. Dùng contract cây hiện có; lỗi này không đòi thêm endpoint backend.

## 3. F05-03: build và verify không nhất quán về tombstone

### Chuỗi nguyên nhân từ mã

1. Khi xóa Product/SKU, Product phát event rồi **xóa row PostgreSQL**: [ProductCommandService.java](../../java/services/product-service/src/main/java/com/platform/productservice/service/ProductCommandService.java), dòng 210–220; [SkuCommandService.java](../../java/services/product-service/src/main/java/com/platform/productservice/service/SkuCommandService.java), dòng 126–140.
2. Search không xóa vật lý ngay. [catalog_tombstone.painless](../search/schema/scripts/catalog_tombstone.painless) đặt `is_deleted=true`, giữ document/revision, tắt stock. Cửa sổ bảo vệ hiện tại là **45 ngày**; dev tắt purge. Đây là cơ chế đúng để chống event cũ hồi sinh dữ liệu.
3. Full reindex tạo index trống, export các Product/SKU **còn trong PostgreSQL** qua [CatalogExportReader.java](../../java/services/product-service/src/main/java/com/platform/productservice/service/support/CatalogExportReader.java) dòng 46–63 và [ProductRepository.java](../../java/services/product-service/src/main/java/com/platform/productservice/infrastructure/persistence/ProductRepository.java) dòng 54–63. Row đã xóa không còn trong export này; đó là đặc tính đúng của export catalog hiện tại.
4. [FullReindexJob.java](../../java/services/search-service/src/main/java/com/ecommerce/search/worker/job/FullReindexJob.java), `buildCatalog()` dòng 327–354 chỉ upsert SKU trong export. Pipeline không có bước chuyển tombstone còn trong cửa sổ bảo vệ từ index cũ sang index mới.
5. Catch-up bắt đầu từ offsets Product chụp **ngay trước export**, không replay toàn bộ lịch sử xóa. Event xóa trước watermark không được chạy lại. Hơn nữa `catalogTombstone()` không upsert khi target thiếu; replay một delete đơn lẻ cũng không tự tạo tombstone trong index trống.
6. [IndexAdmin.java](../../java/services/search-service/src/main/java/com/ecommerce/search/repository/es/IndexAdmin.java), dòng 188–189 dùng Elasticsearch `_count` **không query lọc `is_deleted`**. [ReindexVerifier.java](../../java/services/search-service/src/main/java/com/ecommerce/search/worker/job/ReindexVerifier.java), dòng 92–99 so tổng cũ/mới với ngưỡng `0.02` trong cấu hình. Tombstone chỉ có ở index cũ làm count lệch vượt 2%.
7. Guard từ chối đúng theo số liệu được đưa vào; `FullReindexJob.fail()` gọi `discard()` xóa candidate, giữ alias cũ. Request catalog-control còn pending nên `ReindexAutoStarter` retry sau 5 × debounce 2 phút = khoảng **10 phút**; mỗi lần lại dựng tập thiếu tombstone và fail tương tự.

**Trách nhiệm sửa thuộc Search backend**, ở việc mang trạng thái xóa qua reindex và định nghĩa phép so sánh count. Không phải một lỗi render hay request frontend; job do `system:catalog-control` tự chạy cũng thất bại khi không có thao tác UI.

### Đối chiếu runtime và PostgreSQL

Read-only snapshot đầu lượt điều tra: alias `products`/`products_write` vẫn trỏ `products_v1`. Index này có **121 document = 105 chưa xóa + 16 tombstone**. PostgreSQL có **106 SKU**. Trong 105 document chưa xóa không có SKU nào thừa so với DB.

Một SKU DB chưa có trong live index là `01a12fd0-107e-7b71-a879-7d9d2edf862f`, thuộc Product **DRAFT** `QA-E2E-CAT-20261012 Product`, revision 1; [row DB](./e2e-search-diagnosis-evidence-2026-10-15/db-only-sku.json). Không diễn giải đây là một Product ACTIVE bị rơi khỏi storefront. Chưa điều tra lịch sử phát event của fixture DRAFT này trong phạm vi ba lỗi.

Log tự động mới nhất đã quan sát trước khi chụp candidate trực tiếp: **121→106**, guard báo **12%**. Phép tính khớp `abs(106-121)/121 = 12,397%`. Chênh lệch ròng **15 = 16 tombstone không có trong export − 1 SKU DRAFT có thêm trong export**. Đây không phải bằng chứng export làm mất 15 SKU đang sống.

Bằng chứng: [count tổng](./e2e-search-diagnosis-evidence-2026-10-15/index-count-summary.json), [so từng SKU với DB](./e2e-search-diagnosis-evidence-2026-10-15/db-index-comparison.json), [DB SKU](./e2e-search-diagnosis-evidence-2026-10-15/product-db-skus.json), [log reindex](./e2e-search-diagnosis-evidence-2026-10-15/reindex-runtime.log). Các tombstone chụp được đều còn trong cửa sổ 45 ngày; không phải rác được phép purge ngay.

**Đã chụp trực tiếp candidate của lần reindex tự động bắt đầu lúc 00:00:52 ngày 16/10 (UTC 15/10 17:00:52), không tự trigger run:**

| Tập dữ liệu | Tổng document | Chưa xóa | Tombstone |
|---|---:|---:|---:|
| Index đang phục vụ `products_v1` | 121 | 105 | 16 |
| Candidate `products_v2` | 106 | 106 | 0 |

Đối chiếu ID: **0 SKU chưa xóa của index cũ bị thiếu ở candidate; 16 ID thiếu đều là tombstone; candidate có thêm đúng 1 SKU DRAFT đã nêu**. Như vậy đã xác nhận bằng dữ liệu hai index, không còn chỉ là giả thuyết dựa trên count. [So sánh candidate trực tiếp](./e2e-search-diagnosis-evidence-2026-10-15/live-candidate-comparison.json).

Run **`ffab73a0-f366-4002-9ff1-525e554acec7`** kết thúc lúc **00:01:45 ngày 16/10**, báo `document count drifted by 12% (121 -> 106), refusing to cut over`; candidate được backend tự xóa lúc 00:01:46, alias cũ tiếp tục phục vụ. [Log kết thúc run vừa quan sát](./e2e-search-diagnosis-evidence-2026-10-15/reindex-live-observation.log). Không thay ngưỡng, không tự trigger/cancel run.

### Vì sao lỗi ảnh hưởng rename/move category

[CategoryEventHandler.java](../../java/services/search-service/src/main/java/com/ecommerce/search/worker/handler/CategoryEventHandler.java) cập nhật node category; theo thiết kế không fan-out sửa metadata trong toàn bộ SKU bằng `_update_by_query`. SKU nhận ancestry mới qua full reindex hoặc qua một Product event tiếp theo được enrich bằng category mới.

Vì reindex không cutover, menu/cây category có thể đã đổi trong khi SKU còn ancestry cũ. Việc sửa Product sau đó làm một SKU/Product được enrich lại không chứng minh reindex đã lành. Đây giải thích liên hệ giữa blocker backend và phần SEARCH10 chưa thể chứng nhận.

### Hướng sửa và giới hạn kết luận

- Giữ tombstone/revision còn hiệu lực qua quá trình build/catch-up/cutover, gồm cả các trạng thái xóa liên quan category. Cần bảo vệ cả event cũ tới sau cutover.
- Định nghĩa và kiểm tra các tập count có thể so sánh: document catalog còn sống, tombstone được bảo vệ, SKU bổ sung từ snapshot; giữ các gate sample-diff/revision/smoke để bắt thiếu dữ liệu thật.
- Regression cần chuỗi **xóa trước watermark → reindex → cutover → phát lại upsert cũ**; kiểm không hồi sinh. Thêm test count có tombstone và một SKU được snapshot bổ sung.
- Không chỉ tăng ngưỡng drift hoặc lọc tombstone khỏi phép đếm rồi ép cutover: như vậy có thể làm job qua gate nhưng đánh mất hàng rào chống hồi sinh. Đây là rủi ro suy ra từ mã, **chưa thực hiện cutover cưỡng bức hoặc replay trên candidate** trong lượt điều tra.
- Các failure 119→108 và 120→108 trước đó đã xóa candidate, nên không thể phục hồi ảnh chụp từng document đúng thời điểm cũ. Kết luận dựa trên pipeline hiện tại, số liệu đã lưu và lần reindex tự động quan sát trực tiếp tiếp theo; không khẳng định mọi run lịch sử có cùng danh sách SKU.

## Kiểm chứng đã thực hiện

- Chạy module parser hiện tại với 8 giá trị, gọi lại API giá âm thật.
- Đọc luồng render và backend xây cây; đối chiếu screenshot/DOM/projection của fixture nhiều cấp.
- Chạy đúng bộ `storefront.test.tsx`: **9 test pass**; phát hiện expectation đang chấp nhận bỏ giá sai. Lần gọi test ban đầu từ root thiếu cấu hình alias đã được chạy lại đúng thư mục frontend; không coi lỗi harness là lỗi ứng dụng.
- Đọc PostgreSQL bằng SELECT và đọc Elasticsearch, so ID từng SKU, tombstone, count, alias; không đổi dữ liệu nghiệp vụ, không dọn tombstone, không sửa guard.

Báo cáo E2E trước điều tra: [kết quả mục 5](./e2e-search-test-report-2026-10-15.md). Tài liệu này bổ sung nguyên nhân, không đánh dấu ba lỗi đã sửa.
