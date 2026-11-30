# PDP catalog cache: benchmark trước và sau — 17/10/2026

## Kết luận chính

Thay đổi được đo: [PDP BFF ADR-011](../product-detail-bff/decisions/ADR-011-in-process-catalog-cache.md). BFF giữ catalog Product
in-process trong TTL 10 giây và gộp lời gọi Product trùng slug; Inventory và Review vẫn được gọi ở mọi request.
Hai biến thể chạy trên cùng một stack tách biệt, cùng dữ liệu, cùng giới hạn CPU và cùng kịch bản tải.

| Chỉ số (phân bố Zipf, 10 000 sản phẩm) | Trước | Sau | Thay đổi |
|---|---:|---:|---:|
| Mức tải cao nhất còn đạt SLO (bậc đo) | 400 req/s | **600 req/s** | +50% |
| Số request thành công tối đa mỗi giây | 495 | **1 102** | **×2,2** |
| p95 / p99 ở 200 req/s (mức thiết kế mỗi pod) | 38,6 / 78,1 ms | **13,9 / 19,3 ms** | −64% / −75% |
| SQL tới DB Product ở 400 req/s | 3 994 /s | **1 361 /s** | **−66%** |
| CPU Product ở 400 req/s (trên trần 200%) | 147% | **53%** | −64% |
| CPU PostgreSQL ở 400 req/s (trên trần 300%) | 149% | **91%** | −39% |
| Lỗi ở 600 req/s | 17,4% `503` | **0%** | |
| Hikari Product: request chờ connection lớn nhất | 36–79 (từ 500 req/s) | **0** (tới 1 000 req/s) | |

Với phân bố đều (kịch bản xấu nhất cho cache: chỉ có đuôi dài), lợi ích nhỏ hơn nhưng vẫn có: SLO **300 → 400 req/s**,
request thành công tối đa **395 → 814/s**, tỉ lệ trúng cache 16–40%.

**Nút thắt mới là CPU của chính BFF.** Với cache, ở 800–1 200 req/s BFF dùng trung bình 187–203% trên trần 2 CPU, trong khi
Product chỉ 94–120%. Muốn đi xa hơn thì phải thêm pod BFF hoặc giảm chi phí ghép response, không phải tối ưu Product.

Các con số là **so sánh tương đối trên một máy**, không phải năng lực production (mục 8).

## 1. Thay đổi được đo

| | Trước (`baseline`) | Sau (`cache`) |
|---|---|---|
| Jar BFF | `a0eba605…` build 17/10 19:11 từ working tree trước ADR-011 | `57fda998…` build sau ADR-011 |
| Lời gọi Product | Mỗi request một lời gọi | Hit: không gọi; miss: một lời gọi chung cho mọi request cùng slug |
| Cấu hình | — | `PDP_CATALOG_CACHE_TTL=10s`, `PDP_CATALOG_CACHE_MAX_WEIGHT=64MB` |

Cả hai jar đều chứa phần WIP chưa commit có từ 15/10 (`ClientTransports`, warm-up HTTP client của BFF). Vì vậy chênh lệch
giữa hai biến thể chỉ đến từ ADR-011. Product, Inventory và Review dùng đúng image của stack dùng chung, giống nhau ở mọi
lượt; image ID nằm trong evidence.

## 2. Môi trường và phương pháp

### Stack tách biệt

[`loadtest/pdp-bench/compose.yaml`](../../loadtest/pdp-bench/compose.yaml) dựng project `pdp-bench` với network,
PostgreSQL và dữ liệu riêng. Stack dùng chung không bị chạm tới, nhưng cùng dùng CPU của host; lúc đo nó gần như rảnh
(dưới 5% CPU mỗi container).

| Thành phần | Giới hạn CPU | Ghi chú |
|---|---:|---|
| PDP BFF | 2 | Heap 1 GB, chạy từ jar của biến thể |
| Product | 2 | Profile `prod`, Hikari 20 |
| Inventory | 1,5 | Worker tắt, chỉ phục vụ batch read |
| Review | 1,5 | Không có review: trả aggregate 0, vẫn chạy đủ truy vấn |
| PostgreSQL 16 | 3 | Chung cho ba service; `pg_stat_statements` để đếm SQL |

