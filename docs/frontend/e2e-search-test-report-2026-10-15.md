# E2E mục 5 — Trang chủ, tìm kiếm và danh mục — 15/10/2026

**Cập nhật 16/10: F05-01/F05-02/F05-03 đã sửa và retest local**, gồm reindex COMPLETED và replay không hồi sinh. Xem [báo cáo sửa và giới hạn browser sau sửa](./e2e-search-fix-report-2026-10-16.md); nội dung dưới đây là lịch sử E2E trước sửa.

Đã chạy SEARCH01–SEARCH12 và test lại các mục trước đây chỉ đạt một phần. **10 mục đạt các nhánh đã kiểm tra; SEARCH06 có lỗi validation; SEARCH10 có lỗi breadcrumb và bị chặn ở việc chứng nhận hội tụ qua reindex. Chưa thể xác nhận toàn bộ mục 5 đạt.** Không sửa mã nghiệp vụ trong lượt này.

Hai lỗi frontend xác nhận được: **F05-01 P1** (F01 cũ, còn tái hiện) và **F05-02 P2**. Một blocker vận hành xác nhận được: **F05-03 P1**, reindex liên tục thất bại ở count-drift guard. Ngoài ra có một response Gateway 503 thoáng qua, ghi riêng ở I05-02.

**Bổ sung sau điều tra 15–16/10:** đã xác định hai lỗi đầu thuộc frontend; lỗi reindex thuộc backend Search. Chụp trực tiếp current/candidate xác nhận index mới thiếu tombstone cũ trong khi guard đếm cả tombstone; không thiếu SKU chưa xóa của index cũ. Xem [báo cáo nguyên nhân và bằng chứng hai index](./e2e-search-root-cause-report-2026-10-15.md). Các phần bên dưới giữ lại kết quả tại thời điểm E2E trước điều tra; chưa sửa lỗi.

[Tóm tắt số liệu từ bằng chứng gốc](./e2e-search-evidence-2026-10-15/verification-summary.json) gồm reindex, cursor, boundary, PIT thêm Product, response 503/404 và cleanup.

## Môi trường, cách chạy và giới hạn bằng chứng

- Storefront thật: `http://localhost:3000`; phiên anonymous riêng ở `http://127.0.0.1:3000`. Gateway/backend thật: `http://localhost:8088`.
- Ngày chạy 15/10/2026, múi giờ UTC+7; có hai đợt kiểm tra khoảng 22:07–22:30 và 23:39–23:47. Timestamp JSON/JSONL dùng UTC.
- Duyệt, tìm kiếm, filter, suggestion, tải thêm, điều hướng PDP và trạng thái lỗi được kiểm bằng trình duyệt. Tạo/sửa/xóa fixture, nhập/hoàn tác tồn, kiểm cursor/PIT, đọc projection và phát lại event dùng API/Kafka bổ sung; **không coi các mutation API này là kiểm thử UI quản trị**.
- Fault autocomplete và tải thêm dùng proxy QA riêng `127.0.0.1:3015`, trì hoãn response hoặc trả HTTP 504 có kiểm soát. Đây là bằng chứng phục hồi frontend; **không phải bằng chứng đã gây timeout hoặc shard failure thật trong Elasticsearch**. Không dừng Elasticsearch để fault vì stack đang được dùng chung.
- Một chat khác đang deploy ở đầu lượt chạy; người dùng đã xác nhận deploy hoàn tất. Home, suggestion và PDP lỗi trong giai đoạn deploy đã được kiểm lại. Dữ liệu toàn hệ thống vẫn có thể thay đổi bởi chat khác, nên các mốc tổng 31/33/34 là snapshot tại từng lần kiểm tra.
- Nguồn expected: [checklist mục 5](./e2e-test-checklist.md), [Search workflow](../search/workflows.md), [Search domain](../search/domain.md), [contract Search v2](../../contracts/http/search/v2/openapi.yaml). Contract gộp timeout/shard failure vào `504 SEARCH_TIMEOUT`; lượt này chỉ kiểm UI qua fault 504, không chứng nhận nhánh phát sinh lỗi shard ở backend.

