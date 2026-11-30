# Kịch bản benchmark: tối đa bao nhiêu người dùng đồng thời khi lướt sản phẩm, xem chi tiết và đọc bình luận

> **Trạng thái:** kịch bản và công cụ đã viết, **chưa chạy trên stack thật** (khi viết, stack Compose đang tắt). Công cụ đã được kiểm chứng
> với một mock server có độ trễ tăng theo tải: verdict, cơ chế abort, chế độ `api` và `web`, runner, sampler và seed review (trên PostgreSQL
> tạm đã áp migration thật của Review). Chưa có con số nào về hệ thống thật trong tài liệu này.

## 1. Câu hỏi và định nghĩa "gián đoạn"

Câu hỏi: với đường đọc ẩn danh **danh sách/tìm kiếm sản phẩm → trang chi tiết → bình luận**, bao nhiêu người dùng đồng thời (CCU) thì
trải nghiệm bắt đầu gián đoạn?

Gián đoạn được định nghĩa **trước khi đo**, theo từng bậc tải. Bậc *đạt* khi **mọi** điều kiện dưới đây đúng trong cửa sổ đo của bậc đó:

| Điều kiện | Ngưỡng | Nguồn |
|---|---|---|
| p95 từng loại request (search, detail, reviews, aggregate) | < 800 ms | budget của `loadtest/k6/storefront-reads.js`, PDP BFF ADR-004 |
| p99 từng loại request | < 1 500 ms | như trên |
| Tỉ lệ lỗi (timeout/reset, `5xx` kể cả `503`, `200` sai nội dung) | ≤ 1% | |
| Trang chi tiết **suy giảm** (200 nhưng `review_section` hoặc `inventory_section` ≠ `AVAILABLE`) | ≤ 1% | đây chính là kiểu "gián đoạn" nhìn thấy được: người dùng thấy "Đánh giá đang tạm gián đoạn" |
| `429` | 0 | `429` là rate limit của gateway, không phải giới hạn của service; bậc có `429` bị coi là không hợp lệ |

Kết quả cuối là **`max_sustained_users`**: bậc lớn nhất mà nó và mọi bậc nhỏ hơn đều đạt, và **bậc gãy đầu tiên kèm lý do**. Ngưỡng đổi được
bằng `P95_MS`, `P99_MS`, `ERR_MAX`, `DEGRADED_MAX`; đổi thì ghi vào báo cáo.

## 2. Mô hình tải

**Mô hình đóng có think time**: một VU là một người dùng, dừng 2–6 giây giữa các thao tác. Vì vậy `VUs == CCU`, và hệ thống chậm thì người
dùng chậm theo thay vì bị dồn thêm tải. Hệ quả cần nhớ khi đọc kết quả: **đừng đọc RPS làm kết luận**, đọc latency, lỗi và trang suy giảm.
Kịch bản tải đột biến (flash traffic, tải mở) là câu hỏi khác, đã có `loadtest/k6/pdp-cache.js` (`constant-arrival-rate`).

Một phiên người dùng (`loadtest/k6/browse-ccu.js`):

1. **Lướt**: `GET /api/v2/search/products?size=20` (40% có `q`, 40% theo `category`, 20% trang chủ), 40% sang trang 2 bằng `next_cursor`.
2. **Xem 1–3 sản phẩm**: `GET /api/v1/storefront/products/{slug}` (BFF ghép Product + Inventory + Review). 60% mở sản phẩm có trong trang vừa hiện,
   40% chọn theo độ phổ biến **Zipf (s = 1)** trên pool tối đa 2 000 slug lấy từ Search.
3. **Đọc bình luận** (50% số lần xem): `GET /api/v1/reviews/products/{product_id}?limit=20` và `/aggregate` gọi song song như trang
   `/products/{slug}/reviews`; 30% đọc tiếp trang 2 bằng `next_cursor`.

Với tham số mặc định, một phiên khoảng 5,7 request và 19 giây, tức khoảng **0,3 request/giây mỗi người dùng** (1 000 CCU ≈ 300 req/s, trong đó
chi tiết ≈ 105 req/s). Đổi `THINK_MIN/MAX` đổi hệ số này: think 0,5–1 s là kịch bản stress, không phải "người dùng thật".

Tải leo theo bậc `STEPS` (mặc định 100, 250, 500, 1000, 1500, 2000, 3000). Mỗi bậc gồm đoạn leo 20 s (không đo) và đoạn giữ 60 s, **bỏ 10 s đầu**
rồi đo. Trước bậc đầu có 30 s làm nóng ở 30 user (JIT, cache, Elasticsearch). Mỗi mẫu mang nhãn bậc, nên verdict tính riêng từng bậc.
Một bậc có tỉ lệ lỗi ≥ 30% làm k6 dừng cả bài để không đè sập stack dùng chung (bậc đó ghi `aborted`, các bậc sau `NOT_REACHED`).

## 3. Hai chế độ đo (trả lời hai câu hỏi khác nhau)