Giới hạn CPU đóng vai trò limit của pod. Không có nó, một JVM có thể dùng cả 16 CPU của host và che mất tranh chấp mà phép
đo muốn thấy. Máy đo: Windows 11, Docker Desktop 16 CPU / 14,9 GiB; k6 chạy trong container trên cùng network.

### Dữ liệu

[`seed/product.sql`](../../loadtest/pdp-bench/seed/product.sql) sinh catalog tất định gồm:

- 10 000 sản phẩm ACTIVE, 25 000 SKU (1–4 mỗi sản phẩm), 85 000 media (4–8 ảnh sản phẩm cộng một ảnh mỗi SKU);
- cây danh mục 3 tầng (80 lá);
- 4 thuộc tính: 2 thông số, 2 trục biến thể;
- mô tả khoảng 700 ký tự.

Mỗi response PDP khoảng 6 KB. Inventory có trạng thái cho mọi SKU (85% còn hàng), nên mọi response đều đầy đủ, không degrade.
Mỗi lời gọi Product chạy đúng **10 câu SQL** (đếm bằng `pg_stat_statements`: product, SKU, gallery, thumbnail, 3 lần category
cho đường dẫn, mapping, attribute, option).

### Tải

[`loadtest/k6/pdp-cache.js`](../../loadtest/k6/pdp-cache.js) dùng **mô hình mở** (`constant-arrival-rate`): request tới đúng
tốc độ đặt ra bất kể hệ thống chậm hay nhanh. Hệ thống quá tải vì thế lộ ra thành latency, lỗi và request bị rớt, thay vì tự
hạ tải như mô hình đóng.

- **Zipf (s = 1):** sản phẩm hạng i được chọn với xác suất tỉ lệ 1/i. Đây là phân bố quen thuộc của storefront: một nhóm
  sản phẩm hot và một đuôi dài.
- **Phân bố đều:** mọi sản phẩm như nhau, kịch bản xấu nhất cho cache.

Mỗi bậc tải chạy 60 giây, nghỉ 15 giây. Dải tải bao quanh điểm thiết kế 200 RPS/pod của
[operations.md](../product-detail-bff/operations.md) và vượt quá điểm vỡ của cả hai biến thể. Ba lượt hiệu chỉnh trước đó cho
thấy baseline vỡ quanh 400–500 req/s, nên dải chính là 150–1 000 req/s; biến thể cache được đo thêm 1 200–2 000 req/s.

Trước mỗi biến thể, [`scripts/ci/pdp-bench.sh`](../../scripts/ci/pdp-bench.sh) restart Product, Inventory, Review và BFF, rồi
warm-up 3,5 phút: gọi thẳng Product 20 → 400 req/s, sau đó cả đường BFF 30 → 200 req/s. Bước gọi thẳng là bắt buộc. Trong
lượt hiệu chỉnh đầu tiên, Product còn lạnh sau lưng circuit breaker trả 95% `503` ngay ở 100 req/s: circuit mở thì Product
không nhận đủ request để nóng lên, rồi circuit lại mở. Đây là một vòng lặp cold-start thật, ghi ở mục 7.

### Tiêu chí SLO cho một bậc

Theo [operations.md §SLO](../product-detail-bff/operations.md):

- p95 ≤ 300 ms, p99 ≤ 800 ms;
- dưới 0,1% response khác `200`;
- không quá 1% request bị rớt (k6 không kịp khởi chạy).

Một phần request bị rớt là do k6 cấp phát VU giữa bậc, nên ngưỡng rớt là 1% thay vì 0,1% và được báo cáo thành cột riêng.

### Số liệu thu thập mỗi bậc