## Kết quả từng mục

| ID | Kết quả | Thao tác và kết quả quan sát | Bằng chứng chính |
|---|---|---|---|
| SEARCH01 | **Đạt** | Home anonymous và logged-in tải được. Có 8 card mới nhất và 1 card khuyến mãi; “Xem tất cả” mới nhất mở `sort=newest&in_stock=false`, khuyến mãi mở `has_promotion=true`. Terra X1 bán 10.990.000₫, base 12.990.000₫, badge 15%. Điều hướng danh mục hoạt động, không buộc login. | [Home](./e2e-search-evidence-2026-10-15/home-after-deploy.txt), [anonymous](./e2e-search-evidence-2026-10-15/home-anonymous.txt), [mới nhất](./e2e-search-evidence-2026-10-15/home-newest-navigation.txt), [khuyến mãi](./e2e-search-evidence-2026-10-15/home-promotion-navigation.txt) |
| SEARCH02 | **Đạt** | `điện thoại`, `dien thoai`, `ĐIỆN THOẠI` cùng 7 kết quả. Query rỗng trả danh sách; query không khớp và `<>%&?` trả empty state hợp lệ. URL encode đúng; back/forward/reload phục hồi query và kết quả. | [Ma trận query](./e2e-search-evidence-2026-10-15/query-matrix.json), [back](./e2e-search-evidence-2026-10-15/query-back.txt), [forward/reload](./e2e-search-evidence-2026-10-15/query-forward-reload.txt) |
| SEARCH03 | **Đạt — test lại mục một phần** | Có suggestion thật cả PRODUCT và CATEGORY. Chọn đều dùng text làm `q`, không suy link entity từ type. Prefix 1 ký tự đóng dropdown. Response `QA` trễ 1.800 ms không đè kết quả `Điện` mới. Suggestion 504 không chặn Enter submit tìm `Terra`. | [PRODUCT](./e2e-search-evidence-2026-10-15/suggestion-product-selected.txt), [CATEGORY](./e2e-search-evidence-2026-10-15/suggestion-category-selected.txt), [response cũ](./e2e-search-evidence-2026-10-15/suggestion-stale-response.txt), [submit khi lỗi](./e2e-search-evidence-2026-10-15/suggestion-error-submit.txt), [proxy log](./e2e-search-evidence-2026-10-15/proxy-requests.jsonl) |
| SEARCH04 | **Đạt — test lại mục một phần** | Fixture 3 SKU chỉ sinh 1 card/Product; stock/price/facet thay đúng SKU đại diện. Sort giảm vẫn lấy SKU rẻ nhất đủ điều kiện. Kiểm bổ sung Product có ảnh SKU khác nhau: link SKU, giá và ảnh cùng đại diện; markdown Terra có giá/badge đúng. Chi tiết ở bảng dưới. | [Red](./e2e-search-evidence-2026-10-15/fixture-all-red-final.txt), [Blue còn hàng](./e2e-search-evidence-2026-10-15/fixture-stock-blue-final.txt), [price + sort giảm](./e2e-search-evidence-2026-10-15/fixture-price-desc-blue-final.txt), [Green](./e2e-search-evidence-2026-10-15/fixture-green-300-final.txt), [ảnh/SKU/PDP](./e2e-search-evidence-2026-10-15/gallery-representatives.json) |
| SEARCH05 | **Đạt** | Click card Terra có `?sku=` chọn đúng 128GB/Đen trên PDP, đổi Bạc được; back giữ query/category/price/sort. Card Gallery sau lọc Đen chọn đúng SKU 200.003₫, PDP tạm hết hàng và không cho thêm giỏ. | [PDP](./e2e-search-evidence-2026-10-15/pdp-after-deploy.txt), [đổi SKU](./e2e-search-evidence-2026-10-15/pdp-other-sku.txt), [back](./e2e-search-evidence-2026-10-15/pdp-back.txt), [Gallery settled](./e2e-search-evidence-2026-10-15/gallery-representatives.json) |
| SEARCH06 | **Có lỗi P1 F05-01** | Category Điện thoại + giá từ 9 triệu + OR(Đen, Xanh) AND brand Terra trả 3 card, giá tăng 10,99 / 18,49 / 25,99 triệu; sort giảm đảo đúng và reload giữ filter. Nhánh promo có kết quả thật; đổi filter/sort tạo danh sách mới. Form min > max hiện lỗi, giữ URL. **URL `price_min=-1` bị bỏ qua âm thầm**, retest cuối vẫn lỗi. | [OR/AND](./e2e-search-evidence-2026-10-15/filter-or-and-settled.txt), [sort/reload](./e2e-search-evidence-2026-10-15/filter-reload.txt), [min > max](./e2e-search-evidence-2026-10-15/price-reversed-form.txt), [giá âm cuối lượt](./e2e-search-evidence-2026-10-15/invalid-negative-price-final.txt) |
| SEARCH07 | **Đạt — test lại mục một phần** | Mặc định loại SKU thiếu projection tồn; `in_stock=false` cho xuất hiện. Nhập 5 Blue làm Blue được chọn ở tìm kiếm mặc định. Hoàn tác đủ 5 đơn vị: default query fixture về 0, all-stock vẫn có 1 card Blue 200.000₫. PDP Gallery kiểm riêng OUT_OF_STOCK, nút thêm giỏ bị vô hiệu hóa. | [Blue có tồn](./e2e-search-evidence-2026-10-15/fixture-stock-blue-final.txt), [hết tồn/default](./e2e-search-evidence-2026-10-15/stock-depleted-default.txt), [hết tồn/all](./e2e-search-evidence-2026-10-15/stock-depleted-all.txt), [Gallery PDP](./e2e-search-evidence-2026-10-15/gallery-representatives.json) |
| SEARCH08 | **Đạt — test lại mục một phần** | UI tải hết 20+11 rồi ở snapshot khác 20+13, không trùng Product và hết nút tải thêm. API kiểm trang đầy với size=total và size=1/q một Product: không phát cursor thừa. Sửa tên Product, đợi fresh query hội tụ rồi đọc PIT cũ: 20+14, 34 ID duy nhất, total ổn định. **Tạo/activate Product trong PIT mới**: fresh query thấy Product mới, PIT cũ vẫn đúng 20+13=33 ID, không chứa Product mới. | [UI 33](./e2e-search-evidence-2026-10-15/pagination-33-final.txt), [PIT sửa](./e2e-search-evidence-2026-10-15/pit-stable.json), [PIT thêm](./e2e-search-evidence-2026-10-15/pit-insert.json), [boundary/API log](./e2e-search-evidence-2026-10-15/fixture-api.jsonl) |
| SEARCH09 | **Đạt trong phạm vi cursor thật + fault frontend** | Tamper cursor và dùng lại cursor sau đổi filter đều `400 INVALID_CURSOR`. Để PIT hết hạn tự nhiên >158 giây rồi tải thêm: báo kết quả hết hạn, giữ 20 card cũ; “Thử lại” tải trang đầu mới và tiếp tục đủ 33. Fault 504 khi tải thêm giữ card cũ, báo chậm, retry sau phục hồi tải đủ 33; không biến lỗi thành empty state. Chưa gây shard failure thật. | [API cursor](./e2e-search-evidence-2026-10-15/api-audit.json), [expiry UI](./e2e-search-evidence-2026-10-15/cursor-expired-ui.txt), [phục hồi](./e2e-search-evidence-2026-10-15/cursor-recovery-ui.txt), [504](./e2e-search-evidence-2026-10-15/cursor-timeout-ui.txt), [retry 504](./e2e-search-evidence-2026-10-15/cursor-timeout-recovery.txt) |
| SEARCH10 | **Có lỗi / bị chặn một phần** | Đã tạo cây 2 cấp, browse cha/lá/rỗng; đổi name/slug, move sang cha khác, xóa category rỗng. Slug cũ và category đã xóa trả 404; cây category phản ánh parent mới. **Breadcrumb thiếu cha (F05-02)**. Full reindex do catalog-control tự chạy thất bại lặp lại ở guard (F05-03), nên chưa chứng nhận hội tụ category-only trên SKU qua cutover thành công. | [category renamed](./e2e-search-evidence-2026-10-15/category-renamed.txt), [empty](./e2e-search-evidence-2026-10-15/category-empty.txt), [slug cũ](./e2e-search-evidence-2026-10-15/category-old-slug.txt), [đã xóa](./e2e-search-evidence-2026-10-15/category-deleted.txt), [API/reindex](./e2e-search-evidence-2026-10-15/fixture-api.jsonl) |
| SEARCH11 | **Đạt trong các nhánh đã nêu** | Đổi descriptor, đợi quá cache 60 giây: UI hiện “Sắc màu đã đổi…”. 3 SKU/1 Product không nhân count: mỗi option Blue/Green/Red ≈1 Product. Mapping required→optional thành công; thêm mapping chưa có value không sinh nhóm facet rỗng, gỡ được. Xóa mapping còn được SKU sử dụng trả `409 ATTRIBUTE_IN_USE` đúng bảo vệ schema. Option label dùng giá trị theo contract hiện tại. | [UI nhãn/count](./e2e-search-evidence-2026-10-15/category-renamed.txt), [mapping/descriptor requests](./e2e-search-evidence-2026-10-15/fixture-api.jsonl) |
| SEARCH12 | **Đạt** | Inactivate Red: Search chuyển Blue 200.000₫, PDP hiện hành bỏ Red. Hide Product: search mới 0; card của snapshot cũ click vào PDP 404. Show lại, xóa Red, phát lại event ACTIVE cũ revision 2 hai lần/SKU; Red vẫn tombstone revision 9. Xóa Product rồi phát lại 6 message: Search 0, PDP cuối 404; tombstone Red/Blue/Green giữ revision 9/10/10, consumer lag 0. | [inactive](./e2e-search-evidence-2026-10-15/sku-inactive-search.txt), [hide/search](./e2e-search-evidence-2026-10-15/hidden-new-search.txt), [card cũ/PDP](./e2e-search-evidence-2026-10-15/hidden-old-snapshot-pdp.txt), [replay SKU](./e2e-search-evidence-2026-10-15/replay-after-sku-delete.json), [replay Product](./e2e-search-evidence-2026-10-15/replay-after-product-delete.json), [projection cuối](./e2e-search-evidence-2026-10-15/projection-products-1792082527157.json), [PDP cuối](./e2e-search-evidence-2026-10-15/deleted-product-pdp.txt) |

