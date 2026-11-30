# Search: `product_cards` bắt buộc và paired cutover — 19/10/2026

## Kết quả chính

Đã chạy lại baseline, sửa code/tài liệu và đo bản mới bằng cùng harness. Ở tải trang chủ
30 lượt/giây, mặc định cũ không có lượt xem thành công; mặc định mới phục vụ đủ tải ở cả
10.000 và 60.000 Product. Khi chuẩn bị/chuyển thế hệ, pilot cũ có khoảng 63% lượt hoàn tất
bị lỗi và hơn 1.400 lượt bị bỏ; bản mới có **0 lỗi, 0 lượt bỏ, 0 invocation grouping**.

Đánh đổi đáng chú ý: tại 60k, chuẩn bị cards mất khoảng 130s và có thể làm propagation
trễ tương ứng; p99 browse mới vẫn gần 3s. Điểm swap ở lượt 30/s nằm sau cửa sổ tải, nên
đã bổ sung lượt 10/s để kiểm chứng tải thực sự đi qua swap. Chi tiết và giới hạn bên dưới;
không dùng số liệu benchmark 16/10 làm baseline cho báo cáo này.

Thay đổi: [Search ADR-029](../search/decisions/ADR-029-required-product-card-read-model.md).
Evidence trong repo: [tổng hợp benchmark](./search-required-read-model-evidence-2026-10-19/summary.json). Dữ liệu thô được lưu cùng kết quả chạy local.

## 1. Phạm vi thay đổi

Request mới bắt buộc đọc `product_cards` và cờ projector mặc định true. Projection chưa
sẵn sàng trả `503 ELASTICSEARCH_UNAVAILABLE` + `Retry-After: 2`; không tự chạy grouping.
Cursor v2 đã phát tiếp tục grouping và cursor v3 tiếp tục PIT riêng của nó.

FullReindexJob dựng/refresh cards từ physical SKU index đích trước khi chuyển năm alias
SKU/Category/cards trong một `_aliases` request. Vị trí feed được ghi vào generation riêng
trước publish, checkpoint run lưu target cards. Live projector và cutover/rollback dùng
chung lease; renew/release CAS và mọi write pin physical index. Rollback cũng chuẩn bị cards
trước. Cards cũ thuộc retirement cleanup, được giữ thêm nếu có search context/PIT còn mở.
Disk precondition tính cả bản sao cards. Chi tiết code/failure paths ở ADR-029.

Đây là hoàn thiện read-policy/lifecycle của projection có sẵn. Không viết lại nested query
của ADR-027, không đổi Product/Inventory hay business filtering/ranking contract.

## 2. Artifact và provenance

| Artifact | SHA-256 |
|---|---|
| Baseline jar, build **trước sửa code**, 20:01 ngày 19/10 Asia/Bangkok | `81a50257ebc8e08a6e8071dc53acb17ded51fc8686200e86f20fa5caa317a461` |
| Jar sau sửa và kiểm thử | `7b9121c7d812188e509afef6a87fe7b22247129a20c0f7596019ba40b6ecca39` |
| Fixture riêng, **cùng byte cho cả hai jar** | `364d7e487d7baba8662776eb24093ab44f1996c001446c2ca24b0145eb1c0d0e` |

Baseline là working tree của HEAD `cee1eb78e5810d9bcdcb049ed730fe9f297a40fe` cộng các thay đổi
đã có của người dùng; không coi HEAD đơn lẻ là đủ tái tạo artifact. Giữ nguồn baseline trong
`baseline-source.zip`, POM lấy từ chính jar tại `baseline-pom.xml`, manifest hash nguồn trước/sau
và fixture jar nhỏ trong evidence. Jar service lớn nằm tại `.tmp/search-required-bench/` và
không đưa vào repository. Runner copy jar riêng trước mỗi lượt rồi xóa bản copy sau khi đo.

## 3. Môi trường và phương pháp

- Windows 11 + Docker Desktop, 16 logical CPU, 14,87 GiB dành cho Docker.
- Compose project/network/volume riêng `search-read-model-bench`; không seed/đổi index của
  stack chia sẻ. Elasticsearch 8.11.0 + ICU, **4 CPU**, heap 1 GB; Search Java 21, **2 CPU**,
  heap 512 MB. Cùng compose/image/harness cho cả ba biến thể.