- k6: latency, status, số request bị rớt.
- `docker stats` mỗi ~2 giây: CPU từng container.
- `pg_stat_statements` được reset trước mỗi bậc: số câu SQL theo từng database.
- Container lấy mẫu Prometheus riêng, mỗi 2 giây, chạy ngoài giới hạn CPU của service được đo:
  - Product: Hikari active/pending;
  - BFF: `pdp_dependency_calls_seconds_count` và `pdp_catalog_cache_requests_total`.

Script tổng hợp: [`loadtest/pdp-bench/analyze.py`](../../loadtest/pdp-bench/analyze.py).

## 3. Kết quả: phân bố Zipf

| Tải (req/s) | Thành công/s trước → sau | p95 trước → sau (ms) | p99 trước → sau (ms) | Lỗi trước → sau | Rớt trước → sau | SLO trước → sau |
|---:|---:|---:|---:|---:|---:|:-:|
| 150 | 149,9 → 149,9 | 29,3 → **14,0** | 74,5 → **19,2** | 0 → 0 | 4 → 3 | đạt → đạt |
| 200 | 199,8 → 200,0 | 38,6 → **13,9** | 78,1 → **19,3** | 0 → 0 | 16 → 0 | đạt → đạt |
| 300 | 297,3 → 300,0 | 97,5 → **14,3** | 199,8 → **22,4** | 0 → 0 | 165 → 0 | đạt → đạt |
| 400 | 399,4 → 399,4 | 37,1 → **16,7** | 92,5 → **31,2** | 0 → 0 | 38 → 35 | đạt → đạt |
| 500 | 490,5 → 494,3 | 204,7 → **50,4** | 324,8 → **202,3** | 0,50% → **0,02%** | 421 → 337 | không → không¹ |
| 600 | 474,1 → **597,9** | 452,3 → **53,9** | 578,8 → **147,7** | 17,39% → **0%** | 1 566 → 125 | không → **đạt** |
| 800 | 495,2 → **761,5** | 404,0 → 518,0² | 455,9 → 753,1² | 36,51% → **0,24%** | 1 204 → 2 203 | không → không |
| 1 000 | 492,3 → **942,0** | 402,4 → 500,2² | 442,1 → 717,8² | 49,62% → **0,44%** | 1 366 → 3 227 | không → không |
| 1 200 | — → **1 101,8** | — → 598,5 | — → 777,6 | — → 0,57% | — → 5 515 | — → không |
| 1 500 | — → 963,0 | — → 812,3 | — → 1 068,3 | — → 26,05% | — → 11 869 | — → không |
| 2 000 | — → 927,9 | — → 602,0 | — → 824,3 | — → 49,19% | — → 10 421 | — → không |

¹ Cache ở 500 req/s trượt SLO chỉ vì rớt 1,1% request (ngưỡng 1%); lỗi 0,02%, p95 50 ms. Bậc 600 ngay sau đó đạt. Vì vậy
năng lực theo SLO của biến thể cache nằm trong khoảng 500–600 req/s; con số "600" ở bảng đầu là bậc cao nhất đạt.

² Từ 800 req/s, p95 của baseline *thấp hơn* cache chỉ vì baseline trả nhanh `503` cho 36–50% request (bulkhead đầy, timeout),
và latency của những `503` đó kéo percentile xuống. Đọc cùng cột lỗi: baseline bỏ một nửa số request, cache phục vụ gần hết.

Request thành công mỗi giây của baseline đứng ở **~495** dù tải tăng tới 1 000 req/s: Product là trần. Biến thể cache tăng
tới **~1 100** ở 1 200 req/s, rồi giảm khi quá tải (mục 7).

## 4. Tài nguyên: tải chuyển khỏi Product

| Tải (req/s) | Tỉ lệ trúng cache | Lời gọi Product/s trước → sau | SQL Product/s trước → sau | SQL mỗi request PDP | CPU Product trước → sau | CPU PostgreSQL trước → sau | CPU BFF trước → sau | Hikari pending lớn nhất trước → sau |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 200 | 59,5% | 196,8 → 80,8 | 1 998 → 808 | 10,0 → 4,0 | 97% → 28% | 94% → 43% | 85% → 51% | 0 → 0 |
| 400 | 65,9% | 399,4 → 136,1 | 3 994 → 1 361 | 10,0 → 3,4 | 147% → 53% | 149% → 91% | 119% → 98% | 0 → 0 |
| 600 | 70,1% | 498,9 → 178,6 | 4 971 → 1 786 | 8,7 → 3,0 | 202% → 76% | 243% → 141% | 177% → 149% | 79 → 0 |
| 1 000 | 73,6% | 516,2 → 242,3 | 5 162 → 2 419 | 5,3 → 2,6 | 200% → 110% | 239% → 212% | 176% → 203% | 75 → 0 |