“Đạt” trong báo cáo xác nhận các thao tác đã ghi và có bằng chứng; không mở rộng thành kiểm thử tải, mọi browser/viewport, mọi tổ hợp filter hoặc UI Admin.

### Đối chiếu SKU đại diện

Fixture chính `qa-search-s5-1792077231058`: Red 100.000₫, Blue 200.000₫, Green 300.000₫; chỉ Blue được nhập tồn 5 đơn vị trong giai đoạn kiểm tra.

| Điều kiện | Card quan sát |
|---|---|
| `in_stock=false`, không hạn chế giá/màu | 1 card Red, 100.000₫ |
| Default chỉ còn hàng | 1 card Blue, 200.000₫ |
| `in_stock=false`, `price_min=150000`, `sort=price_desc` | 1 card Blue, 200.000₫; không lấy Green chỉ vì sort giảm |
| `in_stock=false`, facet Green | 1 card Green, 300.000₫ |
| Sau Red INACTIVE | 1 card Blue, 200.000₫; Red không còn trong PDP catalog hiện hành |
| Sau hoàn tác 5 tồn Blue | Default 0; all-stock 1 card Blue 200.000₫ |

Kiểm đọc bổ sung fixture có sẵn `QA PDP 6 Gallery` (không sửa dữ liệu của chat khác): mặc định all-stock chọn Xanh 100.001₫, ảnh `sku-10.png`; facet Đen chọn 200.003₫, ảnh `product-20.png`, link mang đúng SKU Đen. Search diễn đạt boolean stock false là “Chưa xác nhận còn hàng”; PDP xác nhận “Tạm hết hàng”. [JSON ghi card và nội dung PDP đã ổn định](./e2e-search-evidence-2026-10-15/gallery-representatives.json).