| | `MODE=api` (mặc định) | `MODE=web` |
|---|---|---|
| Đường đi | k6 → Search, PDP BFF, Review **trực tiếp** trên mạng Compose | k6 → Next.js `/search`, `/products/{slug}`, `/products/{slug}/reviews` → gateway → services |
| Đo cái gì | Năng lực của các service phía sau | Cái người dùng thật nhận, gồm render SSR của frontend |
| Giới hạn | Bỏ qua gateway và frontend | Một địa chỉ nguồn → **rate limit gateway 100 req/s (burst 200)**; frontend đặt `X-Forwarded-For` bằng địa chỉ TCP của k6 nên mọi user giống một client |

Vì sao `api` bỏ qua gateway: Traefik giới hạn theo `X-Real-Ip` và chỉ tin header đó từ frontend (`10.89.8.10`); một máy sinh tải chỉ là một địa chỉ nên sẽ
đụng `429` ở khoảng 100–230 req/s ([load-test.md, lần B](load-test.md)). Chế độ `web` vì vậy chỉ cho kết quả hợp lệ khi tổng request (kể cả request frontend gọi
xuống gateway) dưới giới hạn đó, tức cỡ vài trăm CCU. Muốn đo frontend ở quy mô lớn phải có nhiều địa chỉ nguồn (nhiều container k6, hoặc nới giới hạn trên một stack
riêng); công cụ này chưa tự chia shard. `web` nhận trang đúng khi HTML chứa dấu hiệu của trang (`Đánh giá từ người mua`, `Về sản phẩm`), vì Next trả 200 cả khi
section lỗi; **các dấu hiệu này chưa thử với frontend thật**.

## 4. Điều kiện trước khi đo

Runner từ chối chạy nếu thiếu (đặt `PREFLIGHT=0` để bỏ qua, chỉ dùng khi tự kiểm công cụ):

1. Container `search-service`, `product-detail-bff`, `review-service`, `product-service`, `inventory-service`, `elasticsearch`, `postgres` running/healthy
   (`web` thêm `frontend`, `api-gateway`).
2. **Catalog đủ lớn**: Search trả `total_products` ≥ 1 000 (`MIN_PRODUCTS`). Catalog vài sản phẩm toàn trúng cache, không chứng minh gì. Nên có cỡ 10 000
   sản phẩm như [PDP cache benchmark](pdp-catalog-cache-benchmark-2026-10-17.md) và [search scale](search-scale-benchmark.md).
3. **Có bình luận thật**: ≥ 10 000 review APPROVED (`MIN_REVIEWS`). Review trống trả trang rỗng rất nhanh và che nút thắt. Gieo bằng
   `scripts/ci/browse-ccu-seed-reviews.sh`: đọc các product ACTIVE trong `product_service`, ghi review vào `review_service` theo phân bố đuôi dài
   (1% sản phẩm 300 review, 9% 60, 40% 12, còn lại 3; ≈ 147 000 review cho 10 000 sản phẩm). Chạy lại được (chỉ thay các dòng `order_id LIKE 'bench-%'`). Script ghi thẳng vào
   bảng của Review nên không phát event; không có media, nên đường signed URL không được đo.
4. **Máy rảnh**: tổng CPU các container ≤ 100% (`IDLE_CPU`). Kafka + ZooKeeper có lúc ngốn ~350% CPU và làm PDP trả `503` hàng loạt; sau khi restart service,
   đợi JVM ấm (~2 phút) rồi mới đo.
5. **Host không paging**: máy 15,2 GB RAM trong khi `.wslconfig` cấp 16 GB nên Windows có thể page VM WSL và khựng mọi container 0,3–3 s. Runner ghi
   `Pages Input/sec` và disk queue của host cho từng bậc (`host-per-step.tsv`); bậc nào có Pages Input/sec cỡ ≥ 1 000 thì không kết luận lỗi từ bậc đó.
6. **Bộ sinh tải cũng ăn CPU**: k6 chạy cùng máy, parse JSON mỗi response. Nếu container `browse-ccu-k6` ≳ 70–80% một lõi mỗi 1 000 VU hoặc host CPU gần 100%,
   bậc đó đo k6 chứ không đo hệ thống.
7. **Giới hạn tài nguyên**: Compose hiện **không** đặt CPU limit, nên mỗi JVM có thể dùng cả 16 CPU và che sự tranh chấp mà production sẽ gặp. Để số đo gần
   "một pod", đặt giới hạn tạm thời (runner khôi phục sau khi xong), ví dụ theo cấu hình của bench PDP:

```bash
POD_CPUS="product-detail-bff=2 product-service=2 review-service=1.5 inventory-service=1.5 search-service=2 frontend=2" scripts/ci/browse-ccu-bench.sh
```

PostgreSQL và Elasticsearch dùng chung nên không bị giới hạn ở đây; ghi rõ điều đó vào báo cáo.

## 5. Quy trình