- Tracing sampling 0. Kafka trỏ cổng đóng; scheduled business jobs tắt. Fixture có HTTP API
  chỉ ở test scope, không nằm trong production service jar.
- Seed 20261016, 10.000 Product / 30.093 SKU và 60.000 Product / 179.548 SKU; cùng schema và
  dữ liệu cho mọi biến thể. Dọn generation SKU/Category của kích thước trước rồi mới seed.
- `constant-arrival-rate`: **30 lượt/giây**, warmup 30s, mỗi ca thường 45s. Một lượt trang
  chủ gọi đồng thời hai query `newest` và `has_promotion`; browse luân phiên năm query theo
  số lượt toàn scenario. Preallocate 128 VU, max 256; client timeout và graceful stop 30s.
- Pilot cũ và bản mới chờ projection ready trước warmup. Baseline mặc định cũ phục vụ
  grouping theo đúng cấu hình của nó. Không build hoặc chạy test trong các lượt so sánh chính.
- Không dừng benchmark Inventory do một tác vụ khác quản lý. `environment.json` và Docker
  resource samples ghi các container khác; CPU/disk/host vẫn có thể ảnh hưởng kết quả.

**Định nghĩa số đo:** latency trang chủ là thời gian hoàn tất cả hai request; view lỗi khi
ít nhất một request lỗi. Failure rate tính trên lượt hoàn tất; `dropped_iterations` là lượt
không khởi chạy được, báo riêng. Một ca 45s có khoảng 1.350 lượt dự kiến (biên executor có thể lệch một lượt). Thời gian k6 gồm phần drain,
vì vậy không lấy rate trên toàn thời gian drain làm throughput trong cửa sổ arrival. p95/p99
"mọi outcome" bao gồm lỗi/timeout; latency chỉ trên lượt thành công được lưu riêng.

Các case dùng cùng JVM theo thứ tự warmup trang chủ → trang chủ → browse → cutover.
Không restart/drain riêng giữa trang chủ và browse: **browse là tải tiếp nối sau trang chủ**,
có thể chịu backlog/recovery từ case trước, không phải phép đo năng lực browse độc lập.

### Ba biến thể

1. `baseline-default-final`: jar cũ, cấu hình mặc định (grouping).
2. `baseline-cards-ready`: **cùng jar cũ**, chỉ bật pilot; tách hiệu năng steady state khỏi
   rủi ro fallback khi cutover.
3. `required-default`: jar mới, mặc định mới, không override cờ.

### Ca cutover dưới tải

Clone SKU/Category vào generation riêng bằng ES `_reindex` **trước** cửa sổ đo. Tại t≈10s của
tải trang chủ 90s, fixture resume **FullReindexJob thật từ checkpoint CUTOVER**. Ở jar cũ,
job đổi bốn alias rồi projector dựng cards sau; ở jar mới, job chuẩn bị cards trước và
đổi cả năm alias. Vòng poll có ngân sách 140s sau trigger; HTTP điều khiển/probe đang chạy
có thể làm thời gian thực vượt mốc này. Không khớp lúc dừng được báo **chưa hội tụ**, không
coi số giây quan sát là thời gian build thành công.
Giữ một cursor v3 và tiếp tục nó mỗi khoảng 10s, tránh nhầm PIT tự hết hạn với việc index bị xóa.

**Không đo:** export upstream, verification catalog, Kafka catch-up, Gateway, frontend hay
các service tài chính. Fixture cố ý không có Inventory snapshot session nên
`checkpoint.tail_replay=INCOMPLETE` là dự kiến (snapshot driver có thể chụp DONE trước
bookkeeping cuối; xem log thiếu session); không được suy ra full pipeline production
đã được benchmark thành công từ status COMPLETED này. Full pipeline được kiểm bằng integration
suite riêng, gồm export stubs, Kafka và Elasticsearch thật.

## 4. Kết quả đo

### 4.1. Trang chủ, 30 lượt/giây, cửa sổ 45s

Latency dưới đây tính trên **mọi outcome**, bao gồm timeout.