## Lỗi và blocker cần xử lý

### F05-01 — P1 — Giá không hợp lệ trên URL bị bỏ qua âm thầm

**Trạng thái:** còn tái hiện, cùng lỗi F01 từ 11/10; không đóng lỗi sau deploy.

**Tái hiện:** mở `http://localhost:3000/search?in_stock=false&price_min=-1`, đợi danh sách tải xong. Lần retest cuối vẫn hiện **33 sản phẩm phù hợp**, 20 card trang đầu; ô giá tối thiểu trống và không có thông báo validation, URL vẫn chứa `price_min=-1`.

**Expected:** báo tham số giá không hợp lệ và hướng dẫn sửa, tránh biểu diễn đây là một truy vấn hợp lệ đã áp bộ lọc. **Actual:** frontend bỏ giá âm trước khi gửi Search. Gọi trực tiếp `/api/v2/search/products?in_stock=false&price_min=-1` trả **400 `INVALID_QUERY_PARAMETER`**, detail `must not be negative`.

**Ảnh hưởng:** link chia sẻ/back/reload có thể hiển thị tập kết quả rộng hơn ý định mà người dùng không biết filter bị loại. Form min > max đã báo lỗi đúng; điều đó không bảo vệ URL trực tiếp.

**Điểm mã xác nhận:** [storefront-search.ts](../../frontend/src/lib/storefront-search.ts), hàm `price()` dòng 26–29 trả `undefined` khi không khớp số nguyên không âm; `parseSearchParams()` dùng kết quả đó ở dòng 38–39. Chưa sửa mã.

