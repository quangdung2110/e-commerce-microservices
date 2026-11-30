# Đề xuất: đưa đường Submit → PAID lên ≥1.000 CCU

Ngày: 25/10/2026, Asia/Bangkok. Trạng thái: **Proposed — chưa có ADR, chưa triển khai, chưa có benchmark trước/sau.**

Đầu vào: [capacity Submit → PAID 24–25/10](submit-paid-capacity-2026-10-24.md) (15 CCU), [baseline Checkout → PAID](checkout-payment-baseline-2026-10-24.md), [workload 10k](checkout-payment-10000-workload.md) và [đề xuất Purchase Core](checkout-purchase-core-proposal-2026-10-24.md). Tài liệu này **không thay** Purchase Core. Nó định lượng vì sao cần thay đổi đó, bổ sung những phần Purchase Core chưa nói tới (Temporal, push thay poll, hot SKU, admission, môi trường đo) và xếp thứ tự triển khai theo lợi ích trên mỗi đơn.

## 1. Tóm tắt

- Theo định nghĩa của bài đo, 15 CCU có nghĩa là **khoảng 3,1–3,3 đơn PAID/s**. Con số này thấp hơn khâu yếu nhất từng đo riêng lẻ khoảng 40–80 lần (dispatcher Order khoảng 125 đơn/s, Inventory SKU nóng khoảng 241 đơn/s). Vì vậy vấn đề không nằm ở một service chậm. Nó nằm ở **lượng công việc bền vững (durable) mà mỗi đơn phải đi qua**.
- Số liệu thô của lượt 15 CCU cho thấy Temporal ghim ở **~96% của 1 CPU** suốt cửa sổ đo. PostgreSQL dùng chung trung bình **~135% CPU**. Quy ra, mỗi đơn tốn khoảng **0,3 CPU-giây Temporal và 0,3–0,4 CPU-giây PostgreSQL**. Ngoại suy tuyến tính lên 300 đơn/s sẽ cần khoảng 90 core Temporal và 100 core PostgreSQL. Thêm phần cứng không giải quyết được; phải giảm chi phí mỗi đơn **10–30 lần**.
- Đề xuất gồm 7 lớp thay đổi, xếp theo lợi ích/chi phí. Ba lớp có tác động lớn nhất là (1) **đưa Temporal ra khỏi happy path**, (2) **gộp Submit thành một transaction cục bộ** (Purchase Core) và (3) **push kết quả thay vì poll**. Hot SKU và admission control là điều kiện để giữ được 1.000 CCU khi có burst.
- Mục tiêu thiết kế đề xuất: **300 đơn PAID/s duy trì, burst 1.000 Submit cùng lúc không lỗi, p95 thời gian máy Submit → PAID ≤ 2 s**, trên một primary PostgreSQL cho core. Mục tiêu này phủ cả hai cách hiểu "1.000 CCU" ở §2.

## 2. "15 CCU" thực sự nghĩa là gì, và "1.000 CCU" cần bao nhiêu

### 2.1. Đọc đúng con số hiện tại

Bài đo dùng closed loop **không có think time**. Mỗi "user" Submit, chờ PAID, rồi lập tức có user mới thế chỗ. Theo định luật Little, `CCU = throughput × thời gian phiên`:

| Lượt r2 tại 15 CCU (raw samples) | Giá trị |
|---|---:|
| Phiên hoàn tất trong cửa sổ 120 s | 377 → **3,14 đơn/s** |
| Submit → PAYMENT_READY, p50 / p95 | 1,98 s / 4,13 s |
| Provider confirm (simulator) | ~0,2 s |
| Capture → client thấy PAID, p50 / p95 | **2,2 s / 2,4 s**, gần như toàn bộ là chu kỳ poll 2–3 s |
| Tổng phiên p50 / p95 | 4,4 s / 6,8 s |

Ba điểm cần giữ khi đánh giá:

1. **Khoảng một nửa thời gian phiên là chờ lượt poll kế tiếp**, không phải backend xử lý. Đây là chi phí thiết kế (poll), không phải chi phí tính toán.
2. **Gate rất chặt.** Chỉ một HTTP 503 ở bất kỳ đâu cũng đánh trượt cả mức tải, kể cả khi recovery sau đó thành công. Mọi đơn trong 46 run cuối cùng đều PAID và đối soát đúng. Vấn đề là **tail latency**, không phải mất đơn.
3. **Môi trường bị overcommit.** Tổng CPU limit của stack bench khoảng 24 vCPU trên host 16 vCPU, chưa tính stack observability. `.wslconfig` cấp 16 GB trong khi host chỉ có khoảng 15,2 GB RAM, nên có paging. Theo cách quy đổi ở trên, 15 CCU tương đương khoảng 11.000 đơn/giờ. Với journey thật khoảng 45 s (xem lại đơn + nhập thẻ), con số đó ứng với **khoảng 140 người mua đồng thời trong checkout**.

