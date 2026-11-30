# E2E phần 6 — Chi tiết sản phẩm và review công khai

> Cập nhật 16/10: **F06-01 và F06-02 đã sửa, deploy local và retest browser/API đạt**. Xem [báo cáo sửa và bằng chứng](./e2e-pdp-fix-report-2026-10-16.md). Nội dung dưới đây giữ nguyên kết quả lịch sử ngày 15/10; F17-08 timeout vẫn nằm ngoài phạm vi sửa.

Ngày chạy: **15/10/2026**, stack local thật; mốc trong log là UTC, giờ Việt Nam/Thái Lan = UTC+7. Phạm vi: **PDP01–PDP10** trong [checklist](./e2e-test-checklist.md). Đã chạy lại cả sáu mục trước đây một phần: PDP01/04/05/06/07/09, đồng thời chạy bốn mục trước đây chưa chạy.

**Kết quả: 6 Đạt, 1 Đạt một phần, 3 Có lỗi.** Hai lỗi mới: mất quantity qua đăng nhập (P2), giỏ hiện mã thuộc tính thay nhãn (P3). Lỗi Product timeout P1 **F17-08 / REV12** đã biết vẫn tái hiện. Không sửa source ứng dụng trong lượt này.

## 1. Môi trường, dữ liệu và mức bằng chứng

- Trình duyệt thật: storefront `http://localhost:3000`; origin `http://127.0.0.1:3000` dùng để chạy luồng anonymous riêng với phiên đang đăng nhập trên localhost. Không coi hai origin này là hai thiết bị độc lập.
- Frontend production đang chạy trong `frontend-step4`; Gateway `:8088`; Product Detail BFF `:8093`; Product, Review, Inventory, Promotion, Cart và PostgreSQL/MinIO thật. Không mock response nghiệp vụ cho các kết quả UI được ghi đạt.
- Tài khoản QA Buyer đã có `qa-cart-20261013@technova.test`; tài khoản QA admin dùng cho báo cáo review. Không ghi mật khẩu/token vào báo cáo hoặc evidence công khai.
- Chuẩn bị Product/SKU, tồn và campaign qua API thật. Các quyền viết review được seed SQL riêng cho QA, rồi tạo review/upload media/reply qua API thật. Hai trạng thái HIDDEN_BY_REPORT/REMOVED và aggregate tương ứng được chuẩn bị SQL để test **public read**. Đây không phải bằng chứng cho hành trình mua hàng → COMPLETED → eligibility, hoặc workflow moderation tự động.
- Chủ động pause/unpause dependency và chỉnh projection **chỉ SKU QA** để tạo missing/pending >30 s; có backup/restore. Các thao tác lỗi có mốc bắt đầu/kết thúc trong runtime log.
- Nhánh `inventory.enabled=false` chạy BFF tạm cùng image, nhận HTTP 200/all UNKNOWN qua API. Việc dựng frontend tạm để bổ sung browser bị bộ duyệt tự động chặn; không sửa cấu hình BFF/frontend chính.
- Bằng chứng gồm DOM snapshot, ảnh chụp, API response đã che token/signed query, log BFF và assertion runtime. [runtime.jsonl](./e2e-pdp-evidence-2026-10-15/runtime.jsonl) có cả chuẩn bị fixture, lỗi harness, fault và cleanup; số bản ghi **không phải số test E2E pass**.

### Fixture chính

Product `01a1401f-b961-7dc9-abc0-97fae3fd0750`, slug **qa-pdp6-20261015**, tên **QA PDP 6 Gallery**.

| SKU | ID | Biến thể | Giá VND | Tồn chuẩn bị |
|---|---|---|---:|---|
| A | `01a1401f-b9e0-7164-8071-0e91355e175c` | 128GB / Xanh | 100001 | IN_STOCK, receipt 5 |
| B | `01a1401f-bae9-7f73-b35c-a242766615c5` | 128GB / Đen | 200003 | OUT_OF_STOCK, receipt 5 rồi decrease 5 |
| C | `01a1401f-baff-7230-9418-03e1288c3e88` | 256GB / Bạc | 300007 | Missing projection → UNKNOWN khi test; sau đó receipt 5 để test login |
| INACTIVE | `01a1401f-bb10-7dfa-98b4-6d720ce726f5` | 512GB / Đỏ | 900009 | Không được public |