| Product | Biến thể | Thành công / hoàn tất | Lượt bỏ | View lỗi | p95 ms | p99 ms |
|---:|---|---:|---:|---:|---:|---:|
| 10.000 | Cũ, mặc định grouping | 0 / 512 | 839 | 100% | 30 008 | 30 013 |
| 10.000 | Cũ, pilot đã ready | 1 351 / 1 351 | 0 | 0% | 21 | 41 |
| 10.000 | Mới, mặc định | 1 351 / 1 351 | 0 | 0% | 22 | 38,5 |
| 60.000 | Cũ, mặc định grouping | 0 / 512 | 839 | 100% | 30 004 | 30 011,9 |
| 60.000 | Cũ, pilot đã ready | 1 350 / 1 350 | 0 | 0% | 37,6 | 49 |
| 60.000 | Mới, mặc định | 1 351 / 1 351 | 0 | 0% | 33 | 43 |

Bản mặc định mới phục vụ đủ tải trang chủ đã đưa vào; bản mặc định cũ không có lượt xem
thành công ở mức tải này. **Không tính một hệ số tăng throughput bằng cách chia cho 0** và
không suy ra trần RPS từ phép đo một mức tải. So với pilot đã ready, query engine vốn đã
nhanh; thay đổi chính là đưa đường đó thành mặc định và giữ nó qua lifecycle.

Trong CSV baseline grouping, lỗi HTTP là `504` và `status=0` (k6 timeout/network failure,
không phải mã HTTP của server). Ngân sách query 5s không giới hạn toàn bộ thời gian xếp hàng
phía trước nó; p99 trực tiếp từ client có thể chạm 30s. Không đo Gateway/frontend ở đây.

### 4.2. Browse tiếp nối sau tải trang chủ, 30 lượt/giây, 45s

| Product | Biến thể | Thành công / hoàn tất | Lượt bỏ | View lỗi | p95 ms | p99 ms |
|---:|---|---:|---:|---:|---:|---:|
| 10.000 | Cũ, mặc định grouping | 0 / 512 | 839 | 100% | 30 006 | 30 011 |
| 10.000 | Cũ, pilot đã ready | 1 351 / 1 351 | 0 | 0% | 398,5 | 635 |
| 10.000 | Mới, mặc định | 1 351 / 1 351 | 0 | 0% | 621 | 870 |
| 60.000 | Cũ, mặc định grouping | 90 / 655 | 695 | 86,26% | 26 914,9 | 29 999 |
| 60.000 | Cũ, pilot đã ready | 1 351 / 1 351 | 0 | 0% | 2 435,5 | 3 394,5 |
| 60.000 | Mới, mặc định | 1 351 / 1 351 | 0 | 0% | 1 851,5 | 2 930 |

Không diễn giải hàng grouping là năng lực browse độc lập: nó có thể chịu hàng đợi từ
trang chủ trước đó. Khi cả hai bên đã dùng cards, p99 browse **xấu hơn ở 10k** (635 → 870 ms),
tốt hơn ở 60k (3 394,5 → 2 930 ms). Chỉ một lượt mỗi cấu hình, không có kết luận chắc chắn
về nguyên nhân hay một mức cải thiện steady-state đồng đều. Bản mới vẫn có đuôi browse
gần 3s ở 60k; ES phải lọc/count/facet, projection không làm những công việc đó miễn phí.

### 4.3. Chuẩn bị/chuyển thế hệ dưới tải trang chủ 30 lượt/giây

| Product | Biến thể | Thành công / hoàn tất | Lượt bỏ | View lỗi | p99 ms |
|---:|---|---:|---:|---:|---:|
| 10.000 | Cũ, pilot đã ready | 453 / 1 221 | 1 480 | 62,90% | 30 003,8 |
| 10.000 | Mới | 2 701 / 2 701 | 0 | 0% | 52 |
| 60.000 | Cũ, pilot đã ready | 451 / 1 234 | 1 466 | 63,45% | 30 004 |
| 60.000 | Mới | 2 701 / 2 701 | 0 | 0% | 3 406 |

| Product | Cũ: cards khớp thế hệ mới? | Mới: thời gian quan sát tới khi khớp | Timer grouping cũ → mới |
|---:|---|---:|---:|
| 10.000 | Chưa khớp khi dừng tại 142,8s | 9,26s | 1 536 → 0 |
| 60.000 | Chưa khớp khi dừng tại 140,3s | 131,50s | 1 566 → 0 |