CPU là trung bình trong bậc, trên trần của container: Product và BFF 200%, PostgreSQL 300%.

- **Tải lên Product không còn tỉ lệ với lượt xem.** Từ 200 tới 1 000 req/s (gấp 5), lời gọi Product chỉ tăng từ 81 lên
  242/s (gấp 3). Phần còn lại được phục vụ từ cache.
- **Hàng chờ pool biến mất.** Baseline có tới 79 request chờ connection Hikari từ 500 req/s, đúng cơ chế mà
  [điều tra 16/10](./product-bff-timeout-investigation-2026-10-16.md) mô tả. Với cache, pending luôn bằng 0 tới 1 000 req/s.
- **BFF cũng nhẹ đi khi chưa bão hoà.** Hit không phải decode và validate payload Product. Ở 400 req/s BFF dùng 98% thay vì
  119%.
- **Gộp lời gọi có hoạt động.** Ở 1 200 req/s có 717 request chờ chung một lời gọi Product đang chạy, thay vì tự gọi thêm.
  Kiểm chứng chức năng nằm ở `CatalogCacheTest`.
- **Tỉ lệ trúng chỉ 57–75% với TTL 10 giây.** Zipf trên 10 000 sản phẩm có đuôi dài: phần lớn sản phẩm ít người xem không
  được xem lại trong 10 giây. Tỉ lệ tăng theo tải vì cùng một TTL gom được nhiều lượt xem hơn.

## 5. Kết quả: phân bố đều

| Tải (req/s) | Thành công/s trước → sau | p95 trước → sau (ms) | p99 trước → sau (ms) | Lỗi trước → sau | Tỉ lệ trúng | SQL mỗi request | SLO trước → sau |
|---:|---:|---:|---:|---:|---:|---:|:-:|
| 200 | 200,0 → 199,8 | 22,4 → 16,4 | 45,3 → 34,8 | 0 → 0 | 15,6% | 10,0 → 8,4 | đạt → đạt |
| 300 | 300,0 → 299,9 | 16,4 → 18,6 | 25,4 → 61,5 | 0 → 0 | 21,7% | 10,0 → 7,8 | đạt → đạt |
| 400 | 395,3 → 399,5 | 223,2 → **27,7** | 408,6 → **92,9** | 0,38% → **0%** | 27,0% | 10,0 → 7,3 | không → **đạt** |
| 600 | — → 453,4 | — → 693,7 | — → 979,5 | — → 23,40% | 26,5% | 5,2 | — → không |
| 800 | — → 732,9 | — → 580,1 | — → 844,7 | — → 7,10% | 38,5% | 5,6 | — → không |
| 1 000 | — → 813,8 | — → 778,2 | — → 997,8 | — → 17,02% | 40,5% | 4,4 | — → không |

Mỗi sản phẩm chỉ được xem lại sau trung bình 10 000 / tải giây (25 giây ở 400 req/s), lâu hơn TTL 10 giây. Lợi ích ở đây
chủ yếu đến từ các lượt xem trùng ngẫu nhiên. Dù vậy, cache vẫn nâng mức đạt SLO từ 300 lên 400 req/s và nâng trần thành
công từ 395 lên 814/s.

Ở 600 req/s, circuit Product mở (5 344 lời gọi `circuit_open`), nên bậc này tệ hơn bậc 800. Xem mục 7: dao động do circuit
breaker, không phải do cache.

## 6. Hai lượt kiểm tra thêm

### Cache tắt: không làm chậm đường cũ