**Bằng chứng:** [UI cuối lượt](./e2e-search-evidence-2026-10-15/invalid-negative-price-final.txt), [ảnh UI](./e2e-search-evidence-2026-10-15/invalid-negative-price-final.png), [API audit, entry `negative`](./e2e-search-evidence-2026-10-15/api-audit.json).

### F05-02 — P2 — Breadcrumb danh mục nhiều cấp thiếu tổ tiên

**Trạng thái:** xác nhận trên UI và mã render.

**Tái hiện:** tạo root → leaf; mở `/c/qa-search-leaf-s5-1792077231058-renamed?in_stock=false` khi fixture còn tồn tại. Category API/menu thể hiện leaf nằm dưới root, trang trả 1 Product. Breadcrumb chỉ có **Trang chủ / QA Search leaf … Đổi tên**.

**Expected:** `Trang chủ / QA Search root … / QA Search leaf … Đổi tên`, cha có link để quay lên; sau move phải phản ánh đường dẫn cha mới. **Actual:** danh mục cha không xuất hiện trong breadcrumb.

**Ảnh hưởng:** mất ngữ cảnh phân cấp và đường quay về cha, đặc biệt khi vào trực tiếp leaf hoặc sau move. Fixture đã dọn; để tái hiện lại cần tạo cây 2 cấp mới.

**Điểm mã xác nhận:** [catalog-page.tsx](../../frontend/src/components/catalog/catalog-page.tsx), dòng 19 chỉ render Home và `category?.name`; không dựng đường tổ tiên từ cây category.

**Bằng chứng:** [DOM](./e2e-search-evidence-2026-10-15/category-renamed.txt), [ảnh](./e2e-search-evidence-2026-10-15/category-renamed.png), các request `create leaf`/move trong [API log](./e2e-search-evidence-2026-10-15/fixture-api.jsonl).

### F05-03 — P1 — Full reindex không cutover, chặn chứng nhận hội tụ category

**Trạng thái:** blocker runtime tái diễn; **chưa xác định nguyên nhân gốc của chênh lệch document**. Guard từ chối cutover là hành vi bảo vệ đúng; báo cáo không kết luận guard phải bị bỏ qua.

**Chuỗi quan sát:** thay category/rename/move qua API → catalog-control yêu cầu full reindex → export/catch-up hoàn tất → `FAILED / REINDEX_FAILED` khi kiểm document count. Chạy tự động lặp khoảng 10 phút vẫn thất bại, không chỉ một lỗi trong thời điểm deploy.