Timer `product_groups` là số invocation hoàn tất được instrument trong khoảng giữa hai
Prometheus snapshot; không đếm invocation còn đang chạy. Nó xác nhận nhánh fallback được
kích hoạt ở pilot cũ và không chạy ở bản mới. Cả hai pilot cũ đã ghi job `COMPLETED` nhưng
alias SKU là v2, cards vẫn là v1 tại mẫu cuối: không coi status job cũ là read-model ready.
Hai thời gian cũ là **quan sát bị chặn ngân sách**, không phải thời gian build thành công.

**Phạm vi bao phủ quan trọng:** ở 10k, swap mới xảy ra khoảng t=19,3s của cửa sổ tải 90s,
nên tải đi qua cả trước/sau swap. Ở 60k, chuẩn bị cards mới mất 129,7s theo log và swap
chỉ diễn ra khoảng t=141,5s, **sau khi tải 90s đã dừng**. Vì vậy hàng 60k chứng minh giữ
được đọc khi chuẩn bị, không chứng minh điểm swap chịu tải liên tục 30 lượt/giây.

V3 cursor probe đều trả 200 trong cả hai phiên bản. Với pilot cũ, cards chưa chuyển nên
không suy ra nó giữ được PIT sau khi xóa generation cũ. Với bản mới, probe cuối trả 200
sau paired swap; regression test ES thật cũng kiểm PIT cũ còn sống và request mới đọc
generation mới. Probe điều khiển dùng timeout dài, không thay thế latency k6.

### 4.4. Kiểm chứng bổ sung điểm swap ở 60k

Chạy thêm **chỉ bản mới**, cùng jar/fixture/image/harness, catalog 60.000 Product, giảm
arrival xuống **10 lượt trang chủ/giây** để điểm swap nằm trong cửa sổ tải 90s. Đây là
kiểm chứng bổ sung lifecycle, **không** đem so trực tiếp với baseline 30/s.

| Chỉ số | Kết quả |
|---|---:|
| Lượt thành công / hoàn tất | **900 / 900** |
| View lỗi / lượt bỏ / mismatch | **0 / 0 / 0** |
| p95 / p99, mọi outcome | **283,1 / 868,2 ms** |
| Từ trigger tới cards khớp SKU generation mới | **77,95s** |
| Invocation grouping trong khoảng quan sát | **0** |
| Request k6 chắc chắn gửi sau paired swap, trả 200 | **44** |

Log ghi atomic swap lúc **21:23:48,902 Asia/Bangkok**. Con số 44 lấy từ raw CSV, dùng
timestamp hoàn tất (độ chính xác 1s) trừ HTTP duration làm cận dưới thời điểm gửi, rồi
chỉ đếm request có cận dưới sau log swap. Không đếm cursor probe điều khiển vào số đó.
V3 cursor probe cuối cũng trả 200 sau swap. Giai đoạn tải sau swap chỉ nằm ở vài giây
cuối cửa sổ; đây không phải soak test dài sau chuyển đổi.

### Diễn giải

Thay đổi đã loại đường đọc grouping khỏi request mới và tránh đợt lỗi do fallback trong
hai cửa sổ chuẩn bị đã đo. Lợi ích này không đồng nghĩa mọi truy vấn đều nhanh hơn pilot cũ,
hay full reindex luôn nhanh: ở 60k, chuẩn bị cards vẫn mất hơn hai phút trong cấu hình này.
Trong thời gian giữ shared lease đó, propagation vào cards đang phục vụ bị tạm dừng;
**nếu có catalog/stock/rating write, độ trễ có thể dài tương ứng**. Benchmark không phát
các event đó, nên không tuyên bố đã đo freshness dưới write load. Đây là đánh đổi cần xem
xét trước production; Checkout vẫn đọc owner để quyết định giao dịch.

Mọi counter `total_mismatch` được kiểm ở các response trang chủ thành công trong ba
biến thể đều bằng 0. Không có kết luận về giá trị business khi request lỗi/timeout.

## 5. Tính đúng và kiểm thử

