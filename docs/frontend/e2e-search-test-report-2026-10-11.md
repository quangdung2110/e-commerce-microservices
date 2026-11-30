# Báo cáo chạy thử E2E: Search và duyệt sản phẩm — 11/10/2026

Đọc `e2e-test-checklist.md` và chọn phần 5, bổ sung kiểm tra PDP ở đường đi của SEARCH05. Chạy thao tác trên trình duyệt thật → Next.js → Gateway → backend local thật; không mock API. Đây là kết quả các **nhánh đã chạy**, không chứng nhận toàn bộ SEARCH01–12.

## Môi trường và phạm vi

- Frontend: `http://localhost:3000`, container `frontend-step4`, production build có sẵn `j0z2QtZf422-pE7dyZYDM`.
- Gateway: `http://localhost:8088`. Source checkout hiện tại: `d799953b`; không rebuild frontend/backend trong lần test này, không khẳng định mọi binary đang chạy được build từ đúng commit này.
- Khi bắt đầu, tất cả container dừng và trình duyệt báo `ERR_CONNECTION_REFUSED`. Đã khởi động lại các container có sẵn cần cho luồng đọc Search/PDP, giữ volume và dữ liệu. Cuối lần chạy, tất cả container có healthcheck đang chạy đều healthy.
- Phiên anonymous. Không tạo tài khoản, đơn hàng, thanh toán hoặc sửa dữ liệu nghiệp vụ. Chỉ thêm báo cáo và bằng chứng.
- Runtime đã khởi động vẫn đang chạy để có thể tái hiện các bước bên dưới. Không chạy toàn bộ stack checkout/payment/notification.

## Kết quả các nhánh đã thực hiện

| Checklist | Nhánh chạy thực tế | Kết quả |
|---|---|---|
| SEARCH01 | Mở home anonymous, danh mục và nhóm mới nhất | PASS sau startup: 8 danh mục, 8 card nhóm mới nhất, link chứa slug/SKU. |
| SEARCH01 | Nhóm khuyến mãi khi không có dữ liệu match | PASS empty state; chưa xác nhận nhánh có markdown thực. |
| SEARCH02 | `điện thoại` so với `DIEN THOAI`, với `in_stock=false` | PASS: cùng 7 card và cùng SKU đại diện. Match có cả phụ kiện theo nội dung mô tả, không suy query chỉ match tên. |
| SEARCH02 | Query rỗng, xem tất cả | PASS: `28 sản phẩm phù hợp`. |
| SEARCH02 | Query `qa-no-match-20261011` | PASS: 0 kết quả, empty state, không hiện lỗi hệ thống. |
| SEARCH02 | Query `<script>&%` | PASS: URL encode, heading hiển thị như văn bản, empty state. Không phải kiểm thử XSS đầy đủ. |
| SEARCH02 | Reload, back và forward khi có category/sort/facet/query | PASS: URL và kết quả được phục hồi; bộ lọc điện thoại/màu Đen vẫn cho 4 card sau reload. |
| SEARCH03 | Prefix `T` dưới 2 ký tự; bấm tìm `Terra` khi không có suggestion | PASS hai nhánh này: dropdown không mở; vẫn đến `/search?q=Terra`. |
| SEARCH03 | Chọn suggestion PRODUCT/CATEGORY, stale response khi gõ nhanh | CHƯA KIỂM CHỨNG: index suggestion rỗng, API `200 {"items":[]}`. Không có option để chọn. |
| SEARCH04 | Sort giá tăng/giảm của 7 kết quả `DIEN THOAI` | PASS nhánh cơ bản: 390.000 → 790.000 → 5.990.000 → 8.990.000 → 12.990.000 → 18.490.000 → 25.990.000 VND; sort giảm đảo đúng thứ tự. Không chứng nhận mọi tổ hợp stock/price/facet. |
| SEARCH05 | Card Terra X1 có SKU `01a0eb4f-6b95-74ba-9280-1e4bdb2648f2` → PDP → back | PASS: PDP chọn 128GB/Đen, giá 12.990.000 VND khớp card; back giữ nguyên query/sort/price. |
| PDP01 (bổ sung) | Đổi 128GB/Đen sang 256GB/Đen không tồn tại | PASS: báo tổ hợp chưa có sản phẩm và yêu cầu chọn biến thể hợp lệ. Chưa chạy tất cả tổ hợp. |
| SEARCH06 | Form giá min 9.000.000 > max 1.000.000 | PASS: báo `Giá tối đa phải lớn hơn hoặc bằng giá tối thiểu.`, URL không đổi. |
| SEARCH06 | Category điện thoại + màu Đen + sort tăng | PASS: 4 card đúng category, giá tăng dần, opaque filter token giữ trên URL. Chưa kiểm chứng đầy đủ OR cùng code/AND nhiều code. |
| SEARCH06 | Mở trực tiếp URL với giá âm `price_min=-1` | **FAIL**: giá bị bỏ qua, không báo lỗi, vẫn hiện 28 kết quả. Chi tiết F01. |
| SEARCH07 | Default chỉ còn hàng, rồi chuyển xem tất cả | PASS hành vi loại unknown: default trả 0, `in_stock=false` trả dữ liệu. **Chưa kiểm chứng IN_STOCK/OUT_OF_STOCK đầy đủ** do thiếu availability projection. |
| SEARCH08 | Tải thêm đến trang cuối | PASS: 20 card trang đầu, thêm 8, tổng 28 unique card; nút tải thêm biến mất. Chưa chạy mutation trong lúc giữ PIT/expiry. |
| SEARCH10 | Browse `/c/laptop`, chuyển xem cả hết hàng | PASS nhánh category hiện có: breadcrumb/heading Laptop, 4 card laptop khi `in_stock=false`; default 0 do thiếu stock projection. Chưa chạy move/delete/rename category. |