Fixture giá riêng: Product `01a1402d-0981-7c79-a275-1cdb918316d7`, slug **qa-pdp6-price-20261015**, SKU `01a1402d-0986-7060-add6-52c1ef1c9ad0`. Campaign riêng **58 / QA_PDP6_20261015**, chỉ áp Product này, đã CANCELLED sau test.

25 review QA: 23 APPROVED, #24 HIDDEN_BY_REPORT, #25 REMOVED. Review #23 `37e9120a-2b4b-4a43-8156-f261852c88d6` có PNG + MP4 thật và reply **QA-PDP6 official reply for media review 23**. Public summary 2.87, UI làm tròn **2.9/5 · 23 đánh giá · 1 có ảnh/video**.

## 2. Ma trận kết quả

| ID | Trước lượt này | Kết quả | Nội dung đã thực thi / giới hạn |
|---|---|---|---|
| PDP01 | Một phần | **Đạt** | Chạy đủ 6 tổ hợp 2×3; 3 SKU thật/3 tổ hợp không tồn tại; category path, nhãn, giá, gallery đồng bộ; INACTIVE không hiện. |
| PDP02 | Chưa chạy | **Đạt** | Gallery SKU ưu tiên; fallback Product; thứ tự ảnh, ảnh object thiếu có fallback; video thật; thumbnail IMAGE SKU → IMAGE Product → placeholder, không dùng VIDEO. |
| PDP03 | Chưa chạy | **Đạt** | Admin Product 21/SKU A 11; public Product 20/A10; SKU C 1 giữ nguyên. UI hiện đúng 10/20 media theo selection. |
| PDP04 | Một phần | **Đạt** | IN_STOCK cho thêm; OUT_OF_STOCK khóa thêm; UNKNOWN có giải thích và thêm thành công vào giỏ thật. |
| PDP05 | Một phần | **Đạt một phần** | Inventory timeout, missing SKU, pending >30 s và phục hồi đã có UI + API; `no-store`. Tắt cờ đạt qua API BFF thật, thiếu UI cho chính cấu hình false do frontend tạm bị chặn. |
| PDP06 | Một phần | **Có lỗi** | Chủ động Review down/zero summary/Product down đều hiển thị fallback đúng; nhưng Product timeout tự phát vẫn xảy ra khi không fault, giữ mở F17-08 P1. |
| PDP07 | Một phần | **Đạt** | Đủ 6 nhánh slug sai/missing/DRAFT/HIDDEN/deleted/không SKU ACTIVE: API404 và UI not-found, không nút mua. |
| PDP08 | Chưa chạy | **Đạt** | APPROVED-only, rating/SKU/media/combined-empty, cursor 20→23 không trùng, clear filter; media/reply đúng review, DTO không lộ trường riêng tư. Tải mới media thành công. |
| PDP09 | Một phần | **Có lỗi** | Anonymous API401/không ghi; login giữ owner/SKU; report sau login lưu đúng review/owner. **Quantity3 bị reset1** rồi gửi delta 1 — F06-01 P2. |
| PDP10 | Chưa chạy | **Có lỗi** | Base/markdown và nhãn PDP cập nhật đúng, Cart dùng current_price và giữ giá lúc thêm; public media URL/không storage_key. **Cart hiện mã thuộc tính** — F06-02 P3. Không chứng nhận browser clock-skew; xem giới hạn. |

### PDP01 — đủ tổ hợp

| Cấu hình | Màu | Thực tế |
|---|---|---|
| 128GB | Bạc | Không SKU; cảnh báo; nút chọn biến thể bị khóa |
| 128GB | Đen | SKU B; 200.003 ₫; gallery Product |
| 128GB | Xanh | SKU A; 100.001 ₫; gallery SKU |
| 256GB | Bạc | SKU C; 300.007 ₫; video SKU |
| 256GB | Đen | Không SKU; không ghép giả |
| 256GB | Xanh | Không SKU; không ghép giả |

512GB/Đỏ không có trong axes public. [Snapshot cả sáu tổ hợp](./e2e-pdp-evidence-2026-10-15/PDP01-all-six-combinations.json), [ảnh tổ hợp invalid](./e2e-pdp-evidence-2026-10-15/PDP01-invalid-combination.png).

### PDP02–03 — gallery/media

Product có 21 media, SKU A 11, SKU C 1; public trả 31 media trong một mảng, phân nhóm bằng `sku_id`: **20 + 10 + 1**. Mỗi nhóm đã đối chiếu `sort_order` tăng dần, không nhầm31 là31 media Product.