Dù vậy, 3 đơn/s vẫn thật sự kém. Vì các thành phần đo riêng lẻ đều nhanh hơn rất nhiều, kết luận là **cách ghép chúng lại** đang tốn kém.

### 2.2. Quy đổi mục tiêu 1.000 CCU

| Cách hiểu | Thời gian phiên | Throughput cần |
|---|---|---:|
| A. Định nghĩa của bài đo (Submit → PAID, think time = 0), giữ latency hiện tại | 4,4 s | ~230 đơn/s |
| A'. Như A nhưng đã có push (phiên ~2 s) | 2 s | ~500 đơn/s |
| B. 1.000 người trong journey thật (Preview → PAID, ~45 s) | 45 s | ~22 đơn/s |
| Mục tiêu 10k của [workload](checkout-payment-10000-workload.md) | ~45 s | ~222 đơn/s |

Lưu ý: ở cách hiểu A, phiên càng ngắn thì throughput cần càng cao. Do đó **mục tiêu nên chốt bằng throughput hoàn tất và SLO latency, không chốt bằng CCU trần**. Đề xuất **300 đơn/s duy trì**. Mức này phủ A với phiên ≤ 3,3 s, phủ B với dư khoảng 13 lần, và tiệm cận mục tiêu 10k-journey. Cộng thêm **burst 1.000 Submit trong một giây** cho flash sale.

## 3. Chẩn đoán: đơn hàng đang tốn ở đâu

### 3.1. Tài nguyên trong lượt 15 CCU (r2, lấy mẫu mỗi ~7 s)

| Thành phần | Limit | CPU trung bình lúc có tải | CPU / đơn (≈ trung bình ÷ 3,14) |
|---|---:|---:|---:|
| Temporal (auto-setup) | 1 CPU | **~96%, liên tục 92–100%** | **~0,31 CPU-s** |
| PostgreSQL (dùng chung cho mọi service + Temporal + CDC) | 3 CPU | ~135% (nền idle khoảng 30%) | **~0,33–0,43 CPU-s** |
| Order | 2 CPU | ~29% | ~0,09 CPU-s |
| Checkout, Payment, Inventory, Promotion, Kafka, Connect… | — | mỗi service < 15% | nhỏ |

Temporal là khâu bão hoà sớm nhất. Khi Temporal bão hoà, workflow task phải xếp hàng, Submit → PAYMENT_READY kéo dài từ ~0,7 s (ở 1 đơn/s) lên ~2 s, và đuôi phân phối vượt deadline của Checkout. Ngoại suy tuyến tính chỉ là ước lượng thô (nó gồm cả overhead của trạng thái bão hoà và tác vụ nền theo shard), nhưng bậc độ lớn đã đủ để kết luận: **ở 300 đơn/s, cấu hình hiện tại cần khoảng 90 core Temporal và khoảng 100 core PostgreSQL**. Không môi trường hợp lý nào nên trả mức đó cho một đơn hàng.

### 3.2. Một đơn happy path đi qua những gì

Đối chiếu [Checkout architecture §5](../checkout/architecture.md), [Order architecture](../order/architecture.md) và [CheckoutWorkflowImpl](../../java/services/order-service/src/main/java/com/ecommerce/order/workflow/CheckoutWorkflowImpl.java):

```text
Submit
 Checkout: Lua claim → RPC Cart ∥ Product → RPC Promotion → POST Order
 Order:    tx submission + workflow_message + dispatch → dispatcher → Temporal SignalWithStart
 Temporal: prepareOrder (tx) → reserveInventory (RPC → tx) → reservePromotion (RPC → tx, 50%)
           → initiatePayment (RPC → Payment tx → provider → tx) → markPaymentReady (tx + NOTIFY)
 Order:    waiter wake → đọc DB/Payment → trả HTTP → Checkout Lua ghi kết quả
Thanh toán
 Provider → webhook → Gateway → Payment inbox tx + outbox → Debezium → Kafka
 → Order consumer tx (inbox + workflow_message) → dispatcher → Temporal signal
 → applyPaymentResult (tx PAID + outbox) → client poll mới thấy PAID
Sau PAID
 commitInventory ∥ confirmPromotion → completePostPayment
```