| Run | Giờ kết thúc UTC+7 | Kết quả |
|---|---|---|
| `e5473622-1fbf-4476-9b3b-8fde5a21167a` | 22:21:49 | `document count drifted by 9% (119 -> 108), refusing to cut over` |
| `56284741-363e-4057-aaae-29e2d4cae909` | 23:31:45 | `document count drifted by 10% (120 -> 108), refusing to cut over` |

Run sau export **12 category, 41 Product, 24 stock snapshot, 6 rating aggregate**, catch-up lag **0**, vẫn không qua guard. Các lần 22:31, 22:41, 22:51, 23:01, 23:11, 23:21 cũng có cùng lỗi 10% trong lịch sử đọc lúc 23:40.

**Expected:** reindex hoàn tất với kiểm chứng hợp lệ, cutover rồi category-only rename/move hội tụ vào SKU search projection. **Actual/ảnh hưởng:** không có cutover thành công trong lượt kiểm tra; không thể xác nhận SEARCH10 sau reindex. Cây category mới có thể đã hiện trong khi Product được tìm theo ancestry cũ, tạo nguy cơ browse cha/lá thiếu hoặc sai tập sản phẩm.

Quan sát phụ trong giai đoạn tạo fixture/deploy: q tìm ra 1 Product nhưng browse root/leaf trả 0; SKU projection thiếu metadata category trong hơn 3 phút. Một Product update sau đó đã bổ sung ancestry/path. Sau move, metadata cũng được thấy sau Product update tiếp theo. **Không dùng việc Product update làm bằng chứng reindex đã chạy thành công**; race tạo category/Product và deploy là yếu tố gây nhiễu, chưa đủ kết luận lỗi độc lập ở consumer.

**Điểm điều tra:** [ReindexVerifier.java](../../java/services/search-service/src/main/java/com/ecommerce/search/worker/job/ReindexVerifier.java) dòng 93–99 so count current/candidate; [IndexAdmin.java](../../java/services/search-service/src/main/java/com/ecommerce/search/repository/es/IndexAdmin.java) dòng 188 đếm toàn bộ document. Cần đối chiếu tập document, tombstone, orphan và eligibility giữa hai index để giải thích 120→108. Đây là hướng điều tra, chưa phải nguyên nhân được chứng minh. Không tăng ngưỡng hoặc ép alias cutover trong lượt QA.

**Bằng chứng:** entry `reindex history` trong [API log](./e2e-search-evidence-2026-10-15/fixture-api.jsonl), [projection thiếu category ban đầu](./e2e-search-evidence-2026-10-15/fixture-projection-before-rename.json), [browse leaf ban đầu](./e2e-search-evidence-2026-10-15/fixture-leaf-before-rename.txt).

## Sự cố tạm thời và response âm tính hợp lệ

### I05-01 — Gián đoạn trong đợt deploy đã phục hồi khi test lại

Ở đầu lượt, Home hiện trạng thái bận, suggestion có timeout khoảng 20 giây, PDP không tải được. Search log có `NoClassDefFoundError` liên quan Logback `ThrowableProxy`; artifact Search cũng đang được build/thay thế. Đồng thời Product/Review/BFF có thay đổi trạng thái trong deploy của chat khác, được người dùng xác nhận. Các capture `home-initial`, `pdp-representative` và [Search log](./e2e-search-evidence-2026-10-15/search-before-restart.log) thuộc giai đoạn này.

Sau khi service được triển khai lại, đã kiểm lại Home, PRODUCT/CATEGORY suggestion và PDP thành công. Không dùng capture lỗi ban đầu để kết luận các nhánh này còn fail ở cuối lượt; cũng chưa chứng minh nguyên nhân sâu cho mọi timeout đầu lượt.

### I05-02 — Gateway trả 503 “no available server” sau deploy