SEARCH09, SEARCH11, SEARCH12 và các tình huống fault injection/concurrency chưa được chạy đầy đủ. Không dùng báo cáo live cũ để đánh dấu PASS trong lần này.

## F01 — Giá invalid trong URL bị âm thầm loại bỏ (P1)

**Tái hiện:** mở `http://localhost:3000/search?in_stock=false&price_min=-1`.

**Expected:** theo SEARCH06, giá invalid có lỗi để người dùng biết bộ lọc không hợp lệ.

**Actual:** trang vẫn hiển thị `28 sản phẩm phù hợp`; input giá tối thiểu trống; không có thông báo validation. URL vẫn chứa `price_min=-1` dù request nghiệp vụ không còn bộ lọc đó.

**Nguyên nhân đã xác nhận:** `frontend/src/lib/storefront-search.ts:25–28`, hàm `price()` trả `undefined` nếu giá không match `/^\d+$/` hoặc không là safe integer. `parseSearchParams()` dùng hàm này ở dòng 38–39; `searchQueryString()` bỏ tham số undefined khi tạo request. Vì thế backend nhận một query hợp lệ nhưng khác ý định trong URL. Negative, decimal và non-numeric cùng đi qua nhánh parser này; lần E2E thực tế xác nhận giá âm.

Gọi trực tiếp Gateway:

```text
GET /api/v2/search/products?in_stock=false&price_min=-1
HTTP 400
code: INVALID_QUERY_PARAMETER
errors: price_min — must not be negative
trace_id: 7a67bfe0-438a-4c15-b985-3914257a01d4
```

Backend enforce đúng. HTML `min=0` trong form không bảo vệ đường vào bằng URL. Nguyên nhân nằm ở xử lý search params của frontend.

**Hướng xử lý đề xuất:** phân biệt giá không nhập và giá đã nhập nhưng invalid; hiển thị lỗi trên trang khi URL invalid, giữ input để người dùng sửa; không âm thầm mở rộng kết quả tìm kiếm. Chưa sửa source vì yêu cầu lần này là chạy thử và báo nguyên nhân.

Bằng chứng: [ảnh UI](./e2e-search-evidence-2026-10-11/invalid-negative-price.png), [DOM và URL](./e2e-search-evidence-2026-10-11/invalid-negative-price-dom.txt).

## Các vấn đề môi trường/dữ liệu quan sát được

### Search chưa có stock projection, autocomplete rỗng

Đối chiếu Elasticsearch trực tiếp:

- Alias `products` có 90 SKU document: **86 thiếu `is_in_stock`**, 4 có `false`, 0 có `true`.
- Cả 90 document thiếu `availability_revision`.
- Index `search_suggestions` có **0 document**; suggestions `q=Terra` trả 200/items rỗng.
- Consumer `search-indexer` đã theo kịp product/category/review (lag 0), nhưng topic `t.inventory.stock.events.v1` có **log-end-offset 0**. Không có stock event trong topic này để consumer cập nhật Search.
- Inventory DB có 3 bản ghi `sku_availability_state`, đều `is_in_stock=true`, dirty queue 0; một SKU là `01a0f1ee-d33a-7648-b3dd-a5b0b176dd6e` của Terra X1. `published_event` hiện chỉ có 2 event ở topic order, không có stock event.
- Connector `inventory-outbox-connector` và task đều RUNNING. Chưa có bằng chứng đủ để kết luận tại sao dữ liệu nguồn có availability mà lịch sử stock event hiện tại rỗng (seed, lịch sử purge hay đường phát event cần điều tra riêng).

**Nguyên nhân trực tiếp:** Search thiếu snapshot availability nên filter `is_in_stock=true` loại các SKU. `ProductQueryBuilder.visibilityFilters()` giữ guard đúng; không nên mặc định unknown thành còn hàng để làm test pass.

Job đếm category và rebuild suggestions đều dùng các SKU visible/in-stock; candidate category còn yêu cầu product_count > 0. Vì thế category count 0 và suggestions không có candidate. Log lần chạy này:

```text
2026-10-11 15:00:02 UTC — SuggestionRebuildJob:
suggestion-rebuild aborted; the current suggestion alias is unchanged:
only 0 suggestions built, below the minimum 1
```

Đây là giới hạn tích hợp/dữ liệu thực của môi trường, chưa xác nhận lỗi UI autocomplete. Cần khôi phục/đồng bộ dữ liệu stock chính thống rồi chạy lại SEARCH03/04/07. Chưa phát event thủ công hoặc sửa index để đạt PASS.

Bằng chứng: [thống kê index](./e2e-search-evidence-2026-10-11/index-stock.json), [diagnostics](./e2e-search-evidence-2026-10-11/backend-diagnostics.txt).

### PDP UNKNOWN do tắt Inventory enrichment

Container BFF thực tế có `PDP_INVENTORY_ENABLED=false`, khớp default/rollout gate tại `java/services/product-detail-bff/src/main/resources/application.yml:36`. Response PDP trả mọi SKU `availability_status=UNKNOWN`; UI hiện cảnh báo và link đăng nhập để thêm giỏ. Đây là hành vi đúng khi dependency bị tắt; không chứng nhận Inventory enrichment hoạt động. Cờ này **không phải nguyên nhân trực tiếp** của việc Search thiếu stock events; hai đường đọc/projection riêng nhau.

### Lỗi startup và degradation Review đã phục hồi

- Khi Elasticsearch còn khởi động, Gateway categories trả `503 ELASTICSEARCH_UNAVAILABLE`, trace `f876935a-35c5-488d-9531-3f52cc624b30`. Search log ghi `Connection refused` tại 14:58:33 UTC; Elasticsearch started lúc 14:58:34 và primary shards sẵn sàng lúc 14:58:41 UTC. Sau healthy + reload, home/search có dữ liệu. Nguyên nhân startup ordering/readiness trong lần bật stack, không phải empty result.
- Lần mở PDP đầu, UI báo Review tạm gián đoạn. Request PDP kiểm tra sau đó trả `review_section.status=AVAILABLE`, summary 0 hợp lệ. Chưa có log xác định exception của request đầu; BFF có timeout Review 300ms nhưng **không đủ bằng chứng khẳng định timeout là nguyên nhân**. Ghi nhận degradation tạm thời, không gán thành lỗi Review dai dẳng.

## Kết luận

Các nhánh tìm kiếm, điều hướng, sort, validation form và pagination đã nêu hoạt động. Xác nhận **một lỗi frontend SEARCH06 (F01)**; availability projection thiếu và PDP Inventory bị tắt khiến một số nhánh chỉ được kiểm chứng một phần. Không thay đổi checklist gốc hoặc sửa source nghiệp vụ trong lần chạy này.