| Pha | Lệnh (thêm `POD_CPUS` nếu dùng) | Mục đích |
|---|---|---|
| 0. Gieo dữ liệu | `scripts/ci/browse-ccu-seed-reviews.sh` | Có review cho catalog hiện tại |
| 1. Smoke | `STEPS=20,50 STEP_HOLD=20 scripts/ci/browse-ccu-bench.sh` | Chắc chắn đường chạy đúng, không `429`, không lỗi nội dung |
| 2. Khảo sát thô | `scripts/ci/browse-ccu-bench.sh` | Tìm khoảng chứa điểm gãy (bậc đạt cuối, bậc gãy đầu) |
| 3. Thu hẹp | `STEPS=<đạt cuối>,…,<gãy đầu> STEP_HOLD=120 …` với 4–6 bậc đều nhau trong khoảng đó | Điểm gãy chính xác hơn, cửa sổ đo dài hơn |
| 4. Xác nhận | Lặp pha 3 **ba lần** cách nhau vài phút | Một lần gãy/đạt có thể là nhiễu máy; chỉ công bố mức mà cả ba lần cùng kết luận |
| 5. Soak | `STEPS=<70–80% điểm gãy> STEP_HOLD=900` | Rò rỉ kết nối, GC, Hikari, heap trôi dần mà bậc ngắn không thấy |
| 6. Tìm nút thắt | Đọc `resources-per-step.tsv` và latency từng loại ở bậc gãy đầu tiên | Xem bên dưới |

Mỗi lần chạy lưu ở `loadtest/browse-bench/results/<RUN_ID>/` (git-ignored): `browse-ccu-summary.json` (verdict từng bậc), `k6.log`, `meta.txt` (commit, image ID,
CPU cap, tham số), `resources-per-step.tsv` (CPU trung bình/đỉnh và RAM đỉnh của từng container theo bậc), `host-per-step.tsv`, mẫu thô `stats.csv` và `host.csv`.

## 6. Đọc kết quả và tìm nút thắt

Loại request nào vượt ngưỡng đầu tiên cho biết tầng nào gãy trước:

| Dấu hiệu ở bậc gãy đầu | Nghi ngờ trước | Kiểm tra |
|---|---|---|
| `search` p95 tăng, ES CPU cao | Elasticsearch/Search (truy vấn PIT, facets) | CPU `elasticsearch`, `search-service` |
| `detail` tăng, `degraded` > 0 hoặc `503` | PDP BFF vượt budget dependency (Product 400 ms) hoặc circuit breaker mở; CPU BFF (~190–200% trên 2 CPU là trần trong [bench cache](pdp-catalog-cache-benchmark-2026-10-17.md)) | CPU `product-detail-bff`, `product-service`; Hikari pending của Product |
| `reviews` tăng riêng, `detail` bình thường | Review/PostgreSQL (keyset theo `product_id`, sản phẩm nóng) | CPU `review-service`, `postgres` |
| Mọi loại tăng cùng lúc, CPU service còn dư | Host paging hoặc k6 hết CPU | `host-per-step.tsv`, CPU `browse-ccu-k6` |
| `web`: trang chậm trước API | Next.js SSR (Node một tiến trình) | CPU `frontend` ≈ 100% một lõi |
| `429` | Rate limit gateway | Bậc đó không hợp lệ cho năng lực service |

Mọi nhận định nút thắt phải dựa trên bảng tài nguyên của đúng bậc, không suy từ thiết kế. Các con số cũ chỉ để đối chiếu giả thuyết, không phải kỳ vọng: PDP BFF đạt SLO tới
600 req/s trên 2 CPU với catalog cache (stack tách biệt, 10 000 sản phẩm); với 0,3 req/s mỗi người dùng, 1 000 CCU chỉ sinh khoảng 105 req/s chi tiết, nên điểm gãy có thể nằm ở Search,
Review hoặc frontend trước PDP.

## 7. Không chứng minh được

- **Dung lượng production.** Một máy, một replica mỗi service, k6 cùng máy, PostgreSQL và Elasticsearch không giới hạn CPU (trừ khi cấu hình), dữ liệu tổng hợp.
  Kết quả là năng lực tương đối của cấu hình này, không phải kế hoạch năng lực.
- **Người dùng thật.** Think time, tỉ lệ phân nhánh và phân bố Zipf là giả định ghi trong script; đổi giả định thì điểm gãy đổi. Công bố kèm tham số.
- **Tải đột biến.** Mô hình đóng không mô phỏng khách ập vào cùng lúc; dùng `pdp-cache.js` cho tải mở.
- **Media của review** (signed URL) và **người dùng đã đăng nhập** không nằm trong kịch bản.
- **CDN/trình duyệt**: không có cache phía client, ảnh sản phẩm không được tải.
- **Chế độ `web`** bị giới hạn bởi rate limit một địa chỉ (mục 3) và dấu hiệu HTML chưa thử với frontend thật.

## 8. Báo cáo kết quả

Sau khi chạy thật, ghi báo cáo `docs/performance/browse-ccu-baseline-<ngày>.md` theo khuôn của các báo cáo cùng thư mục: kết luận một bảng (`max_sustained_users`, bậc gãy và lý do),
môi trường (commit, image ID, CPU cap, kích thước catalog/review), tham số, bảng từng bậc, bảng tài nguyên, phần "không chứng minh được", và chép evidence vào
`browse-ccu-baseline-evidence-<ngày>/`. Sau đó thêm một dòng liên kết vào [load-test.md](load-test.md) và [docs/README.md](../README.md).