SKU A lấy `sku-10.png` đầu tiên; object `sku-9.png` cố ý không upload, khi chọn UI hiện **Ảnh chưa khả dụng**. SKU B không có gallery SKU nên dùng20 media Product, ảnh đầu `product-20.png`. SKU C có video riêng nên gallery dùng video; thumbnail vẫn lấy IMAGE Product. Video có controls, readyState4, error=null. Product giá không có bất kỳ media nào hiển thị placeholder URL `/media/placeholder/product.svg`.

[Gallery Product](./e2e-pdp-evidence-2026-10-15/PDP02-product-gallery-ui.txt), [ảnh lỗi](./e2e-pdp-evidence-2026-10-15/PDP02-broken-image-ui.txt), [video](./e2e-pdp-evidence-2026-10-15/PDP02-video-ui.txt), [ảnh video](./e2e-pdp-evidence-2026-10-15/PDP02-video.png), [placeholder trên PDP giá](./e2e-pdp-evidence-2026-10-15/PDP10-after-markdown.png).

### PDP04–06 — tồn, dependency và phục hồi

- A IN_STOCK hiện “Còn hàng”, cho thêm. B OUT_OF_STOCK hiện “Tạm hết hàng”, nút thêm disabled. Khi C mất projection: UNKNOWN, có câu giải thích chưa xác định tình trạng hàng; thực hiện thêm thật thành công, cart C=1.
- C missing và A pending work từ 40 s trước: A/C UNKNOWN, B vẫn OUT_OF_STOCK; lỗi độc lập từng SKU. Khôi phục projection và request sau nhận lại trạng thái.
- Pause Inventory: catalog HTTP 200, batch UNKNOWN; unpause → HTTP 200 và đọc lại tồn. Response `Cache-Control: no-store`, không giữ degraded thành dữ liệu chắc chắn.
- BFF tạm `inventory.enabled=false`: HTTP 200, A/B/C đều UNKNOWN dù BFF chính có tồn xác định. Đây là bằng chứng API, không ghi nhận như đã qua browser cấu hình false.
- Zero summary hợp lệ: AVAILABLE/total_reviews 0, UI “Chưa có đánh giá cho sản phẩm này”. Pause Review: status UNAVAILABLE, summary=null, UI “Đánh giá đang tạm gián đoạn”; catalog/chọn SKU vẫn dùng được, không giả0 sao.
- Pause Product: HTTP 503/PRODUCT_DETAIL_UNAVAILABLE, UI lỗi trang và không render catalog giả. Hai lần fault Product đều phục hồi200 sau unpause. Đây là hành vi fail-closed **đúng**, tách biệt với timeout tự phát F17-08.

[IN_STOCK](./e2e-pdp-evidence-2026-10-15/PDP04-in-stock-ui.txt), [OUT_OF_STOCK](./e2e-pdp-evidence-2026-10-15/PDP04-out-of-stock.png), [UNKNOWN thêm thật](./e2e-pdp-evidence-2026-10-15/PDP04-unknown-add-result-ui.txt), [pending >30 s](./e2e-pdp-evidence-2026-10-15/PDP05-pending-over30-ui.txt), [missing SKU](./e2e-pdp-evidence-2026-10-15/PDP05-missing-sku-ui.txt), [Inventory timeout](./e2e-pdp-evidence-2026-10-15/PDP05-inventory-timeout-ui.txt), [Review unavailable](./e2e-pdp-evidence-2026-10-15/PDP06-review-unavailable.png), [zero summary](./e2e-pdp-evidence-2026-10-15/PDP06-zero-summary-ui.txt), [Product fault](./e2e-pdp-evidence-2026-10-15/PDP06-product-unavailable.png).

### PDP07 — không public sản phẩm không hợp lệ

Đã mở browser và đối chiếu API cho: `BAD_SLUG`, `qa-pdp6-missing-20261015`, `qa-pdp6-draft-20261015`, `qa-pdp6-hidden-20261015`, `qa-pdp6-deleted-20261015`, `qa-pdp6-no-active-20261015`. Cả6 UI “Không tìm thấy trang này”, không nút mua; API404. [Bằng chứng sáu nhánh](./e2e-pdp-evidence-2026-10-15/PDP07-all404-ui.json).

### PDP08 — public review list