- Full service verification: **268 unit + 80 integration test**, không failure/error.
- Snapshot cuối: **271 unit test** và chạy lại **13 integration test liên quan**
  (`ProductCardLifecycleIT`, `ReindexLifecycleIT`), không failure/error.
- Kiểm tra no-fallback, tiếp tục cursor v2/v3, private build chưa publish, build lỗi/mất
  lease không swap, paired cutover/rollback, checkpoint/resume, giữ PIT, cleanup bảo vệ PIT
  và private build, ownership/expiry/CAS, disk precondition gồm cards.
- Test lần đầu không tìm được Docker vì API negotiation của Testcontainers với Docker 29;
  chạy lại bằng `-DargLine=-Dapi.version=1.44` thành công. Đây là cấu hình test runner.
- K6 kiểm `total_products` của hai query trang chủ với manifest seed; bảng kết quả báo mismatch.

Xem `full-suite-results.json`, `final-suite-results.json`, `full-verify.log`, `final-verify.log`.

## 6. Giới hạn và cách đọc kết quả

Đây là một máy phát triển với giới hạn CPU mô phỏng pod, không phải năng lực production.
Một mức arrival không xác định throughput tối đa hay SLO bão hòa. Pilot cũ và bản mới dùng
cùng nested query nên không kỳ vọng một mức tăng steady-state lớn giữa riêng hai biến thể đó;
lợi ích chính của thay đổi lifecycle phải được đánh giá ở cutover và cursor survival.

Ở catalog rất nhỏ, grouping có thể vẫn rẻ; benchmark này chọn hai quy mô đã bộc lộ nút thắt
trong thiết kế trước. Đổi lại, cards cần thêm disk/retention và có độ trễ propagation; trong
lúc dựng generation đích, cards cũ tiếp tục phục vụ nhưng incremental propagation tạm dừng
dưới shared lease. Không đặt cam kết freshness cứng mới từ phép đo này. Chưa benchmark rolling
deployment trộn phiên bản: cần hoàn tất nâng cấp/drain các projector cũ trước khi chạy
reindex/rollback mới vì bản cũ giữ lease xuyên nhiều pass.
Chuẩn bị cards hiện nằm trong CUTOVER, làm dài thêm giai đoạn không hủy được sau VERIFY;
deadline và kiểm tra ownership vẫn áp dụng, contract hủy run không đổi.

Các lượt thăm dò `baseline-default`/`baseline-cards` không dùng trong bảng so sánh chính:
chúng giúp phát hiện cold-start fallback và lỗi harness giữ SKU/Category generation của
kích thước trước. Harness đã thêm readiness gate, reset toàn bộ generation riêng trước
mỗi kích thước, và chọn query browse bằng iteration toàn scenario. Các lượt chính chạy
lại từ jar baseline đã giữ nguyên hash, cùng harness cuối với bản mới.

## 7. Chạy lại

Theo [loadtest/search-bench/README.md](../../loadtest/search-bench/README.md).
Runner: [`search-read-model-bench.ps1`](../../scripts/ci/search-read-model-bench.ps1).
K6: [`search-read-model.js`](../../loadtest/k6/search-read-model.js).
Phân tích: [`analyze_read_model.py`](../../loadtest/search-bench/analyze_read_model.py).

```powershell
./scripts/ci/search-read-model-bench.ps1 -Jar baseline.jar -Fixture fixture.jar -Label baseline-default-final
./scripts/ci/search-read-model-bench.ps1 -Jar baseline.jar -Fixture fixture.jar -Label baseline-cards-ready -ForceCards -Lifecycle
./scripts/ci/search-read-model-bench.ps1 -Jar required.jar -Fixture fixture.jar -Label required-default -Lifecycle
./scripts/ci/search-read-model-bench.ps1 -Jar required.jar -Fixture fixture.jar -Label required-cutover-10 -Lifecycle -Sizes @(60000) -Rate 10
```

Muốn rebuild baseline: giải nén `baseline-source.zip` vào `historical/src` (zip có thư mục
`main`), đặt `baseline-pom.xml` thành `historical/pom.xml`, build bằng Java 21/Maven rồi chạy
với fixture đã giữ. Jar rebuild có thể có hash khác vì build metadata; manifest nguồn giúp
đối chiếu nội dung. Không khôi phục baseline đè lên working tree hiện tại.
