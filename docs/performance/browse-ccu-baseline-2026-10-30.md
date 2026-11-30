# Benchmark CCU đường lướt → chi tiết → bình luận: baseline 30/10/2026

> **Trạng thái:** đo trên stack Docker Compose dùng chung, một replica mỗi service, bộ sinh tải cùng máy. Kịch bản và công cụ:
> [browse-ccu-benchmark-plan.md](browse-ccu-benchmark-plan.md). Evidence: [browse-ccu-baseline-evidence-2026-10-30/](browse-ccu-baseline-evidence-2026-10-30/).
> Đây là kết quả **sơ bộ**: mỗi mức chưa lặp ba lần như kế hoạch yêu cầu, và máy đo bị áp lực RAM (mục 4). Không dùng làm kế hoạch năng lực production.

## 1. Kết luận

| | |
|---|---|
| Mức còn đạt SLO | **1 000 người dùng đồng thời** (~300 req/s), đạt ở cả ba lượt có mặt bậc này (0 lỗi, p95 search 44–96 ms) |
| Mức gián đoạn đầu tiên | **1 100** (lượt thu hẹp): 13% trang chi tiết mất phần đánh giá (`review_section` ≠ `AVAILABLE`), p99 review 1,59 s |
| Nơi gãy đầu tiên | `review-service` chạm trần 1,5 CPU (đỉnh 152%), làm PDP BFF vượt budget dependency và trả trang suy giảm |
| Sau đó | 1 200–1 300: Elasticsearch/Search (search p99 2–5 s, ES 300–577% CPU); **1 400: sụp** (lỗi 37,8%, mọi tầng quá tải) |

"Gián đoạn" theo định nghĩa của kế hoạch: p95 > 800 ms, p99 > 1 500 ms, lỗi > 1%, trang chi tiết suy giảm > 1%, hoặc có `429`.
Ở 1 100–1 300 người dùng vẫn thấy trang sản phẩm, nhưng phần đánh giá hiện "Đánh giá đang tạm gián đoạn" ở một phần các lượt xem
(13%, 1,4%, 17%: không đơn điệu, xem mục 4).

## 2. Cấu hình đo

- **Chế độ `api`**: k6 gọi thẳng Search, PDP BFF, Review trên mạng Compose (bỏ qua gateway vì rate limit ~100 req/s mỗi địa chỉ).
- **Tải**: 1 VU = 1 người dùng, think time 2–6 s, ≈ 0,3 req/s mỗi người dùng; phiên: tìm kiếm/danh mục (40% sang trang 2) → 1–3 sản phẩm (60% từ trang vừa hiện, còn lại Zipf s=1) → 50% đọc bình luận (30% trang 2).
- **Dữ liệu**: 9 002 sản phẩm hiển thị trên Search (10 000 sản phẩm `bench-p-*`, 25 000 SKU), 147 029 review (1% sản phẩm 300 review … 40% 12 review, còn lại 3).
- **Giới hạn CPU kiểu pod** (đặt tạm, đã gỡ): PDP BFF 2, Product 2, Search 2, Review 1,5, Inventory 1,5. **Elasticsearch, PostgreSQL, Kafka, k6 không giới hạn.**
- **Search**: image build từ HEAD (commit `8a9478be`, read model `product_cards` bắt buộc) sau reindex. Các image khác không build lại: PDP BFF và Inventory 18/10, Product và Review 22/10; chưa kiểm tra chúng có khác HEAD không.
- Từ lượt 3 trở đi **tắt toàn bộ observability** (Jaeger, OTel collector, Prometheus, Grafana, Loki, Alertmanager và các exporter) rồi bật lại sau khi đo.

## 3. Kết quả

Verdict từng bậc (đạt / gãy). `degr%` = trang chi tiết suy giảm. Search/chi tiết/review là p95 (ms).