- Trang đầu20 review #23…#04; “Tải thêm” →23 review #23…#01, không trùng; hết cursor. Hidden #24/Removed #25 không xuất hiện trong API hoặc UI.
- Rating3: đúng 5 review #23/18/13/08/03. SKU A: đúng 8 review #22/19/16/13/10/07/04/01.
- Chỉ media: đúng 1 review #23, đúng ảnh/video và reply. SKU A + media: empty hợp lệ, không biến thành lỗi tải.
- Filter hiện trên URL đúng rating/sku_id/has_media; đổi filter reset cursor. Clear về URL reviews không query,20 review đầu và checkbox unchecked.
- Public DTO không có eligibility, report_count/active_report_count, owner_user_id, legal_reason. Alias ẩn danh, không tên/email thật. Media và reply gắn đúng review.
- “Tải mới ảnh/video” sau lượt login/report: ảnh complete=true/naturalWidth320; video readyState4/controls=true/error=null.

[Trang đầu](./e2e-pdp-evidence-2026-10-15/PDP08-page1-ui.txt), [tải thêm](./e2e-pdp-evidence-2026-10-15/PDP08-load-more-ui.txt), [rating](./e2e-pdp-evidence-2026-10-15/PDP08-rating-filter-final-ui.txt), [SKU](./e2e-pdp-evidence-2026-10-15/PDP08-sku-filter-ui.txt), [combined empty](./e2e-pdp-evidence-2026-10-15/PDP08-combined-empty-ui.txt), [media/reply](./e2e-pdp-evidence-2026-10-15/PDP08-media-filter-ui.txt), [clear](./e2e-pdp-evidence-2026-10-15/PDP08-clear-filter-ui.txt), [tải mới](./e2e-pdp-evidence-2026-10-15/PDP08-refreshed-media-ui.txt).

### PDP09 — anonymous → login → tiếp tục

Anonymous POST add/report đúng endpoint trả 401. UI chỉ dẫn đăng nhập, không tạo giỏ khách hoặc mutation trước xác thực. Chọn SKU C/quantity 3, login Buyer, quay về đúng SKU C nhưng quantity 1; bấm thêm gửi1, cart C từ 1 thành 2 thay vì4. Chi tiết F06-01 bên dưới.

Nhánh report: anonymous → login → về `/products/qa-pdp6-20261015/reviews`; sau khi phục hồi Product timeout, mở lại report #23 theo UX hiện có, chọn OTHER và gửi detail **QA-PDP6 login report test 20261015**. Dialog đóng; DB có đúng 1 report PENDING, review_id đúng #23 và reporter trùng user của phiên admin đang đăng nhập. Không chứng nhận auto-open/resubmit intent; UX hiện tại yêu cầu bấm lại báo cáo sau quay về danh sách.

[Anonymous report](./e2e-pdp-evidence-2026-10-15/PDP09-report-anonymous-ui.txt), [trang sau login bị timeout](./e2e-pdp-evidence-2026-10-15/PDP09-report-after-login-ui.txt), [phục hồi](./e2e-pdp-evidence-2026-10-15/PDP09-report-after-login-recovered-ui.txt), [dialog đã đóng](./e2e-pdp-evidence-2026-10-15/PDP09-report-submitted-final-ui.txt). Đối chiếu DB ở runtime label `report-owner-verification`.

### PDP10 — giá, nhãn và DTO

1. Base/selling 111111, label **QA Label trước**; thêm 1 vào Cart bằng UI.
2. API đổi label **QA Label sau**, base 222223; reload PDP hiện222.223 ₫ và nhãn mới.
3. Campaign58 publish markdown FIXED_VND10001, priority 777, chỉ Product giá QA. Sau hội tụ, PDP base 222223/selling 212222, UI giá 212.222 ₫ và giá gốc222.223 ₫ gạch ngang.
4. Cart sau đọc mới: `catalog_freshness=CURRENT`, `current_price.amount_minor=212222`, `unit_price_at_add.amount_minor=111111`. UI cảnh báo giá đổi, tạm tính dùng giá hiện tại; không overwrite giá lúc thêm. Nhãn Cart vẫn là code, xem F06-02.
5. Public PDP không có `storage_key`; media và thumbnail là URL dựng qua `/media/...`. Không suy luận privacy public từ admin response vốn có storage_key theo contract.