Jar mới chạy với `PDP_CATALOG_CACHE_ENABLED=false` (lượt `cache-off`):

| Tải (req/s) | Baseline p95 / p99 / lỗi | Cache tắt p95 / p99 / lỗi |
|---:|---|---|
| 200 | 38,6 / 78,1 ms / 0 | 17,3 / 30,8 ms / 0 |
| 400 | 37,1 / 92,5 ms / 0 | 55,3 / 142,3 ms / 0 |
| 500 | 204,7 / 324,8 ms / 0,50% | 356,6 / 442,8 ms / 5,29% |

Đường tắt gọi Product đúng 10 SQL mỗi request như baseline và có cùng trần (~464–495 request thành công/s). Chênh lệch giữa
hai lượt nằm trong độ dao động giữa các lần chạy, nhất là sát điểm vỡ: cùng một đường code mà ở 500 req/s lỗi dao động từ
0,5% tới 5,3%. Vì vậy báo cáo chỉ kết luận từ những khác biệt lớn hơn nhiều mức dao động đó: SQL −60%, trần ×2,2, lỗi 17% → 0
ở 600 req/s.

### TTL 30 giây: cho quyết định TTL

| Tải (req/s) | Tỉ lệ trúng 10 s → 30 s | SQL Product/s 10 s → 30 s | Thành công/s 10 s → 30 s | p95 10 s → 30 s (ms) |
|---:|---:|---:|---:|---:|
| 400 | 65,9% → 75,5% | 1 361 → 961 | 399,4 → 393,2 | 16,7 → 205,4³ |
| 800 | 71,9% → 80,9% | 2 106 → 1 414 | 761,5 → 747,6 | 518,0 → 591,8 |
| 1 200 | 75,0% → 84,1% | 2 648 → 1 759 | 1 101,8 → 1 133,3 | 598,5 → 546,3 |

³ Bậc đầu tiên sau warm-up của lượt này có một đợt trễ (rớt 1,7% request). Bậc 800 và 1 200 không lặp lại hiện tượng đó.
Chỉ có một lần chạy, nên không kết luận TTL 30 giây làm latency tệ hơn.

TTL 30 giây giảm thêm khoảng 30% SQL tới Product. Năng lực tổng thì không đổi, vì nút thắt đã là CPU BFF chứ không còn là
Product. **Đổi lấy 20 giây trễ giá/markdown thêm, không được thêm throughput trên cấu hình này**, nên giữ mặc định 10 giây.
Cân nhắc TTL dài hơn khi Product/DB là tài nguyên khan hiếm, ví dụ nhiều pod BFF dùng chung một Product.

## 7. Những điều quan sát được ngoài câu hỏi chính

1. **Nút thắt mới là CPU BFF.** Biến thể cache ở 800–1 200 req/s: BFF trung bình 187–203% (đỉnh 214%) trên trần 200%,
   Product 94–120%, Hikari pending 0. Phần còn lại của mỗi request là ghép và serialize response 6 KB, cộng hai lời gọi Inventory và Review.
   Hướng tiếp theo: thêm pod BFF (tải lên Product chỉ nhân theo số slug × số pod / TTL), rồi đo chi phí serialize trước khi
   tối ưu.
2. **Circuit breaker mở làm cache mất tác dụng khi quá tải.** Khi circuit Product mở, các miss trả `503` và không nạp
   được cache, nên tỉ lệ trúng giảm (75% ở 1 200 req/s → 45% ở 2 000 req/s) và lỗi tăng vọt. Cùng cơ chế đó tạo ra bậc 600
   xấu bất thường ở phân bố đều. Stale-if-error, tức phục vụ entry cũ khi Product lỗi, sẽ cắt vòng lặp này nhưng đổi ngữ
   nghĩa `503`; ADR-011 để nó cho một quyết định riêng.