Tổng cộng khoảng **13–15 hop service-to-service, hơn 12 transaction nghiệp vụ, khoảng 10 activity Temporal (mỗi activity cần một activity task và một workflow task, cùng nhiều history event và nhiều lần ghi persistence), 2 hop CDC/Kafka và 2 lần qua dispatcher**. Từng bước đều đúng và có lý do: idempotency, recovery, fencing. Nhưng nhân lại, chúng tạo ra chi phí như đo được ở §3.1.

### 3.3. Nguyên nhân của các lỗi 503 lẻ tẻ (tail)

- Checkout `redis-timeout=200ms` đặt cạnh các container bị CPU quota throttle. Một lần Checkout Redis vọt lên 91% CPU, nhiều khả năng do AOF rewrite (fork). Đây là giả thuyết, cần log Redis để xác nhận.
- Lúc 17:00:33, Order chạy 101% CPU trong khi PostgreSQL chỉ 13% và Temporal 5%: toàn bộ đường ống đứng chờ một process. Mẫu này giống một GC pause dài với heap 384 MiB, trong khi một process Order gánh đồng thời HTTP, Temporal worker, Kafka consumer và dispatcher. Đây cũng là giả thuyết; cần bật GC log để xác nhận.
- Mỗi service chỉ có một replica, nên một lần khựng ở bất kỳ đâu cũng biến thành lỗi cho client.

Những lỗi này nằm ở lớp **vận hành**, không phải lớp kiến trúc. Nhưng với gate zero-error, chính chúng quyết định con số CCU.

## 4. Các hệ thống lớn làm gì (chỉ lấy nguyên tắc đã công bố)