| Lượt | CCU | req/s | lỗi % | degr % | Search | Chi tiết | Review | Verdict |
|---|---:|---:|---:|---:|---:|---:|---:|---|
| Thô, observability bật | 100 / 250 / 500 | 31 / 77 / 154 | 0 | 0 | 48 / 60 / 143 | 37 / 32 / 37 | 11 / 11 / 14 | đạt |
| (cùng lượt) | 1 000 | 285 | 1,34 | 4,3 | **4 802** | 350 | 279 | gãy (host 94% CPU, Jaeger tới 468% CPU) |
| Thu hẹp 1, khởi động nguội | 600 | 169 | 6,73 | 1,35 | 3 116 | 1 679 | 666 | gãy: nhiễu khởi động nguội (nhảy 30 → 600 user) |
| (cùng lượt) | 700 / 800 / 900 / 1 000 | 216–307 | 0 | ≤ 0,3 | 40–44 | 21–23 | 7–8 | đạt |
| Thu hẹp 2, làm nóng 300 user | 600 / 700 / 800 / 900 | 184–276 | 0 | 0 | 37–48 | 19–26 | 6–9 | đạt |
| (cùng lượt) | 1 000 | 306 | 0 | 0 | 96 | 37 | 14 | đạt |
| Dải cao (làm nóng 500) | 1 000 | 306 | 0 | 0 | 53 | 25 | 8 | đạt |
| | 1 500 | 450 | 0 | 18,95 | 769 | 304 | 429 | gãy (p99 review 1,6 s) |
| | 2 000 | 553 | 0,23 | 1,86 | 2 975 | 318 | 72 | gãy (search) |
| | 2 500 | – | 29,25 | 28,31 | 5 016 | 461 | 739 | dừng (lỗi > 30% sau bậc) |
| Giữa (làm nóng 600) | 1 100 | 335 | 0 | 13,05 | 131 | 147 | 82 | gãy (p99 review 1,59 s) |
| | 1 200 | 364 | 0 | 1,44 | 639 | 128 | 57 | gãy (search p99 1,97 s) |
| | 1 300 | 375 | 1,04 | 17,38 | 4 025 | 375 | 490 | gãy |
| | 1 400 | – | 37,84 | 51,35 | 5 109 | 3 634 | 5 032 | sụp, dừng |

Bậc 3 000 và 4 000 không được chạy vì lượt dải cao dừng ở 2 500.

## 4. Độ tin cậy và điều cần biết

1. **Mức 1 000 là cận dưới đã lặp, chưa phải cận chính xác.** Bậc này đạt ba lần liên tiếp khi observability tắt và làm nóng đủ; 1 100 gãy một lần. Chưa chạy 1 050 hay lặp 1 100 ba lần.
2. **Khởi động nguội làm sai lệch bậc đầu.** Nhảy từ 30 lên 600 user trong 20 giây làm bậc 600 gãy (mọi container vọt CPU cùng lúc); làm nóng ở 300 user thì 600 đạt. Từ nay làm nóng gần bậc đầu (`WARM_VUS`, `WARMUP`).
3. **Máy đo thiếu RAM.** Windows còn 650 MB–2,2 GB RAM trống (vmmemWSL ~6 GB), Pages Input/sec của host lên 5 000–82 000 và chạm 25 000–35 000 ngay lúc rảnh. Số đo là của máy này trong điều kiện này; đóng bớt ứng dụng trên host có thể nâng điểm gãy. Mọi bậc có host paging và CPU đều được ghi trong `host-per-step.tsv`.
4. **Suy giảm không đơn điệu** (1 100: 13%, 1 200: 1,4%, 1 300: 17%): trang suy giảm xảy ra theo đợt, cùng lúc p99 review lên 1,5 s. Nghi ngờ trần CPU 1,5 của Review kết hợp host khựng; chưa kiểm chứng bằng cách nới trần Review hoặc xem GC. Bộ nhớ Review tăng từ ~1,0 GB lên ~2,2 GB qua các lượt (JAVA_OPTS đặt `-Xmx1024m`), chưa điều tra.
5. **Bộ sinh tải tốn CPU**: k6 tới 378% CPU ở 1 200 người dùng và 488% ở 1 400, cùng máy với stack. Từ khoảng 1 200 trở lên, kết quả có phần đo chính k6.
6. **Search ở image cũ không dùng được**: lượt đầu (observability bật, Search image 18/10 chạy đường "product grouping") cho search p95 5 s và ES 700–870% CPU ở 100 người dùng. Lượt đó không nằm trong bảng trên và chỉ để chứng minh image cũ không đại diện cho HEAD.

## 5. Việc nên làm tiếp

- Lặp 1 050 / 1 100 ba lần, observability tắt, host giải phóng RAM, để chốt cận chính xác.
- Thử nới trần Review (2 CPU) để kiểm chứng giả thuyết nút thắt đầu tiên là `review-service`; kiểm tra GC và heap của Review.
- Chạy `MODE=web` ở quy mô vài trăm CCU để đo thêm lớp SSR của frontend (chưa thử với frontend thật).
- Soak 15 phút ở ~800 người dùng.
- Cân nhắc build lại PDP BFF, Product, Review, Inventory từ HEAD trước khi chốt số liệu.