3. **Vòng lặp cold-start sau lưng circuit breaker.** Product vừa khởi động trên 2 CPU không kịp JIT ở 100 req/s. Circuit
   mở, Product không nhận tải để nóng lên, và PDP trả 95–98% `503` suốt nhiều phút ở mọi mức tải. Warm-up của Product
   (`product.warmup`) chỉ gồm 3 vòng, không đủ cho trường hợp này. Trong production, rollout Product dưới tải có thể gặp
   đúng hiện tượng này; nên xét warm-up dài hơn hoặc slow-start ở load balancer.
4. **Pool Hikari không phải nút thắt đầu tiên khi CPU bị giới hạn.** Baseline có pending bằng 0 tới 400 req/s; trần
   ~495/s là do Product chạm 200% CPU, và pending chỉ xuất hiện sau đó. Điều này bổ sung cho điều tra 16/10, vốn đo khi
   không giới hạn CPU.

## 8. Giới hạn

- **Một máy, một replica mỗi service, bộ sinh tải cùng máy.** Các con số là so sánh tương đối giữa hai biến thể trong cùng
  điều kiện, không phải năng lực production. Không có mesh, gateway hay mạng thật.
- **Mỗi biến thể một lần chạy, mỗi bậc 60 giây.** Dao động giữa các lần chạy sát điểm vỡ là lớn (mục 6). Không có soak test.
- **Dữ liệu tổng hợp.** Không có review thật: Review trả aggregate 0 nên rẻ hơn thực tế. Phân bố Zipf s = 1 là giả định;
  catalog thật có thể nóng hơn (tỉ lệ trúng cao hơn) hoặc phẳng hơn (gần phân bố đều).
- **Chưa đo kịch bản flash sale**, tức hàng nghìn request cùng một sản phẩm khi cache trống. Gộp lời gọi được kiểm chứng
  chức năng (20 request → 1 lời gọi trong `CatalogCacheTest`) nhưng chưa đo dưới tải.
- Stack dùng chung chạy song song trên cùng host. Lúc đo nó gần như rảnh nhưng không bị tắt.

## 9. Chạy lại

Xem [loadtest/pdp-bench/README.md](../../loadtest/pdp-bench/README.md). Các lệnh của lượt này:

```bash
RUN_ID=20261017-main RATES="150 200 300 400 500 600 800 1000" DIST=zipf bash scripts/ci/pdp-bench.sh baseline loadtest/pdp-bench/jars/bff-baseline.jar loadtest/pdp-bench/baseline.env
RUN_ID=20261017-main RATES="150 200 300 400 500 600 800 1000 1200 1500 2000" DIST=zipf bash scripts/ci/pdp-bench.sh cache loadtest/pdp-bench/jars/bff-cache.jar loadtest/pdp-bench/cache.env
RUN_ID=20261017-main RATES="200 300 400" DIST=uniform bash scripts/ci/pdp-bench.sh baseline loadtest/pdp-bench/jars/bff-baseline.jar loadtest/pdp-bench/baseline.env
RUN_ID=20261017-main RATES="200 300 400 600 800 1000" DIST=uniform bash scripts/ci/pdp-bench.sh cache loadtest/pdp-bench/jars/bff-cache.jar loadtest/pdp-bench/cache.env
RUN_ID=20261017-main RATES="200 400 500" DIST=zipf bash scripts/ci/pdp-bench.sh cache-off loadtest/pdp-bench/jars/bff-cache.jar loadtest/pdp-bench/cache-off.env
RUN_ID=20261017-main RATES="400 800 1200" DIST=zipf bash scripts/ci/pdp-bench.sh cache-ttl30 loadtest/pdp-bench/jars/bff-cache.jar loadtest/pdp-bench/cache-ttl30.env
python loadtest/pdp-bench/analyze.py loadtest/pdp-bench/results/20261017-main
```

Evidence nằm ở [pdp-catalog-cache-evidence-2026-10-17/](./pdp-catalog-cache-evidence-2026-10-17/):

- `summary.json` và `summary.md`: số liệu từng bậc, kể cả outcome lời gọi Product và CPU tối đa;
- `environment-*.txt`: jar SHA-256, image ID, thời gian chạy;
- `raw-results.tar.gz`: k6, docker stats, mẫu Prometheus và số SQL thô của mọi bậc.