Code PDP render trực tiếp `sku.selling_price_vnd` và `axis.name`, không có timer reprice ở component này. **Chưa đổi/giả lập đồng hồ client qua browser**, vì vậy chỉ có kiểm tra source hỗ trợ cho nhánh clock-skew, không ghi là đã chạy clock-skew E2E. Không đổi giờ hệ thống dùng chung.

[Trước thay đổi](./e2e-pdp-evidence-2026-10-15/PDP10-before-price-ui.txt), [sau base/label](./e2e-pdp-evidence-2026-10-15/PDP10-after-base-ui.txt), [sau markdown](./e2e-pdp-evidence-2026-10-15/PDP10-after-markdown-ui.txt), [Cart cuối](./e2e-pdp-evidence-2026-10-15/PDP10-cart-markdown-final-ui.txt), [ảnh toàn Cart](./e2e-pdp-evidence-2026-10-15/PDP10-cart-full.png).

## 3. Các lỗi còn mở

### F17-08 / REV12 — P1: Product timeout làm PDP không truy cập được dù không chủ động gây lỗi

**Ảnh hưởng:** khách không xem/chọn/mua được sản phẩm ở lần tải lỗi; trang public review cũng có thể không mở được vì cần Product. Tái hiện đầu lượt và sau thời gian ít hoạt động. Không chỉ xuất hiện trong khoảng pause Product.

**Tái hiện:** mở `/products/dien-thoai-terra-x1` hoặc PDP QA trên stack local đang chạy bình thường; khi cold/idle, quan sát page error. Gọi BFF tương ứng, sau đó thử tải lại. Lỗi gián đoạn nên không hứa mọi lần gọi đều lỗi.

**Expected:** Product hợp lệ đọc được với độ ổn định phù hợp khi các service hoạt động. **Actual:** `503 PRODUCT_DETAIL_UNAVAILABLE`, retryable=true; UI “Thông tin sản phẩm đang tạm gián đoạn”, có lúc thông điệp hệ thống phản hồi quá chậm. Fail-closed đúng contract nhưng availability chưa đạt.

| Thời điểm UTC | Bằng chứng |
|---|---|
| 15:10:19 | Baseline BFF503,883 ms; trace `5f3af446d0a213b338141df3eb8ddfe5` |
| 15:10:20 | Baseline BFF503,908 ms; trace `5fd8021f677aa590b504a5f554447ba0` |
| Ngay sau đó | Ba BFF200:792/499/419 ms; một số enrichment Inventory/Review degraded |
| 16:40:02 | UI reviews sau login lỗi; trace `ba0b482c5701fe03afecd8e84bbc642d`; BFF log Product 475 ms / budget400 ms |
| 16:41:14 | Retry vẫn lỗi; trace `5d9376a75a7364a3e39bd31ce22b9d8f`;900 ms /400 ms |
| 16:41:15 | Trace `92c6594ba441dd8942c91b70fb2cdba8`;412 ms /400 ms |
| 16:56:14 | Sau cleanup, mở lại PDP giá vẫn page error; trace `9a3c3767e59fbe42fda9f2054cdaf564`; Product437 ms / budget400 ms, không còn service pause hoặc container tạm |

Sau warm lại, ba API PDP QA200 ở345/93/191 ms; không coi một chuỗi pass là đã đóng lỗi gián đoạn. Log cũng có Inventory/Review timeout khoảng304–305 ms trên budget300 ms. Cart một số lần trả 200/DEGRADED/current_price=null; đọc lại có CURRENT và giá đúng. Không báo null này là tính tiền sai: đó là fallback bảo thủ khi chưa đọc được catalog.

**Chưa kết luận root cause mới:** chỉ xác nhận dependency deadline và triệu chứng hiện hành; chưa có load test/SLO hoặc profiling trong lượt này. Không đổi budget để che lỗi.

[Ảnh timeout ban đầu](./e2e-pdp-evidence-2026-10-15/initial-timeout.png), [DOM ban đầu](./e2e-pdp-evidence-2026-10-15/initial-timeout-ui.txt), [log baseline](./e2e-pdp-evidence-2026-10-15/bff-baseline.log), [log sau idle](./e2e-pdp-evidence-2026-10-15/bff-late.log), runtime `baseline-pdp-*`, `late-main-pdp-*`, `price-cart-markdown`, `final-price-cart`.

[Ảnh lỗi tự phát cuối lượt](./e2e-pdp-evidence-2026-10-15/final-spontaneous-timeout.png), [DOM cuối](./e2e-pdp-evidence-2026-10-15/cleanup-pdp-ui.txt), [log đúng trace cuối](./e2e-pdp-evidence-2026-10-15/bff-final-timeout.log).