| Nguồn | Nguyên tắc áp dụng ở đây |
|---|---|
| Shopify pods: [High Scalability](https://highscalability.com/how-shopify-scales-to-handle-flash-sales-from-kanye-west-and/), [InfoQ](https://www.infoq.com/presentations/shopify-architecture-flash-sale/) | Tầng stateful (MySQL/Redis) bị cô lập theo pod, tầng web/worker stateless dùng chung để dồn capacity cho shop đang flash sale. Scale ngang ở lớp stateless; lớp stateful chia theo khoá nghiệp vụ. |
| [Shopify — Scaling inventory reservations](https://shopify.engineering/scaling-inventory-reservations) | Reservation và ledger nằm cùng một DB để có ACID. Pool unit có giới hạn giúp tránh dồn mọi reserve lên một counter row. |
| [Alibaba X-Engine, SIGMOD 2019](https://users.cs.utah.edu/~lifeifei/papers/sigmod-xengine.pdf); [OceanBase về hot row](https://en.oceanbase.com/blog/2596911872) | Hot row của tồn kho là vấn đề hạng nhất trong khuyến mãi lớn; được xử lý riêng (gom cập nhật, chia nhỏ), không trông vào scale chung. |
| Mẫu flash sale phổ biến ([tổng hợp](https://techinterview.org/system-design-flash-sale/)) | Có cổng chặn sớm khi hết hàng (Redis atomic), hàng đợi đặt đơn bất đồng bộ, DB là nguồn sự thật. Cổng Redis chỉ lọc tải, không phải authority. |
| Temporal: [Local Activity](https://docs.temporal.io/local-activity), [history shards](https://community.temporal.io/t/update-history-shards/18745), [auto-setup](https://github.com/temporalio/docker-compose) | Mỗi activity thường tốn history event và một vòng qua server; local activity rẻ hơn nhiều. Image auto-setup mặc định 4 history shard, không dành cho production; số shard không đổi được sau khi tạo cluster, và với ít shard thì nút thắt là DB lock theo shard. |
| [Shopify — Resilient payment systems](https://shopify.engineering/building-resilient-payment-systems) | Giữ idempotency key, reconciliation và load test với provider mô phỏng. Không đánh đổi tính đúng tài chính lấy tốc độ. |

Điểm chung: các hệ thống lớn **không có bước orchestration bền vững cho từng bước cục bộ của đơn hàng thông thường**. Họ chốt quyền bán, voucher và đơn trong **một ranh giới transaction ngắn**, đẩy phần còn lại sang sự kiện, và chỉ tách dữ liệu stateful khi một primary không còn đủ.

## 5. Thiết kế đề xuất

```mermaid
flowchart LR
  B[Buyer] --> G[Gateway]
  G -->|Preview| CK[Checkout BFF stateless]
  G -->|Submit / SSE kết quả| PC[Purchase Core, N replica]
  CK -.->|quote có version, ký| PC
  PC -->|admission: bounded in-flight + queue có deadline| TX[(Core PostgreSQL riêng<br/>order + sales inventory buckets + voucher ledger + outbox)]
  PC -->|sau commit, idempotent| PAY[Payment]
  PAY --> PRV[Provider]
  PRV -->|webhook| PAY
  PAY -->|fact đã persist, Kafka| PC
  TX -.->|outbox/CDC| K[Kafka]
  K --> DS[Order mgmt / Fulfillment / Notification / Search]
  PC -.->|chỉ ngoại lệ: timeout, compensation, refund| T[Temporal cluster riêng]
```

### Lớp 1 — Đưa Temporal ra khỏi happy path (tác động lớn nhất)

**Vì sao.** Temporal là khâu bão hoà đầu tiên, tốn khoảng 0,3 CPU-s cho mỗi đơn, và kéo theo phần lớn số lần ghi PostgreSQL. Happy path của checkout là một chuỗi tuyến tính ngắn mà phần lớn bước là transaction cục bộ. Đó đúng là loại việc một state machine trong DB làm rẻ hơn hàng chục lần.

**Làm gì.** Có hai bước:

- **1a — tạm thời, ít rủi ro:** chuyển các activity chỉ chạm DB của Order (`prepareOrder`, `markPaymentReady`, `applyPaymentResult`, `completePostPayment`, `failPreparation`) sang **local activity**. Dùng persistence riêng cho Temporal và tách server thành frontend/history/matching, không dùng auto-setup. Đặt `numHistoryShards` đủ lớn ngay từ đầu (ví dụ 512, chọn bằng load test), vì sau này không đổi được. Cấp CPU theo số đo.
- **1b — đích:** happy path là state machine của Purchase Core trong PostgreSQL: `PENDING_PAYMENT → PAID → (sự kiện)`. Hạn thanh toán xử lý bằng sweeper đọc chỉ mục `payment_deadline` với `FOR UPDATE SKIP LOCKED`. Temporal chỉ khởi động khi phát sinh ngoại lệ: compensation trước thanh toán, kết quả remote không rõ, refund, reconciliation. Các bất biến ở [Purchase Core § Bất biến](checkout-purchase-core-proposal-2026-10-24.md#bất-biến-bắt-buộc) giữ nguyên.

**Đánh đổi.** Phải tự viết lại phần timer và retry mà Temporal đang lo; việc debug một luồng phân tán qua DB/outbox cũng khó hơn đọc history. Đổi lại, chi phí trên happy path giảm từ khoảng 10 activity xuống 0.

### Lớp 2 — Gộp Submit thành một transaction cục bộ (Purchase Core)

**Vì sao.** Hiện Submit gọi RPC revalidate Cart/Product/Promotion, sau đó reserve Inventory và Promotion qua hai service khác nhau, mỗi bên một transaction với idempotency riêng. Mỗi ranh giới như vậy cần thêm command result, receipt và recovery.

**Làm gì.** Theo [Purchase Core](checkout-purchase-core-proposal-2026-10-24.md):

- Quote do Preview tạo ra mang version và hạn dùng, và được ký. Submit không gọi lại Cart/Product/Promotion. Riêng stop-sale hoặc thu hồi quyền thì kiểm tra bằng một bảng revocation cục bộ.
- Trong **một** transaction: kiểm tra idempotency/quote, giữ hàng ở mọi dòng, giữ voucher/budget, tạo order `PENDING_PAYMENT` và ghi outbox. Tổng cộng khoảng 10–20 câu SQL, CPU ở mức vài ms.
- Sau commit mới gọi Payment tạo intent (giữ idempotency key bền vững). Webhook đã persist ở Payment được áp dụng cho Core trong một transaction: PAID, hold → sold, voucher → used, outbox.

| | Hiện tại | Sau Lớp 1 + 2 |
|---|---:|---:|
| Hop đồng bộ trên đường Submit | ~8–10 | 2 (Core, Payment) |
| Transaction nghiệp vụ trên happy path | >12, rải trên 5 DB | ~4 (Core × 2–3, Payment × 2) |
| Activity Temporal | ~10 | 0 |
| Lần qua dispatcher / CDC trước PAID | 2 / 1 | 0 / 1 (Payment → Core) |

**Ngân sách mục tiêu:** ≤ 15–20 ms CPU PostgreSQL cho mỗi đơn PAID. Ở 300 đơn/s, mức đó tương đương 5–6 core, nằm trong khả năng của một primary PostgreSQL được tune tốt.

### Lớp 3 — Push kết quả thay vì poll

**Vì sao.** Khoảng 2,2 s của mỗi phiên là chờ lượt poll kế tiếp. Poll còn tạo request vô ích, và ở bài 10/s đã sinh 53.011 response 429 trên một IP nguồn.

**Làm gì.** Mở **SSE hoặc long-poll** (`GET …/orders/{id}/events`, timeout 25 s) cho cả PAYMENT_READY và PAID. Cơ chế đánh thức đã có sẵn: Order ADR-027 dùng `DeferredResult` cùng LISTEN/NOTIFY và sweep 1 s. Submit trả `202` kèm `order_id` ngay sau commit, không giữ HTTP tới 12 s như hiện nay. Polling 2–3 s giữ lại làm fallback.

**Hiệu quả kỳ vọng:** capture → client thấy PAID giảm từ ~2,2 s xuống khoảng vài trăm ms, request trên mỗi phiên giảm. Như đã nói ở §2.2, push **không tự tăng throughput**: nó giảm latency, nên ở cùng CCU throughput yêu cầu lại tăng. Vì vậy Lớp 3 phải đi sau hoặc cùng lúc với Lớp 1–2.

### Lớp 4 — Hot SKU: bucket và chỉ chạm counter một lần

**Vì sao.** Profile đo có 80% đơn chứa cùng một SKU. Ở 300 đơn/s, nghĩa là 240 đơn/s cùng chạm một hàng `stock_position`, và mỗi đơn chạm **hai lần** (Reserve rồi Commit). Trần đo được sau ADR-034 là khoảng 241 đơn/s cho Reserve + Commit, tức không còn dư địa.

**Làm gì.**

1. **Chỉ chạm counter một lần:** trừ `available` khi giữ hàng; khi PAID chỉ đổi trạng thái của dòng hold, không cập nhật counter. `on_hand` vật lý được trừ khi fulfillment, có thể theo lô. Riêng thay đổi này nhân đôi trần (trần chỉ Reserve đo được khoảng 435/s).
2. **Bucket cho SKU nóng:** chia quyền bán thành N hàng con (ví dụ 8–16). Mỗi đơn chọn bucket ngẫu nhiên bằng `SKIP LOCKED`; bucket cạn thì thử bucket khác; refill giữ nguyên tổng. Không bao giờ coi "không lấy được lock" là hết hàng, như Purchase Core đã nêu.
3. **Cổng flash sale (tuỳ chọn):** Redis Lua `DECR` lọc sớm khi đã bán hết để 100.000 request không cùng đổ vào DB. Redis **không phải authority**; DB vẫn quyết định, và Redis được đồng bộ lại từ DB.

### Lớp 5 — Admission control cho burst 1.000 Submit

**Vì sao.** 1.000 Submit trong một giây vượt mọi pool nếu đi thẳng vào DB. Báo cáo flash sale cũng cho thấy khi không giới hạn đồng thời, throughput tụt dần (16 đơn/s ở mức đưa vào 300 đơn/s).

**Làm gì.** Core giới hạn số transaction đang chạy, ví dụ 32–64 mỗi primary (đã chứng minh hiệu quả ở Inventory). Phần dư nằm trong hàng đợi có deadline, ví dụ 5 s, rồi trả `202` cùng kết quả qua SSE. Chỉ khi hàng đợi đầy mới trả `429 + Retry-After` (ADR-005), không trả 503 từ bên trong. Retry nội bộ không được lộ ra thành lỗi phía client. Phòng chờ trước Preview vẫn là lớp ngoài cùng, nhưng không tính vào CCU.

### Lớp 6 — Dữ liệu và triển khai

- **PostgreSQL tách theo vai trò:** Core, Payment và Temporal mỗi bên một instance, có PgBouncer. Hiện cả stack, cộng logical decoding, dùng chung một instance 3 CPU.
- **Mỗi service ít nhất hai replica**, tách vai trò Order (HTTP / consumer / worker) bằng các cờ đã có. Heap cấp theo GC log (384 MiB là quá nhỏ cho một process Order gánh mọi vai trò), dùng G1 hoặc ZGC.
- **Redis:** `no-appendfsync-on-rewrite yes`, theo dõi `latest_fork_usec`; xem lại mức 200 ms của `redis-timeout` sau khi hết CPU throttle (không nới timeout chỉ để số đo đẹp hơn).
- **Pods/cells:** chưa cần cho 300 đơn/s. Chỉ chuẩn bị khoá phân vùng (`user_id`/`order_id`, quota quyền bán theo cell) để có thể tách khi vượt khoảng 1–2 nghìn đơn/s, theo cách Shopify tách pod.

### Lớp 7 — Đo bằng "chi phí trên mỗi đơn PAID"

Bổ sung vào harness [checkout-bench](../../loadtest/checkout-bench/README.md) các chỉ số chia cho số đơn PAID: CPU-ms theo từng thành phần, số transaction và câu SQL (`pg_stat_statements`), số action Temporal, số RPC và số request client. Một thay đổi chỉ được coi là cải thiện khi **chi phí trên mỗi đơn giảm** trên cùng envelope, không chỉ vì HTTP trả về nhanh hơn hay queue dài hơn.

## 6. Lộ trình và tiêu chí thoát

| Giai đoạn | Nội dung | Tiêu chí thoát (đo lại bằng harness hiện có) |
|---|---|---|
| **0. Sửa envelope đo** (vài ngày) | Bỏ overcommit (tổng limit ≤ host, RAM WSL < RAM thật, không chạy observability nặng trong cửa sổ đo); Temporal bằng server image với persistence riêng và shard cố định; heap/GC log; Redis rewrite | Có baseline sạch kèm số CPU/đơn. Đây là số tham chiếu mới, chưa phải cải thiện kiến trúc |
| **1. Rẻ, ít rủi ro** (1–2 tuần) | Lớp 1a (local activity), Lớp 3 (SSE/long-poll), Lớp 7 | CPU Temporal/đơn giảm ≥ 40%; capture → PAID p95 < 1 s; mức CCU zero-error mới, ba lượt 120 s |
| **2. Prototype Purchase Core** (3–6 tuần) | Lớp 1b + 2 + 4.1 cho một cohort: một kho, giỏ nhiều dòng, SKU nóng, voucher | ≤ 20 ms CPU PostgreSQL/đơn; ≥ 100 đơn/s trên envelope local; các bài correctness của Purchase Core đều pass |
| **3. Scale và burst** | Lớp 4.2–4.3, 5, 6; generator tách host, nhiều IP | 300 đơn/s trong 30 phút; burst 1.000 Submit; 0 lỗi theo gate hiện tại; drain ≤ 5 phút |

Đến hết giai đoạn 1, lợi ích có thể đến từ việc sửa envelope chứ không phải từ kiến trúc. Vì vậy phải báo cáo tách riêng hai phần này, và không quy kết quả giai đoạn 0 cho Purchase Core.

## 7. Những việc không nên làm

- **Chỉ thêm replica hoặc CPU:** Temporal với 4 shard bị giới hạn bởi lock theo shard, và PostgreSQL dùng chung vẫn là một primary. Cách này không đổi chi phí mỗi đơn.
- **Đổi sang NoSQL hoặc dùng Redis làm authority cho tồn kho/voucher:** mất ACID giữa đơn, quyền bán và voucher, đúng thứ Purchase Core cần.
- **Bỏ idempotency, outbox hay reconciliation để tăng tốc:** tính đúng tài chính là bất biến.
- **Nới timeout hoặc tắt gate để có số CCU đẹp hơn:** che tail latency chứ không loại bỏ nó.
- **Đẩy RPC cũ vào queue mà giữ nguyên công việc:** HTTP trả nhanh hơn nhưng throughput hoàn tất không đổi.

## 8. Rủi ro và câu hỏi cần chủ dự án quyết

1. **Chốt mục tiêu bằng throughput** (đề xuất 300 đơn/s cùng burst 1.000), thay cho "1.000 CCU" theo nghĩa closed loop không think time.
2. **Thay đổi ownership:** Inventory và Promotion nhường quyền bán và quyền dùng voucher cho Core, hoặc cấp quota có fencing. Đây là quyết định lớn nhất, cần một ADR riêng.
3. **Semantics quote:** cho phép giá đã báo có hiệu lực trong một khoảng ngắn, thay vì revalidate mỗi lần Submit.
4. **Phạm vi Temporal:** chỉ dùng cho ngoại lệ, refund và reconciliation, không dùng cho happy path.
5. Môi trường đích cho giai đoạn 3: k8s Docker Desktop không đủ để chứng nhận 300 đơn/s.
