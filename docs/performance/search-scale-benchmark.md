# Benchmark quy mô catalog của Search

> **Trạng thái:** đo ngày 2026-10-16 trên một máy, với Elasticsearch và Search cô lập khỏi stack dùng chung. Đây là phép đo mà
> [Search ADR-020](../search/decisions/ADR-020-product-cards-with-cheapest-eligible-sku.md) yêu cầu trước khi triển khai catalog lớn
> ("phải benchmark trước khi tăng cap hoặc triển khai catalog lớn").
>
> Báo cáo có hai phần:
> - **Phần 1** (các mục từ Tóm tắt tới Hệ quả cho thiết kế): đo thiết kế ADR-020, cách gom SKU theo Product ở mỗi request ("grouping").
> - **Phần 2** ([So sánh grouping và product_cards](#so-sánh-grouping-và-product_cards)): đo lại đúng các kịch bản đó sau khi triển khai
>   [Search ADR-027](../search/decisions/ADR-027-product-card-projection.md), projection cấp Product với SKU `nested`, trên cùng dữ liệu.

## Tóm tắt phần 2: sau Search ADR-027

- **Độ trễ không còn phụ thuộc kích thước catalog.** Khi chạy một mình, mọi kịch bản trên `product_cards` mất 10–20 ms (median) ở cả bốn kích
  thước, kể cả trang chủ và "tất cả sản phẩm" khớp 60 000 Product. Cùng lúc, cách cũ mất 0,9–3,8 s ở 60k hoặc lỗi.
- **Sức chịu tăng 11–52 lần từ 10 000 Product:**

  | Catalog | Duyệt danh mục: cũ → mới | Trang chủ: cũ → mới | Lỗi ở cách mới |
  |---|---|---|---|
  | 10k | 36 → 416 req/s | 3 (lỗi 100%) → 421 lượt xem/s | 0 |
  | 60k | 6,6 → 340 req/s | 2,9 (lỗi 100%) → 176 lượt xem/s | 0 |

- **Ở catalog 1 000 thì không có lợi khi duyệt dưới tải:** cách mới đạt 309 so với 374 req/s. Median cao hơn, p95 thấp hơn; truy vấn hẹp
  `q_narrow` chậm hơn (60 so với 18 ms). Trang chủ vẫn nhanh gấp 10 lần.
- **Kết quả như nhau:** đi qua 425 trang (8 kịch bản × 5 sort × 3 trang ở mỗi kích thước), không có khác biệt nào về tổng, thứ tự, SKU đại
  diện, giá hay option facet. Có hai ngoại lệ đã lường trước:
  - Thứ tự `relevance` khi có từ khoá: các Product sát điểm xếp khác.
  - Số đếm facet: cách cũ dùng `cardinality` nên xấp xỉ, cách mới đếm chính xác.
- **Cái giá:** thêm một index, dựng toàn bộ mất 2,9–23,5 s (1k–60k Product); một thay đổi SKU tới projection sau khoảng 1 s.

## Tóm tắt phần 1: thiết kế ADR-020

- **Phạm vi:** `GET /api/v2/search/products` theo đúng cách ba trang storefront gọi nó (trang chủ, trang danh mục `/c/[slug]`, trang tìm kiếm
  `/search`), cộng `GET /api/v2/search/categories/{id}/facets` của trang danh mục. Suggest và cây danh mục không đo.
- **Chi phí một request tăng tuyến tính theo số Product khớp:** khoảng **0,1 ms cho mỗi Product khớp**, dù trang chỉ trả 8 hay 20 card. Cùng bộ lọc,
  Elasticsearch tự sort và trả 20 SKU chỉ tốn **5–6 ms** ở mọi kích thước.
- **Trang chủ là điểm yếu nhất.** Mỗi lượt xem gọi song song hai truy vấn `in_stock=false` không lọc danh mục, nên "Sản phẩm mới" khớp **toàn bộ catalog**
  và "Đang khuyến mãi" khớp khoảng một nửa. Một người xem riêng lẻ chờ 1,2 s ở 10k Product, 3,6 s ở 30k; ở 60k khối "Sản phẩm mới" **luôn** lỗi `504`.
  Với 16 người xem đồng thời, trang chủ **lỗi 100% từ catalog 10 000 Product**.
- **Ngân sách 5 giây và cap 50 000 chặn gần như cùng lúc.** Khi máy rảnh, 5 giây ứng với khoảng 45 000 Product khớp; khi có tải, chỉ còn vài nghìn.
  Cái nào chặn trước tuỳ tốc độ máy: lần chạy chính hết ngân sách (`504`), còn lần đo ở phần 2 máy nhanh hơn nên chạm cap ở khoảng 3,3 s (`503`).
  Cả hai đều là lỗi.
- **Dưới tải, Elasticsearch bão hoà CPU** (9–12 core trên 16) từ 10 000 Product. Trang danh mục và tìm kiếm của một instance Search còn khoảng 20 req/s ở 10k
  và 5–6 req/s ở 60k; ở 60k, 94% truy vấn danh mục gốc và 83% truy vấn từ khoá rộng lỗi. Truy vấn hẹp vẫn đúng nhưng chậm theo.
- **Facet rẻ và không đổi theo kích thước** (13–20 ms): đó là một lần aggregation, không phải quét nhiều vòng.
- **Kết quả luôn đúng:** `total_products` khớp con số seed tính độc lập ở mọi kịch bản, mọi kích thước (0 lệch). Vấn đề là chi phí, không phải tính đúng.
- **Một lỗi phụ, đã sửa:** một phần lỗi hết ngân sách từng bị trả thành `503 ELASTICSEARCH_UNAVAILABLE` (kèm `Retry-After: 2`) thay vì `504 SEARCH_TIMEOUT`
  (mục 6). Sau bản sửa, lần chạy kiểm chứng ở 60k chỉ còn `504`.

Kết luận: từ vài nghìn Product, thiết kế hiện tại không giữ được ngân sách 5 giây của chính nó cho trang chủ dưới tải. Từ vài chục nghìn Product thì cả danh mục
rộng và từ khoá phổ biến cũng không giữ được. Điều kiện ADR-020 đặt ra cho bước tiếp theo ("nếu chi phí không đạt SLO, thiết kế Product projection chứa nested
SKU cần ADR/migration riêng") đã xảy ra ở mức budget timeout, dù SLO latency của Search vẫn `TBD` ([operations.md §1](../search/operations.md)).

## Cách chạy

```bash
scripts/ci/search-bench.sh                          # catalog 1 000, 10 000, 30 000, 60 000 Product; cũ và mới
scripts/ci/search-bench.sh 5000 20000               # kích thước tuỳ chọn
IMPLS=grouping scripts/ci/search-bench.sh           # chỉ cách cũ, như phần 1
ROUNDS=30 VUS=24 DURATION=60s scripts/ci/search-bench.sh
```

Phần 1 đo một instance Search. Từ phần 2, script dựng hai instance từ cùng jar: `search-service` (cờ `search.product-index.enabled` tắt)
và `search-service-cards` (cờ bật). Latency đo xen kẽ hai bên trong mỗi vòng, throughput chạy lần lượt, và
[compare.py](../../loadtest/search-bench/compare.py) đối chiếu kết quả ở mỗi kích thước.

Script cần jar Search đã build (`java/services/search-service/target`). Nó dựng compose project riêng `search-bench`
([loadtest/search-bench/compose.yaml](../../loadtest/search-bench/compose.yaml)):

- Elasticsearch, network và volume riêng.
- Search chạy từ **bản sao** của jar, nên build lại trong lúc đo không đổi thứ được đo.
- Kafka trỏ vào một cổng đóng, nên consumer không bao giờ vào group `search-indexer` thật.
- Các job định kỳ bị tắt, để chỉ truy vấn benchmark chạm Elasticsearch.

Stack dùng chung không bị đụng tới; project bị xoá khi script kết thúc.

Với mỗi kích thước, script:

1. Seed bằng [seed.py](../../loadtest/search-bench/seed.py): tạo lại `products_v1`/`categories_v1` từ schema chuẩn
   (`java/services/search-service/src/main/resources/search/schema`) cùng alias đọc/ghi, rồi bulk các document SKU theo đúng field
   `CatalogProjection` ghi. Dữ liệu sinh từ một seed cố định nên mỗi kích thước luôn ra cùng một catalog. Seed tự tính số Product phải khớp cho từng
   kịch bản và ghi `manifest.json`.
2. Khởi động lại Search (JVM mới cho mỗi kích thước).
3. Chạy [search-scale.js](../../loadtest/k6/search-scale.js) ba lần:
   - `MODE=latency`: một VU chạy lần lượt mọi kịch bản, 3 vòng khởi động rồi 20 vòng đo. Đây là chi phí của một request khi máy rảnh.
   - `MODE=throughput MIX=browse`: 16 VU trong 45 giây duyệt danh mục và tìm kiếm (tỉ trọng ở bảng kịch bản).
   - `MODE=throughput MIX=home`: 16 VU trong 45 giây, mỗi vòng là một lượt xem trang chủ (hai truy vấn song song như server Next.js gọi).
4. Lấy mẫu `docker stats` 3 giây một lần trong mỗi lần throughput, metric JVM/ES của Search, log lỗi của Search và cảnh báo của Elasticsearch.

Kết quả thô ở `loadtest/search-bench/results/<thời điểm>/` (git-ignored).

## Môi trường đo

| | |
|---|---|
| Máy | Laptop Windows 11, cắm điện, Docker Desktop (WSL2), 16 CPU, 15 GB cho Docker; bộ sinh tải k6 chạy cùng máy |
| Elasticsearch | 8.11.0 một node, heap 1 GB, plugin `analysis-icu`; `products` 3 shard như template, **0 replica** (một node không gán được replica) |
| Search | Jar build 2026-10-16 01:31 từ HEAD `9f970c6e`; đường truy vấn (`ProductSearchRepository`, `service/`) không có thay đổi chưa commit. `-Xmx512m` như stack QA local. Cấu hình mặc định: batch composite 500, cap 50 000, ngân sách 5 giây |
| Stack dùng chung | Chỉ `api-gateway` chạy trong lúc đo (không có Kafka/ZooKeeper tranh CPU) |

## Dữ liệu

Cây danh mục 4 gốc × 4 nhóm × 5 lá (80 lá). Product chia đều cho các lá, nên một gốc chứa khoảng 25% catalog và một lá khoảng 1,25%. Mỗi Product có 1–5 SKU
(trung bình 3), mỗi SKU một màu trong 5 và một cỡ trong 4. 85% SKU còn hàng, 20% có khuyến mãi; giá theo 6 bậc từ 90 000 đến 3 990 000 VND.

| Catalog | Document SKU | Thời gian seed |
|---:|---:|---:|
| 1 000 | 3 011 | 2,5 s |
| 10 000 | 30 093 | 7,2 s |
| 30 000 | 89 840 | 19,0 s |
| 60 000 | 179 548 | 37,1 s |

## Kịch bản

"Khớp" là số Product có ít nhất một SKU thoả mọi điều kiện (ADR-020), tức `total_products`.

| Kịch bản | Trang storefront | Truy vấn | Product khớp ở 1k / 10k / 30k / 60k | Tỉ trọng `browse` |
|---|---|---|---|---:|
| `home_newest` | Trang chủ, khối "Sản phẩm mới" | `sort=newest&size=8&in_stock=false` | 1 000 / 10 000 / 30 000 / 60 000 | — |
| `home_promotion` | Trang chủ, khối "Đang khuyến mãi" | `has_promotion=true&sort=newest&size=8&in_stock=false` | 453 / 4 635 / 13 959 / 27 680 | — |
| `home_page` | Một lượt xem trang chủ | hai truy vấn trên song song; thời gian là truy vấn chậm hơn | — | — |
| `root_category` | `/c/thoi-trang` (danh mục gốc) | `category=thoi-trang` | 251 / 2 410 / 7 231 / 14 461 | 20% |
| `root_price_asc` | như trên, sắp giá tăng | `…&sort=price_asc` | như trên | — |
| `root_page2` | trang 2 của danh mục gốc | `…&cursor=…` | như trên | 5% |
| `filtered` | danh mục gốc có lọc | `…&filter=color:s:do&price_max=500000` | 57 / 497 / 1 521 / 3 015 | 15% |
| `leaf_category` | một danh mục lá | `category=<lá>` | 12 / 121 / 364 / 725 | 30% |
| `q_broad` | `/search?q=áo` (từ khoá phổ biến) | `q=áo` | 144 / 1 447 / 4 347 / 8 678 | 15% |
| `q_narrow` | `/search?q=zentaro` (thương hiệu hiếm, ~0,5%) | `q=zentaro` | 2 / 38 / 134 / 293 | 15% |
| `all` | `/search` không tham số | (không bộ lọc, `in_stock=true`) | 963 / 9 634 / 28 898 / 57 782 | — |
| `facet_root` | bảng facet của danh mục gốc | `GET /categories/{id}/facets` | — | — |
| `es_floor_root` | **tham chiếu, gọi thẳng Elasticsearch** | bộ lọc của `root_category` trên SKU, `size=20`, sort giá, `track_total_hits` | — | — |

Ghi chú về kịch bản:

- Tham số trang chủ lấy đúng từ [`frontend/src/app/(site)/page.tsx`](<../../frontend/src/app/(site)/page.tsx>), gọi với `revalidate: 0` nên không có cache.
- Các nút "Khám phá sản phẩm" và "Xem tất cả" của trang chủ mở `/search?in_stock=false…`, cũng là truy vấn toàn catalog.
- Trang danh mục gọi `products` rồi `facets`; trang tìm kiếm chỉ gọi `products`.
- `es_floor_root` không cùng ngữ nghĩa với Search: nó trả SKU, không gom theo Product. Nó chỉ cho biết Elasticsearch tốn bao nhiêu để lọc, sort và đếm khi chỉ
  phải trả một trang. Đó là mức sàn mà một index cấp Product nhắm tới.

## Kết quả

### Chi phí một request (1 VU, 20 lần đo mỗi ô)

Median / p95, mili giây.

| Kịch bản | 1 000 | 10 000 | 30 000 | 60 000 |
|---|---:|---:|---:|---:|
| `home_page` | 74 / 126 | 1 237 / 1 645 | 3 561 / 4 644, 5% lỗi | **5 015 / 5 047, 100% `504`** |
| `home_newest` | 77 / 171 | 1 119 / 1 471 | 3 344 / 4 135 | **5 024 / 5 058, 100% `504`** |
| `home_promotion` | 31 / 52 | 485 / 630 | 1 443 / 1 710 | 2 853 / 3 134 |
| `all` | 74 / 149 | 1 092 / 1 402 | 3 185 / 3 636 | **5 031 / 5 061, 100% `504`** |
| `root_category` | 35 / 62 | 264 / 385 | 795 / 915 | 1 537 / 1 740 |
| `root_price_asc` | 37 / 50 | 226 / 335 | 771 / 956 | 1 500 / 1 852 |
| `root_page2` | 34 / 55 | 232 / 328 | 784 / 931 | 1 501 / 1 624 |
| `q_broad` | 28 / 41 | 160 / 223 | 455 / 615 | 946 / 1 050 |
| `filtered` | 31 / 56 | 51 / 69 | 151 / 186 | 291 / 351 |
| `leaf_category` | 30 / 46 | 32 / 42 | 52 / 73 | 78 / 97 |
| `q_narrow` | 28 / 45 | 34 / 44 | 37 / 45 | 45 / 61 |
| `facet_root` | 13 / 20 | 13 / 19 | 17 / 20 | 20 / 23 |
| `es_floor_root` | 6 / 10 | 5 / 7 | 5 / 8 | 6 / 7 |

### Trang chủ dưới tải (16 người xem đồng thời, 45 giây)

| Catalog | Lượt xem/s | Thời gian chờ trang, median / p95 (ms) | Lượt xem lỗi | CPU Elasticsearch (trung bình / đỉnh) | CPU Search |
|---:|---:|---:|---:|---:|---:|
| 1 000 | 26,8 | 584 / 836 | 0% | 825% / 938% | 333% |
| 10 000 | 2,5 | 6 240 / 7 052 | **100%** | 952% / 1 217% | 101% |
| 30 000 | 2,8 | 5 708 / 5 969 | **100%** | 1 156% / 1 264% | 126% |
| 60 000 | 2,8 | 5 666 / 5 996 | **100%** | 1 019% / 1 260% | 166% |

100% CPU là một core. Từ 10k trở đi, mọi lượt xem đều có ít nhất một khối lỗi. Thời gian chờ quanh 5,7–6,2 s là ngân sách 5 giây cộng hàng đợi, không phải
thời gian trả kết quả.

### Duyệt danh mục và tìm kiếm dưới tải (16 VU, 45 giây)

| Catalog | req/s | CPU Elasticsearch (trung bình / đỉnh) | CPU Search | Lỗi |
|---:|---:|---:|---:|---|
| 1 000 | 123 | 683% / 1 027% | 438% | 0 |
| 10 000 | 20,2 | 923% / 1 307% | 187% | 0 |
| 30 000 | 9,4 | 1 092% / 1 264% | 144% | `root_category` 1,6% |
| 60 000 | 5,6 | 1 230% / 1 313% | 123% | `root_category` 94%, `q_broad` 83% |

`req/s` đếm mọi HTTP request, gồm cả trang 1 mà `root_page2` gọi để lấy cursor. Median theo kịch bản (mili giây):

| Kịch bản | 1 000 | 10 000 | 30 000 | 60 000 |
|---|---:|---:|---:|---:|
| `root_category` | 147 | 1 579 | 4 269 | 5 465 |
| `root_page2` | 134 | 1 539 | 4 099 | — |
| `q_broad` | 95 | 902 | 2 561 | 5 237 |
| `filtered` | 112 | 363 | 1 035 | 2 189 |
| `leaf_category` | 111 | 298 | 450 | 743 |
| `q_narrow` | 72 | 211 | 307 | 445 |

Ở 60k không có số cho `root_page2`, vì trang 1 hầu như luôn lỗi nên không có cursor để sang trang 2.

## Đọc kết quả

**1. Tuyến tính theo số Product khớp, không theo kích thước trang.** Chia median cho số khớp được một hằng số gần như không đổi:

- `home_newest` ở 30k: 3 344 ms / 30 000 = 0,111 ms.
- `home_promotion` ở 60k: 2 853 / 27 680 = 0,103 ms.
- `root_category` ở 60k: 1 537 / 14 461 = 0,106 ms.
- `q_broad` ở 60k: 946 / 8 678 = 0,109 ms.

Đúng như chi phí ADR-020 tự ghi: O(P) bộ nhớ và ceil(P/500) lần aggregation. Ví dụ `root_category` ở 60k cần 29 lần composite cộng một lần kết thúc cho mỗi
trang. `size=8` của trang chủ không giúp gì, vì code cắt trang sau khi đã quét hết. Trong khi đó `es_floor_root` giữ 5–6 ms từ 1k tới 60k: phần đắt không phải
lọc hay đếm, mà là gom từng Product kèm `top_hits` rồi chuyển hết về Search.

**2. Trang chủ trả giá nặng nhất cho thiết kế này.** Hai truy vấn của nó không có bộ lọc nào thu hẹp tập khớp: `in_stock=false` còn mở rộng tập đó ra cả Product
hết hàng. "Sản phẩm mới" vì thế luôn quét **toàn bộ catalog**, và mỗi lượt xem trang chủ tốn hai lần quét. Hệ quả:

- Ở 60k, khối "Sản phẩm mới" lỗi ở mọi lượt xem, kể cả khi chỉ có một người.
- Từ 10k, 16 người xem cùng lúc đủ làm mọi lượt xem lỗi: 32 lần quét đồng thời, mỗi lần mất khoảng 1 giây ngay cả khi chạy một mình.
- Một instance chỉ phục vụ khoảng 27 lượt xem/giây ngay cả ở catalog 1k.

Trang chủ thường là trang nhiều lượt xem nhất, và kết quả của nó giống nhau cho mọi người xem.

**3. Ngân sách 5 giây và cap 50 000 chặn gần như cùng lúc.** Với khoảng 0,1 ms/Product, 5 giây ứng với khoảng 45 000 Product khớp khi máy rảnh. Trong lần
chạy chính, `all` (57 782 khớp) và `home_newest` (60 000 khớp) ở 60k hết ngân sách ở 20 trên 20 lần (`504`). Ở lần đo của phần 2, máy nhanh hơn: chúng chạm
cap ở khoảng 3,3 s và trả `503`. Hai giới hạn nằm sát nhau, nên tăng một trong hai không làm truy vấn rộng chạy được. Khi có tải, ngưỡng tụt xuống vài nghìn Product.

**4. Phân trang không rẻ hơn trang đầu.** `root_page2` tốn bằng `root_category` ở mọi kích thước (1 501 so với 1 537 ms ở 60k): cursor chỉ giữ PIT và vị trí,
mỗi trang vẫn quét lại toàn bộ tập khớp.

**5. Truy vấn rộng làm chậm cả truy vấn hẹp.** Elasticsearch là tài nguyên chung, bão hoà khoảng 9–12 core từ 10k. Truy vấn hẹp vẫn đúng nhưng phải xếp hàng:

- `leaf_category` ở 60k: 78 ms khi chạy một mình, 743 ms khi chạy cùng tải.
- `q_narrow` ở 60k: 45 ms một mình, 445 ms cùng tải.

Không có cơ chế nào ở Search tách truy vấn rộng khỏi truy vấn hẹp.

**6. Một phần lỗi hết ngân sách bị báo nhầm thành `503`.**

- **Hiện tượng:** ngoài `504 SEARCH_TIMEOUT`, Search trả `503 ELASTICSEARCH_UNAVAILABLE` khi Elasticsearch đáp `HTTP 500` cho lệnh `_search` có PIT.
- **Số lần:** 6 trên 258 lỗi ở 30k và 27 trên 422 lỗi ở 60k (lần chạy chính).
- **Nguyên nhân:** log Elasticsearch cho thấy **mọi** lỗi `500` đó là `SearchPhaseExecutionException: all shards failed`, gây ra bởi
  `QueryPhaseExecutionException: Time exceeded`. Tức là `timeout` theo ngân sách còn lại mà `ProductSearchRepository` gửi kèm mỗi lần composite đã hết trong
  pha query. Vì request đặt `allow_partial_search_results=false`, Elasticsearch trả lỗi `500` thay vì response `timed_out: true` mà code đang chờ để đổi thành
  `SEARCH_TIMEOUT`.
- **Hậu quả:** theo [interfaces.md](../search/interfaces.md) (error catalog), hết ngân sách là `504` không kèm header, còn `503` kèm `Retry-After: 2`. Phân loại
  nhầm mời client gọi lại sau 2 giây đúng lúc Elasticsearch đang quá tải.
- **Chỗ sai:** `ProblemExceptionHandler.classify`. Lỗi tới dưới dạng `IOException` của low-level client, message chỉ có status line `HTTP/1.1 500`, nên không
  khớp nhánh timeout (`SocketTimeoutException` hoặc message chứa "timeout") và rơi vào `ELASTICSEARCH_UNAVAILABLE`.

**Đã sửa (2026-10-16):** `classify` đọc body của `ResponseException` `500` và coi `search_phase_execution_exception` (shard lỗi, gồm cả
"Time exceeded") là `SEARCH_TIMEOUT`, đúng error catalog và [Search ADR-022](../search/decisions/ADR-022-post-implementation-audit-corrections.md). Shard lỗi
trong một response `200` (`IncompleteResultsException` từ `SearchCompleteness` và product grouping) cũng là `SEARCH_TIMEOUT`; trước đó cũng rơi vào `503`.
Test: `ProblemExceptionHandlerIncompleteSearchTest` (dùng nguyên body Elasticsearch 8.11 trả về) và `ProductSearchRepositoryAggregateTest`. Lần chạy kiểm chứng ở 60k với jar đã sửa: Elasticsearch
trả 24 lỗi `500` "Time exceeded"; Search trả cả 24 thành `504`, 0 `503 ELASTICSEARCH_UNAVAILABLE`. Các bảng ở trên vẫn là số của jar trước bản sửa: bản sửa
chỉ đổi mã lỗi, không đổi latency hay tỉ lệ lỗi.

**7. Facet không phải vấn đề.** `facet_root` tốn 13–20 ms ở mọi kích thước, vì nó là một aggregation `size=0` duy nhất trên nhánh danh mục. Chi phí của trang
danh mục nằm gần như hoàn toàn ở truy vấn `products`.

**8. Search không phải nút thắt.** CPU của Search giảm khi catalog tăng (438% → 123% khi duyệt), vì nó chủ yếu chờ Elasticsearch. Heap 512 MB không hết. Thêm
replica Search không tăng sức chịu, vì tất cả dồn về Elasticsearch.

**9. Tính đúng không có vấn đề.** Mọi kịch bản có kỳ vọng (`all`, `root_category`, `root_price_asc`, `leaf_category`, `filtered`, `home_newest`, `home_promotion`)
trả `total_products` đúng con số seed tính độc lập, ở mọi kích thước. Hai kịch bản full-text cũng khớp số seed, dù script chỉ ghi nhận chứ không kiểm.

## Độ lặp lại

Có ba lần chạy cùng dữ liệu (bảng cuối). Mức lặp lại khác nhau theo loại số đo:

- **Latency 1 VU lặp lại tốt:** lệch dưới 20% giữa các lần. Ví dụ `root_category` ở 60k là 1 631, 1 590 và 1 537 ms; `all` ở 30k là 3 030 và 3 185 ms.
- **Throughput tuyệt đối ở catalog nhỏ thì không:** duyệt ở 1k đạt 347 req/s ở lần đầu nhưng 123 req/s ở lần chính. Lần chính chạy sau khoảng một giờ tải liên
  tục; CPU máy khi đó ở 2,5/3,2 GHz và tải 99%, nên nhiều khả năng laptop đã hạ xung. Ở catalog lớn, số giữa các lần gần nhau (10k: 26 và 20 req/s; 60k: 5,8
  và 5,6 req/s), vì Elasticsearch là giới hạn chứ không phải tốc độ máy.
- **Tỉ lệ lỗi sát ngưỡng thì nhạy:** `root_category` ở 30k lỗi 36% ở lần đầu nhưng 1,6% ở lần chính, vì median dưới tải nằm sát 5 giây (4,3–5,0 s). Một thay đổi
  nhỏ về tốc độ máy đẩy nhiều request qua hoặc không qua ngưỡng.

Vì vậy hãy đọc số throughput như thứ tự độ lớn, và tỉ lệ lỗi gần 5 giây như dấu hiệu đã chạm ngưỡng, không phải con số chính xác.

## Hệ quả cho thiết kế

- **Phạm vi thiết kế hiện tại đủ dùng:** catalog 1 000 Product (mọi kịch bản dưới 100 ms khi máy rảnh). Khoảng giữa 1 000 và 10 000 chưa đo.
- **Trang chủ cần xử lý trước tiên,** vì nó chạm ngưỡng sớm nhất và kết quả giống nhau cho mọi người xem. Các phương án dưới đây đều **chưa đo**:
  - Cache khối trang chủ ở frontend: đổi `revalidate: 0` thành vài chục giây, đánh đổi bằng độ tươi của "Sản phẩm mới".
  - Thêm điều kiện thu hẹp cho hai truy vấn này, ví dụ chỉ lấy hàng còn bán.
  - Một endpoint/projection riêng cho danh sách "mới nhất" và "khuyến mãi".

  Phương án cache đụng tới quy ước `revalidate` của storefront ([implementation-plan.md](../frontend/implementation-plan.md)), nên cần quyết định của chủ frontend.
- **Thêm replica Search hay tăng cap không giải quyết được,** vì chi phí nằm ở số lần aggregation mỗi request, và ngân sách 5 giây chặn gần như cùng lúc với cap.
- **Hướng ADR-020 đã nêu đưa chi phí về gần `es_floor_root`:** index cấp Product, SKU dạng `nested`, sort nested `mode: min` với `nested.filter`, `search_after`,
  `track_total_hits`. **Đã triển khai** thành [Search ADR-027](../search/decisions/ADR-027-product-card-projection.md), dạng projection đọc dựng từ index SKU nên
  không đổi pipeline ghi, và đã đo ở phần 2 bên dưới.
- **Biện pháp tạm thời khác, cũng chưa đo:**
  - Tăng `product-scan-batch-size`: bớt round trip nhưng vẫn O(P).
  - Giới hạn số truy vấn rộng chạy đồng thời, để bảo vệ truy vấn hẹp.

## So sánh grouping và product_cards

Phần này đo lại phần 1 sau khi triển khai [Search ADR-027](../search/decisions/ADR-027-product-card-projection.md).

**Cách so:**

- Cùng jar, cùng catalog (cùng seed), cùng Elasticsearch, cùng kịch bản và tham số như lần đầu: 20 vòng latency, 16 VU × 45 giây.
- Hai instance Search chạy song song:
  - **cũ:** `search-service`, cờ tắt, gom SKU theo ADR-020;
  - **mới:** `search-service-cards`, `search.product-index.enabled=true`, đọc `product_cards` mà projector dựng từ index SKU vừa seed.
- **Latency:** đo xen kẽ cũ/mới trong cùng một vòng, nên hai bên chịu cùng trạng thái máy.
- **Throughput:** chạy lần lượt, cũ trước rồi mới.
- **Đối chiếu kết quả:** [compare.py](../../loadtest/search-bench/compare.py) chạy sau mỗi kích thước.

### Chi phí một request: cũ → mới (median, ms, 1 VU)

| Kịch bản | 1 000 | 10 000 | 30 000 | 60 000 |
|---|---:|---:|---:|---:|
| `home_page` | 50 → 13 | 671 → 10 | 2 041 → 14 | 3 754, **100% lỗi** → 20 |
| `home_newest` | 48 → 12 | 606 → 10 | 1 793 → 12 | 3 295, **100% lỗi** → 15 |
| `home_promotion` | 21 → 12 | 263 → 9 | 777 → 10 | 1 632 → 13 |
| `all` | 52 → 14 | 586 → 10 | 1 745 → 13 | 3 306, **100% lỗi** → 16 |
| `root_category` | 25 → 17 | 149 → 12 | 426 → 13 | 876 → 13 |
| `root_price_asc` | 26 → 20 | 126 → 13 | 420 → 12 | 874 → 18 |
| `root_page2` | 21 → 16 | 126 → 11 | 421 → 11 | 864 → 12 |
| `q_broad` | 19 → 16 | 91 → 11 | 262 → 12 | 530 → 12 |
| `filtered` | 23 → 21 | 28 → 13 | 78 → 12 | 171 → 13 |
| `leaf_category` | 22 → 20 | 18 → 12 | 26 → 11 | 47 → 13 |
| `q_narrow` | 17 → 24 | 18 → 18 | 20 → 18 | 27 → 18 |
| `es_floor_root` (tham chiếu) | 4 | 2 | 2 | 3 |

Ghi chú:

- Ở 60k, cách cũ lỗi ở `all`, `home_newest` và `home_page` vì vượt cap 50 000 Product khớp (`503`).
- p95 của cách mới không vượt 34 ms ở bất kỳ ô nào.
- `facet_root` không có trong bảng vì Search ADR-027 không đổi endpoint facet; hai instance chạy cùng code (7–11 ms).

### Duyệt danh mục và tìm kiếm dưới tải (16 VU, 45 giây)

| Catalog | req/s: cũ → mới | Lỗi: cũ / mới | `root_category` median: cũ → mới | CPU Elasticsearch: cũ / mới | CPU ES mỗi request: cũ / mới |
|---:|---:|---|---:|---:|---:|
| 1 000 | 374 → **309** | 0 / 0 | 40 → 43 ms | 642% / 723% | 1,7 / 2,3 %·s |
| 10 000 | 36 → 416 | 0 / 0 | 914 → 32 ms | 970% / 708% | 27 / 1,7 %·s |
| 30 000 | 10 → 393 | 0 / 0 | 3 678 → 35 ms | 1 015% / 857% | 101 / 2,2 %·s |
| 60 000 | 6,6 → 340 | `root_category` 95,5% / 0 | 5 341 → 43 ms | 981% / 970% | 149 / 2,9 %·s |

"CPU ES mỗi request" là CPU trung bình của Elasticsearch chia cho req/s: phần CPU Elasticsearch mà một request tiêu tốn. Median của cách mới dưới tải khá ổn
định theo kích thước: 26–47 ms cho mọi kịch bản browse, riêng `q_narrow` là 47–60 ms.

### Trang chủ dưới tải (16 người xem đồng thời, 45 giây)

| Catalog | Lượt xem/s: cũ → mới | Lượt xem lỗi: cũ / mới | Thời gian chờ trang (mới) median / p95 |
|---:|---:|---|---:|
| 1 000 | 58 → 578 | 0 / 0 | 24 / 41 ms |
| 10 000 | 3,0 → 421 | 100% / 0 | 35 / 55 ms |
| 30 000 | 2,8 → 286 | 100% / 0 | 53 / 75 ms |
| 60 000 | 2,9 → 176 | 100% / 0 | 85 / 126 ms |

### Kết quả có như nhau không

| Catalog | Trang so sánh | Khác biệt | Trang có số đếm facet khác | `relevance` + `q`: số dòng chung ở trang 1 | Cách cũ không trả lời được |
|---:|---:|---:|---:|---|---|
| 1 000 | 100 | 0 | 0 | `q_broad` 8/20 | — |
| 10 000 | 115 | 0 | 10 | `q_broad` 6/20, `q_narrow` 16/20 | — |
| 30 000 | 120 | 0 | 25 | `q_broad` 5/20, `q_narrow` 9/20 | — |
| 60 000 | 90 | 0 | 20 | `q_broad` 6/20, `q_narrow` 14/20 | `all`, `home_newest` × 5 sort (`503` vượt cap); cách mới trả 57 782 và 60 000 Product |

"Khác biệt" tính trên tổng, thứ tự Product, SKU đại diện, giá và tập option facet của mọi trang, trừ thứ tự `relevance` khi có `q`. Với kịch bản này, script chỉ
so tổng và tập dòng.

### Chi phí của projection

| | 1 000 | 10 000 | 30 000 | 60 000 |
|---|---:|---:|---:|---:|
| Dựng toàn bộ `product_cards` | 2,9 s | 6,3 s | 12,3 s | 23,5 s |

[projection_check.py](../../loadtest/search-bench/projection_check.py) chạy trên catalog 10 000:

- Đổi giá một SKU: thẻ Product cập nhật sau 1,0 s.
- Tombstone toàn bộ SKU của một Product: thẻ biến mất sau 1,0 s và không còn trong kết quả tìm kiếm.
- Reindex sang `products_v2` và đổi alias: projector dựng lại trong 8,8 s. Trong lúc đó tìm kiếm quay về grouping và không có request nào khác `200`.

### Đọc kết quả

**1. Không còn tuyến tính theo số Product khớp.** Khi chạy một mình, cách mới giữ 10–20 ms ở mọi kịch bản và mọi kích thước. Mỗi request là một lần tìm
kiếm cỡ trang, thay vì ceil(P/500) lần composite. So với `es_floor_root` (2–4 ms), phần còn lại là `inner_hits`, sort nested, facet `reverse_nested`, PIT và JSON.

**2. Elasticsearch vẫn làm việc O(P), nhưng nhanh hơn khoảng 50 lần.** Sort nested và facet vẫn phải duyệt mọi SKU khớp, chỉ là trong Lucene, không qua
nhiều round trip và `top_hits`. Điều này lộ ra ở trang chủ, nơi tập khớp là toàn catalog:

- Sức chịu giảm 578 → 176 lượt xem/s khi catalog đi 1k → 60k, p95 tăng 41 → 126 ms.
- Khi duyệt danh mục, CPU Elasticsearch mỗi request giảm 16 lần ở 10k và 52 lần ở 60k so với cách cũ, nhưng vẫn tăng nhẹ theo catalog
  (1,7 → 2,9 %·s), chứ không về hằng số.

Với catalog cỡ triệu Product, trang chủ vẫn sẽ chậm dần. Hai việc rẻ có thể làm tiếp, đều **chưa đo**:

- Cho trang chủ bỏ facet: trang chủ không hiển thị facet nhưng mỗi lời gọi vẫn tính.
- Cache hai khối trang chủ ở frontend.

**3. Ở catalog rất nhỏ, cách mới không lợi cho duyệt dưới tải.** Ở 1 000 Product:

- Throughput duyệt giảm 17% (374 → 309 req/s); CPU Elasticsearch mỗi request tăng 36%.
- `q_narrow` dưới tải chậm hơn (median 60 so với 18 ms). Đây là chi phí cố định của truy vấn `nested`, gồm cả `multi_match` fuzzy trên nested document, sort
  nested và facet `reverse_nested`, mà với vài trăm Product khớp thì quét thẳng còn rẻ hơn.
- Trang chủ vẫn nhanh gấp 10 lần, và p95 của mọi kịch bản browse thấp hơn cách cũ.

Từ 10 000 Product, cách mới tốt hơn ở mọi kịch bản. Hai cách hoà nhau ở đâu đó giữa 1 000 và 10 000; khoảng này chưa đo.

**4. Truy vấn hẹp không còn bị truy vấn rộng kéo chậm.** Cách cũ ở 60k: `leaf_category` 47 ms khi chạy một mình nhưng 584 ms dưới tải. Cách mới: 13 ms một
mình, 38 ms dưới tải. Tải tổng của Elasticsearch không còn bị vài truy vấn rộng chiếm hết.

**5. Kết quả như nhau, trừ hai điểm đã biết.** 425 trang không có khác biệt. Hai ngoại lệ:

- **Thứ tự `relevance` khi có `q`** khác đáng kể: chỉ 5–16 trên 20 dòng của trang 1 trùng nhau.
  - **Nguyên nhân:** catalog tổng hợp có rất nhiều Product gần cùng điểm (tên cùng khuôn), và điểm BM25 tính theo shard. Document SKU được định tuyến theo
    `sku_id`, document Product theo `product_id`, nên thống kê mỗi shard khác nhau.
  - **Phạm vi:** tổng và tập kết quả không đổi. Contract không cam kết điểm, nhưng thứ tự hiển thị cho từ khoá phổ biến **sẽ đổi** khi bật cờ.
  - **Cần quyết định:** chấp nhận thay đổi này hay không là việc của chủ sản phẩm. `dfs_query_then_fetch` có thể làm điểm ổn định hơn nhưng tốn thêm một round
    trip và chưa đo.
- **Số đếm facet:** khác ở 10–25 trang mỗi kích thước, vì `cardinality` của cách cũ xấp xỉ. Ở 10k, đếm độc lập bằng cách quét index SKU cho thấy cách mới đúng
  tuyệt đối (ví dụ `color:s:den`: cách mới 4 071, đếm thật 4 071, cách cũ 4 013).

**6. Cái giá chấp nhận được ở quy mô đã đo.**

- Dựng toàn bộ 60 000 Product mất 23,5 s. Trong lúc đó tìm kiếm tự quay về cách cũ, nên một lần full reindex chỉ làm hiệu năng tụt tạm thời, không gây lỗi.
- Độ trễ phản chiếu khoảng 1 s.
- Index thứ hai chứa lại toàn bộ SKU nên dung lượng xấp xỉ gấp đôi. Dung lượng thực chưa đo.

## Không chứng minh được

- **Dung lượng production.** Một node Elasticsearch, heap 1 GB, không replica, k6 cùng máy trên laptop có thể hạ xung (xem "Độ lặp lại"). Cluster nhiều node chia
  shard ra nhiều máy sẽ cho số tuyệt đối khác. Quan hệ tuyến tính theo số Product khớp thì không đổi, vì nó đến từ thuật toán.
- **Phân bố dữ liệu thật.** Catalog tổng hợp, chia đều theo lá; mô tả ngắn; tên có từ vựng nhỏ. Catalog thật lệch hơn (danh mục lớn, nhiều SKU hơn mỗi Product),
  nên chi phí theo Product khớp có thể khác.
- **Tải ghi đồng thời.** Không có indexing (catalog, tồn kho, review) trong lúc đo, trong khi production vẫn ghi liên tục và refresh mỗi giây.
- **Tổ hợp tải thật.** Trang chủ và duyệt được đo riêng; production chạy cả hai cùng lúc trên cùng Elasticsearch, nên sức chịu thực tế thấp hơn từng số riêng.
  Lần `browse` không gồm lời gọi facet đi kèm mỗi trang danh mục (rẻ, xem mục 7).
- **Suggest và cây danh mục.** Không đo `GET /api/v2/search/suggestions` (ngân sách 2 giây) và `GET /api/v2/search/categories` (Next.js cache 60 giây).
- **Thiết kế thay thế (phần 1).** `es_floor_root` là mức sàn tham chiếu, không phải số đo của index nested; phần 2 đo index nested thật.
- **Projection dưới tải ghi (phần 2).** Đã kiểm tra tính đúng khi ghi (đổi giá, tombstone, đổi alias) nhưng chưa đo độ trễ phản chiếu hay chi phí
  Elasticsearch khi pipeline indexing ghi liên tục. Mỗi lần ghi một SKU, cả document Product được ghi lại.
- **Chuyển lease giữa replica (phần 2).** Projector chạy dưới lease với vị trí change feed lưu bền. Hành vi này mới có unit test (`ProductCardProjectorTest`),
  chưa thử tắt replica đang giữ lease trên cluster.
- **Dung lượng index (phần 2).** Chưa đo kích thước `product_cards` so với `products`.
- **Thứ tự hai cách đo throughput (phần 2).** Cách cũ luôn chạy trước cách mới; latency 1 VU thì xen kẽ nên không bị ảnh hưởng.

## Lần chạy

| Ngày (giờ máy) | Lệnh | Ghi chú |
|---|---|---|
| 2026-10-16 12:44 | `scripts/ci/search-bench.sh 1000 10000 30000 60000` | Lần đầu, chưa có kịch bản trang chủ và facet. Duyệt: 347 / 26,2 / 7,8 / 5,8 req/s |
| 2026-10-16 13:02 | `scripts/ci/search-bench.sh 60000` | Chạy lại để giữ log lỗi đầy đủ của Search và Elasticsearch (6 trên 6 lỗi `500` là `Time exceeded`) |
| 2026-10-16 13:22 | `scripts/ci/search-bench.sh 1000 10000 30000 60000` | **Lần chính** cho mọi bảng ở trên: thêm `home_newest`, `home_promotion`, `home_page`, `facet_root` và lần throughput trang chủ. Catalog giống hệt lần đầu (cùng seed) |
| 2026-10-16 14:15 | `SEARCH_JAR_SOURCE=<jar đã sửa> ROUNDS=5 scripts/ci/search-bench.sh 60000` (script khi đó chỉ có một instance; nay tương đương `IMPLS=grouping`) | Kiểm chứng bản sửa mục 6: 24 lỗi Elasticsearch `500` "Time exceeded", cả 24 thành `504`, 0 `503` |
| 2026-10-16 18:40 | `SEARCH_JAR_SOURCE=<jar có Search ADR-027> scripts/ci/search-bench.sh 1000 10000 30000 60000` | **Phần 2:** cũ và mới trên cùng dữ liệu, tham số như lần đầu. Jar build từ HEAD `0b71bdcd` cộng thay đổi chưa commit của Search ADR-027 (và thay đổi reindex chưa commit trong cây, không nằm trên đường truy vấn). Ở lần này máy nhanh hơn lần chính khoảng 40% với cách cũ (ví dụ `all` ở 30k là 1 745 so với 3 185 ms), nên chỉ so cũ với mới trong cùng lần chạy |