### F06-01 — P2: mất quantity khi đăng nhập từ PDP

**Ảnh hưởng:** khách đã chọn3 nhưng thao tác tiếp theo chỉ thêm 1. Owner và SKU vẫn đúng; lỗi làm mất ý định số lượng, không phải ghi nhầm tài khoản hoặc ghép sai SKU.

**Các bước tái hiện:**

1. Mở origin anonymous `/products/qa-pdp6-20261015`.
2. Chọn **256GB / Bạc**, nhập **3** ở Số lượng.
3. Bấm **Đăng nhập để thêm vào giỏ**, đăng nhập tài khoản QA Buyer.
4. Khi quay lại PDP, kiểm tra SKU và Số lượng.
5. Bấm **Thêm vào giỏ hàng**, đối chiếu cart trước/sau.

**Expected:** giữ SKU C và quantity 3; cart C có sẵn1 thì sau thao tác thành 4. **Actual:** giữ SKU C nhưng input reset1; toast báo biến thể có 2, API Cart từ 1→2. SKU Voucher không liên quan vẫn quantity 1. Bằng chứng API ở `PDP09-cart-before-resume` (15:29:09Z) và `PDP09-cart-after-resume` (15:29:24Z).

**Dấu hiệu nguyên nhân trong source:** [add-to-cart-button.tsx:29](../../frontend/src/components/product/add-to-cart-button.tsx#L29) tạo next chỉ có `?sku=...`; [product-detail-page-content.tsx:16](../../frontend/src/components/product/product-detail-page-content.tsx#L16) khởi tạo quantity 1 và không khôi phục quantity từ intent. Đây là đối chiếu source với triệu chứng runtime, chưa sửa.

**Hướng sửa đề xuất:** lưu quantity hợp lệ cùng SKU trong return intent, phục hồi sau login; validate giới hạn trước khi dùng; không tự thêm hai lần khi reload/back. Retest quantity 1/3/100, đổi SKU, cancel login và quay lại.

[Trước login quantity 3](./e2e-pdp-evidence-2026-10-15/PDP09-before-login-ui.txt), [ảnh trước](./e2e-pdp-evidence-2026-10-15/PDP09-before-login.png), [sau login quantity 1](./e2e-pdp-evidence-2026-10-15/PDP09-after-login-ui.txt), [ảnh sau](./e2e-pdp-evidence-2026-10-15/PDP09-after-login.png), [Cart thực tế](./e2e-pdp-evidence-2026-10-15/PDP09-cart-ui.txt).

### F06-02 — P3: Cart hiện mã thuộc tính thay nhãn từ catalog

**Các bước:** thêm fixture **QA PDP6 Price**, đổi tên attribute `qa-pdp6-axis` từ **QA Label trước** sang **QA Label sau** qua API; reload PDP và Cart.

**Expected theo tiêu chí nhãn của PDP10:** nhãn đọc được, thống nhất với catalog; nếu Cart có policy snapshot nhãn thì cần hiển thị nhãn snapshot rõ ràng. **Actual:** PDP nhận đúng “QA Label sau”, Cart vẫn **qa-pdp6-axis: Một**. Các sản phẩm khác cũng hiện `cau-hinh`, `mau-sac`. Reload không sửa được vì UI in thẳng key `variant_attributes`.

**Ảnh hưởng:** hiển thị thuật ngữ kỹ thuật/không thân thiện, nhãn không đồng nhất giữa PDP và Cart. Giá212222 và snapshot 111111 vẫn đúng; không có bằng chứng sai tính tiền do lỗi này.

**Đối chiếu:** [cart-item.tsx:41](../../frontend/src/components/cart/cart-item.tsx#L41) dùng `Object.entries(...).map(([name,value]) => ...)`. Cart DTO hiện trả map keyed by code, không có axis label; vì vậy đây là thiếu khả năng resolve/display nhãn giữa contract và UI, không khẳng định backend đang trả sai contract Cart.

**Hướng xử lý:** thống nhất nguồn nhãn Cart (catalog enrichment hoặc snapshot nhãn có chủ đích), tránh hardcode code→tiếng Việt chỉ cho dữ liệu mẫu. [PDP nhận nhãn mới](./e2e-pdp-evidence-2026-10-15/PDP10-after-markdown-ui.txt), [Cart còn code](./e2e-pdp-evidence-2026-10-15/PDP10-cart-markdown-final-ui.txt), [ảnh toàn Cart](./e2e-pdp-evidence-2026-10-15/PDP10-cart-full.png).

## 4. Quan sát khác và lỗi của công cụ chuẩn bị

- **Gateway tạm404 ở các route admin hợp lệ:** 15:10:57–15:11:25Z, GET categories/attributes/products với token vừa login200 trả 404; tới15:12:00 categories/attributes lại200. Có trong runtime labels `categories`, `attributes`, `admin-session-check`. Chưa xác định nguyên nhân; ghi nhận sự cố môi trường riêng, không quy cho PDP hoặc auth khi chưa có bằng chứng. Không chặn kết quả cuối vì đã kiểm tra lại thành công.
- **Các lỗi chuẩn bị đã khắc phục, không phải defect ứng dụng:** đọc admin nhầm SKU ID thay Product ID; lần đầu dùng sai Cart route; payload receipt/adjustment thiếu/sai field400; tạo child dưới category đang có Product 409 CATEGORY_NOT_LEAF; gửi markdown FIXED_VND value dạng integer thay Money object400. Sau sửa payload/route, API thật thành công. Helper cũng từng kỳ vọng201 thay200 cho receipt, đã sửa. Lần assertion cuối đầu tiên gặp CartDEGRADED/current_price=null; chạy lại CURRENT thì assertions đạt, không bỏ qua bằng chứng degraded cũ.
- **Ảnh404 cố ý:** object sku-9.png thiếu là fixture để kiểm fallback, không tính lỗi mới.
- **Frontend tạm bị chặn:** hai lệnh docker run UI tạm đều bị bộ duyệt tự động trả `blocked by policy`; phương án thứ hai chỉ mount read-only và bind127.0.0.1 vẫn bị chặn. Không nêu lý do cụ thể. Dừng tại đây, không chứng nhận nhánh flagfalse qua browser.
- Lỗi telemetry Statsig/Cloudflare403 từ công cụ điều khiển browser không phải response của storefront/Gateway, không đưa vào danh sách defect sản phẩm.

## 5. Khôi phục môi trường và phần chưa chứng nhận

**Đã hoàn tất:** unpause toàn bộ service; restore projection fault QA; xóa đúng hai dòng Cart QA C/Price bằng Cart API; xác nhận các field lưu trữ của dòng Voucher cũ không đổi, Cart còn 1 unit. Campaign58 CANCELLED qua transition API. BFF tạm đã stop/remove, file env riêng đã xóa; frontend tạm bị chặn nên không được tạo. Không đổi cấu hình primary service hoặc đồng hồ hệ thống.

Giữ các Product/SKU/media/review/category/attribute có prefix QA-PDP6 và một report QA PENDING để tái hiện, cùng tồn của fixture. Không có đơn hàng hoặc thanh toán thật được tạo trong lượt này. Dữ liệu QA còn public trên môi trường local; campaign không còn áp giá markdown, nên khi kiểm lại fixture giá sau cleanup sẽ thấy base 222223.

**Còn thiếu bằng chứng:** UI cấu hình inventory flagfalse (PDP05); browser clock-skew (PDP10). Các nhánh ngoài phần6 như malformed dependency response/bulkhead/load, toàn bộ viewport/a11y, full order→eligibility/moderation không được chứng nhận bởi báo cáo này.

**Điều kiện retest/đóng lỗi:** F17-08 cần retest cold/idle có trace và ổn định sau sửa; F06-01 cần login giữ đúng quantity và Cart delta; F06-02 cần policy nhãn thống nhất cùng runtime PDP/Cart. Không có lỗi nào được ghi “đã sửa” trong lượt test này.

[Đối chiếu giỏ sau cleanup qua UI](./e2e-pdp-evidence-2026-10-15/cleanup-cart-ui.txt), [tóm tắt assertion và giới hạn](./e2e-pdp-evidence-2026-10-15/verification-summary.json). Hai helper `scripts/pdp-e2e-runtime.mjs` và `scripts/pdp-e2e-extra.mjs` hỗ trợ chuẩn bị/API/assertion của lượt này, không phải suite browser tự động hoặc suite CI độc lập. Assertion giá markdown được chạy đạt trước cleanup; sau khi campaign CANCELLED, không kỳ vọng fixture tiếp tục có giá212222.