- **23:41:31.305** (UTC `16:41:31.305Z`): GET `/api/v1/storefront/products/qa-search-s5-1792077231058` trả **503**, raw body `no available server\n`. Product này đã xóa lúc 23:41:11.
- **23:42:05.433**: cùng endpoint trả **404 `PRODUCT_DETAIL_NOT_FOUND`** đúng; kiểm UI cuối cũng về trang không tìm thấy.
- Docker health được quan sát vẫn UP quanh thời điểm đó; chưa xác định được nguyên nhân routing/service discovery hoặc cửa sổ mất backend. Cần xem log Gateway cùng mốc giờ nếu điều tra tiếp.
- Đây là lỗi availability thoáng qua, đã phục hồi; không gọi là lỗi tombstone hay khẳng định do deploy. Bằng chứng nguyên văn nằm ở hai entry `lifecycle PDP` tương ứng trong [API log](./e2e-search-evidence-2026-10-15/fixture-api.jsonl).

`400 INVALID_CURSOR` khi tamper/đổi filter, `409 ATTRIBUTE_IN_USE` khi gỡ mapping đang sử dụng, `404` khi xóa lại category đã xóa là kết quả âm tính đúng expected. Rate limit 429 do helper đăng nhập quá nhiều đã được xử lý bằng tái sử dụng phiên; không ghi là lỗi Search. Log telemetry `ab.chatgpt.com`/Statsig của công cụ trình duyệt không thuộc ứng dụng TechNova.

## Dữ liệu QA và dọn sau test

- Fixture chính: Product `01a14020-7730-722f-865d-4ec06953cd56`, 3 SKU Red/Blue/Green; 4 category và descriptor `qa-color-s5-1792077231058`. Đã xóa Product/SKU/category/descriptor bằng API nghiệp vụ. Category rỗng đã xóa trước nên lần cleanup lại trả 404 hợp lệ.
- Đã **hoàn tác đủ 5 đơn vị tồn Blue** qua reversal của movement, không sửa trực tiếp stock/DB. [API log](./e2e-search-evidence-2026-10-15/fixture-api.jsonl), entry `reverse QA receipt cleanup`, trả 200 `ACCEPTED`; projection và search sau đó xác nhận hết tồn.
- Descriptor/mapping phụ chưa sử dụng đã gỡ/xóa. Fixture bổ sung kiểm thêm Product trong PIT cũng đã xóa Product/category, search còn 0; [pit-insert.json](./e2e-search-evidence-2026-10-15/pit-insert.json).
- Giữ tombstone theo thiết kế để ngăn event cũ hồi sinh; không xóa document ES bằng tay. Hai lần replay đều chỉ dùng event của fixture chính, mỗi lần 3 event ACTIVE revision 2 ×2 = 6 message; lag cuối 0.
- Không tạo Order, không thêm/xóa item giỏ, không sửa fixture Gallery của chat khác. Badge cart/review count trong ảnh có thể thay đổi do các kiểm thử song song của chat khác.
- Không sửa code ứng dụng, không rebuild/deploy bản vá, không bypass guard reindex. Checklist ghi kết quả kiểm thử, không ghi “đã sửa”.

## Cách đọc bằng chứng

[Thư mục evidence](./e2e-search-evidence-2026-10-15/README.md) liệt kê capture cuối nên dùng. Một số DOM snapshot được lưu sớm khi điều hướng còn loading; không dùng chúng làm kết quả cuối. Đặc biệt `stock-depleted-pdp.txt` và `gallery-black-pdp.txt` chưa có nội dung main; nhánh PDP hết hàng được chứng minh bằng `gallery-representatives.json` ghi nội dung main sau ổn định và ảnh tương ứng. Các capture `*-final` thay cho bản cùng tên chưa có hậu tố; `pit-stable.json` thay phần kiểm sửa tên chưa chờ propagation của `pit-summary.json`.

Muốn đóng hoàn toàn mục 5 cần sửa/retest F05-01, F05-02 và giải thích chênh lệch document để có một lần reindex/cutover hợp lệ, sau đó kiểm lại rename/move category **không cần Product update bổ sung**. Nhánh shard failure thật của backend vẫn ngoài bằng chứng fault frontend hiện có.
