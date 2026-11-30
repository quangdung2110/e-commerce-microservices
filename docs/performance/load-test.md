# Load test và fault injection

> **Trạng thái:** có kết quả route đọc công khai từ 2026-10-16 và [baseline end-to-end Checkout → PAID ngày 2026-10-24](checkout-payment-baseline-2026-10-24.md) trên stack Docker Compose local tách biệt.
> Chưa có chứng nhận 10.000 phiên Checkout → PAID hoặc số đo cluster Kubernetes. Quyết định và phạm vi: [contracts ADR-010](../../contracts/decisions/ADR-010-resilience-evidence-fault-injection-and-load-tests.md).

Mọi ADR resilience của dự án ghi con số khởi điểm "phải được xác nhận bằng load test". Tài liệu này ghi cách đo, số đo thực tế, và những gì số đo **không** chứng minh.

[Capacity Submit → PAID, 24–25/10/2026](submit-paid-capacity-2026-10-24.md) tách Preview khỏi cửa sổ đo, tìm mức concurrent zero-error trên implementation hiện tại bằng burst và closed loop. Mức xác nhận là 15 CCU trên stack local một replica với resource limits đã công bố; đây chưa phải capacity production hay chứng nhận toàn bộ SLO latency.

[Workload 10.000 phiên Checkout → client thấy PAID](checkout-payment-10000-workload.md) chốt user ở phòng chờ trước Preview không tính vào mục tiêu. Baseline mới chạy chuỗi service/Temporal/Kafka/CDC thật với provider simulator, lưu samples và đối soát tiền/tồn/voucher. Các lượt overload chưa đạt SLO; không lấy trần benchmark riêng của dispatcher/Reserve để thay thế kết quả end-to-end.

Order [ADR-027](../order/decisions/ADR-027-async-submission-checkpoint-waiters.md) thay submission poll
100 ms/request bằng `DeferredResult`, commit notification và shared batch recovery 1 s. Functional tests
kiểm tra commit/rollback, hai replica listener, deadline và recovery; chưa có benchmark write-path trước/sau.
Không suy ra RPS hoặc mức tăng throughput từ việc bỏ request thread chờ. Khi benchmark, đo đồng thời
Order API latency, waiter/executor queue/rejections, Hikari pending, query rate, CPU DB và saga latency;
thử provider chậm và listener mất kết nối trên môi trường test riêng.
Kết quả kiểm chứng chức năng: [Order async submission verification 2026-10-16](../order/async-submission-verification-2026-10-16.md)
(97 Order test pass; 164 Checkout test, 0 failure/error và 1 live test skip).

Đã có [baseline riêng cho Order workflow dispatcher một thread](./order-dispatcher-single-thread-benchmark-2026-10-16.md)
(2026-10-16): PostgreSQL và Temporal persistence thật, khoảng 54–55 start/s trong môi trường đo;
tải 100/s làm p95 commit-outbox-to-ACK lên khoảng 11 giây. Phép đo này cô lập khâu dispatch,
không thay thế benchmark end-to-end checkout/Order/Payment tới `PAYMENT_READY`.

[So sánh sau tối ưu tám worker và batch ACK](./order-dispatcher-parallel-benchmark-2026-10-16.md)
chạy lại implementation cũ cùng phiên đo: median **54,47 → 177,67 start/s** (**3,26 lần**),
ACK transaction/start giảm **82,6%**; tải 100/s có p95 dispatch **11,94 s → 96 ms**.
Khi đó message vẫn xử lý tuần tự, nên mixed 50/50 chỉ tăng **1,59 lần**. Evidence và lệnh chạy lại đi kèm báo cáo.

[Message lanes sau ADR-029](./order-dispatcher-message-lanes-benchmark-2026-10-20.md) (2026-10-20, Order
[ADR-029](../order/decisions/ADR-029-parallel-workflow-messages-per-target-lanes.md)): message `SignalWithStart` dùng chung
8 RPC slot với start, một message đang bay mỗi target, ACK/renew theo lô có fencing. ADR-028 và ADR-029 chạy **xen kẽ từng
cửa sổ trong cùng JVM** (8 cặp) vì môi trường hôm đó có những khoảng RPC Temporal chậm vài giây làm hai lượt riêng
không so sánh được. Mixed 50/50 bão hoà **104 → 250 ACK/s** (median theo cặp 2,47 lần), start-only không đổi (khoảng 222/s),
ACK transaction/thao tác **0,58 → 0,124**; tải mở mixed 160/s: p95 **6–7 s → khoảng 160 ms**, backlog 743–803 → 10–13.
Trần dispatch Order suy ra khoảng **50 → 125 đơn/s** mỗi replica, vẫn là trần thấp nhất đo được trên đường mua hàng
(Inventory SKU nóng sau ADR-034 khoảng 241 đơn/s).

[PDP catalog cache trước/sau](./pdp-catalog-cache-benchmark-2026-10-17.md) (2026-10-17, PDP BFF ADR-011): stack tách biệt có giới hạn
CPU, 10 000 sản phẩm, tải mở phân bố Zipf. Mức đạt SLO **400 → 600 req/s**, request thành công tối đa **495 → 1 102/s**,
SQL tới Product ở 400 req/s giảm **66%**, p95 ở 200 req/s **38,6 → 13,9 ms**; nút thắt mới là CPU của BFF.

[Inventory Reserve trên một SKU nóng: baseline](./inventory-reserve-hot-sku-baseline-2026-10-19.md) (2026-10-19, chưa sửa code): stack tách biệt có giới hạn CPU, lệnh
ReserveOrder theo tải mở. Một SKU nóng đạt SLO tới **250/s** và tối đa khoảng **330 RESERVED/s**; cùng service chia ra 2 000 SKU đạt SLO tới **600/s**. Khi
bão hoà, 22–23 trên 24 connection chờ khoá `stock_position` trong khi CPU còn dư một nửa. Trộn 50/50 ở 600/s làm đơn SKU nguội cũng có p50 3,9 s. Không có
`INVENTORY_BUSY` nào ở mọi bậc, nên alert theo tỉ lệ busy không phát hiện được; [Inventory ADR-032](../inventory/decisions/ADR-032-reserve-saturation-alerts.md) thêm alert latency
Reserve và alert pool. Mức sàn `UPDATE`+`COMMIT` một hàng là khoảng 700–750/s.

[Inventory flash sale trên một SKU: baseline Reserve + Commit](./inventory-flash-sale-baseline-2026-10-19.md) (2026-10-19, chưa sửa code): mỗi đơn khoá hàng nóng hai lần
(Reserve rồi Commit/Release). Với 64 request đồng thời như bulkhead của Order, flash sale đạt SLO tới **100 đơn/s**, trần khoảng **150–167 đơn/s**, và vượt
trần không sụp. Không giới hạn đồng thời thì thông lượng tụt dần (16 đơn/s ở 300 đơn/s đưa vào). Báo cáo này đính chính baseline trên: trần chỉ Reserve là
khoảng 285–290/s, không phải 330/s.

[Khoá `stock_position` sau cùng, trước/sau](./inventory-lock-late-benchmark-2026-10-19.md) (2026-10-19, Inventory ADR-033): cùng kịch bản 64 đồng thời,
baseline chạy lại trong cùng phiên. Flash sale đạt SLO **100 → 150 đơn/s**, trần **147–165 → 192–204 đơn/s**; chỉ Reserve đạt SLO **250 → 300/s**, trần
**≈ 290 → 317/s**. Thấp hơn ước lượng 2,2 lần vì vùng khoá còn dirty mark, kết quả command và COMMIT. Bước 2 (ADR-034, 2026-10-20) đưa
hai câu đó ra khỏi vùng khoá: so với ADR-033 trong cùng phiên, trần flash **≈ 208 → 241 đơn/s**, chỉ Reserve đạt SLO tới **400/s** (trần ≈ 435/s); nút thắt
chuyển sang CPU của PostgreSQL và Inventory.

## Cách chạy

[Rolling dispatcher ADR-030, 21/10](./order-dispatcher-rolling-benchmark-2026-10-21.md) tiếp tục
đo khâu dispatch với cùng 8 RPC slot: fixture ADR-029 trước sửa và production chạy xen kẽ,
healthy và 1% RPC giữ thêm 1/2/3 giây, cùng tải mở và kiểm chứng CSV độc lập. Phép đo này vẫn
cô lập DB → Temporal, không thay thế benchmark checkout tới `PAYMENT_READY`.

```bash
scripts/ci/loadtest.sh                                   # 20 VU, 60 giây, qua gateway (api-gateway:80)
VUS=60 DURATION=45s PDP_URL=http://product-detail-bff:8080 SEARCH_URL=http://search-service:8080 scripts/ci/loadtest.sh   # đo thẳng service
```

`loadtest/k6/storefront-reads.js` chạy trong container k6 gắn vào mạng compose, hoàn toàn chỉ đọc và ẩn danh (không cần tài khoản, không ghi dữ liệu): 60% chi tiết sản phẩm
(`GET /api/v1/storefront/products/{slug}`, BFF ghép Product, Inventory, Review dưới budget từng dependency), 30% tìm kiếm, 10% cây danh mục. Slug được lấy từ Search lúc `setup`. Ngưỡng trong
script là các budget mà thiết kế nêu (p95 < 800 ms, p99 < 1,5 s cho chi tiết và tìm kiếm; không `5xx` nào ngoài `503`), không phải mục tiêu mong muốn.

## Môi trường đo

| | |
|---|---|
| Máy | Windows 11, Docker Desktop (WSL2), 16 CPU, 15 GB cho Docker |
| Stack | Docker Compose, một replica mỗi service, ~28 container trên cùng máy với bộ sinh tải |
| Dữ liệu | Catalog dev nhỏ (vài sản phẩm QA và mẫu), Elasticsearch một node |
| Image | PDP, Product, Search, Review, Inventory build 2026-10-15; Auth, User, Notification cũ hơn code (không nằm trên đường đo) |
| Mạng | k6 trong mạng compose; gateway là Traefik (có rate limit) |

## Kết quả

| Lần chạy | Tải | Chi tiết (ms) p50 / p95 / p99 | Tìm kiếm (ms) p50 / p95 / p99 | Danh mục (ms) p50 / p95 / p99 | Lỗi |
|---|---|---|---|---|---|
| A. Qua gateway | 20 VU × 60 giây, 149 req/s | 21 / 109 / 220 | 12 / 76 / 244 | 7 / 46 / 126 | 19 `503` PDP trên 5 458 (0,34%), không `5xx` khác |
| B. Qua gateway | 60 VU × 45 giây, ~550 req/s đưa vào | — | — | — | 63% `429` từ gateway (~290 req/s), ~227 req/s trả `200`, **0** `5xx` |
| C. Thẳng service | 60 VU × 45 giây, 513 req/s | 11 / 48 / 130 | 6 / 37 / 150 | 4 / 24 / 132 | 1 `503` PDP trên 23 217 |
| D. Máy bận (Kafka + ZooKeeper dùng ~350% CPU) | 2 VU × 15 giây | p99 5,5 s | — | — | 26% `503` PDP (Product vượt budget 400 ms) |

Đọc kết quả:

- **Dưới giới hạn của gateway, không có lỗi do dịch vụ.** Lần C cho thấy PDP và Search chịu ~510 req/s trên máy này với p99 dưới 160 ms; `5xx` bằng 0.
- **Rate limit của gateway là trần của một client.** Lần B: Traefik trả `429` quanh 220–230 req/s mỗi địa chỉ nguồn. Mọi `429` của route chi tiết đều có `Retry-After` (2 394 trên 2 394),
  đúng yêu cầu của [contracts ADR-005](../../contracts/decisions/ADR-005-retry-after-on-throttling-and-unavailable.md). Muốn đo năng lực service thì bỏ qua gateway như lần C.
- **Budget hoạt động như thiết kế.** Lần D: khi máy quá tải, Product trả chậm hơn 400 ms và PDP chuyển sang `503` có kiểm soát (không treo, không lan sang Search); khi Kafka hạ tải, lần chạy kế
  tiếp sạch lỗi. Điều này chứng minh cơ chế, không chứng minh dung lượng.
- **Lần chạy đầu tiên tìm ra một lỗi** (lần A): 19 `503` của PDP không có `Retry-After` (0 trên 19), dù contract khai báo và [ADR-005](../../contracts/decisions/ADR-005-retry-after-on-throttling-and-unavailable.md)
  bắt buộc. PDP chỉ gửi header khi circuit breaker mở. Đã sửa ([PDP ADR-010](../product-detail-bff/decisions/ADR-010-retry-after-on-every-503.md)); image đang chạy chưa có bản sửa nên lần C vẫn còn 1 `503`
  không header.
- **Khởi động nguội nhạy với tải.** Một lần restart Product khi máy bận: warm-up mất 17,5 giây (lần khác 2,7 giây) và một lần trước đó vượt giới hạn 30 giây nên container thoát với mã 1. Giới hạn
  `product.warmup.timeout` cần dư cho máy bận; hiện chỉ ghi nhận, chưa đổi.

## Không chứng minh được

- **Dung lượng production.** Một máy, một replica, bộ sinh tải cùng máy, catalog nhỏ. Các con số là bằng chứng tương đối và phát hiện lỗi, không phải kế hoạch năng lực.
  Riêng Search, catalog nhỏ che mất chi phí tăng theo số Product khớp; đo ở 1k–60k Product nằm trong [search-scale-benchmark.md](./search-scale-benchmark.md).
- **Đường ghi từ bài k6 đọc.** Bài k6 ở trên không đo Checkout/Order/Payment; [baseline Node Checkout → PAID](checkout-payment-baseline-2026-10-24.md) là bài riêng với provider simulator và chưa chứng nhận production. Riêng Inventory Reserve đã đo cô lập
  (gọi thẳng như Order, không có Temporal phía trước) trong [baseline SKU nóng](./inventory-reserve-hot-sku-baseline-2026-10-19.md).
- **Chaos trên stack đang chạy** (dừng container, ngắt mạng). Stack local dùng chung với người đang phát triển nên không thực hiện; thay bằng fault injection ở mức socket trong test (dưới đây).
- **Overhead của mesh** (HBONE, waypoint): chưa có cluster ([mesh runtime contract §10](../mesh/runtime-contract.md)).

## Fault injection ở mức socket

`FaultServer` (test của Order và Search) là server loopback biết làm hỏng đúng những cách provider thật hỏng: không trả lời, reset kết nối, gửi byte không phải HTTP, cắt body giữa chừng, nhỏ giọt body, trả `503`/`429`.

| Client | Test | Kết quả |
|---|---|---|
| Order `HttpRemote` (Inventory, Promotion, Payment) | `HttpRemoteFaultInjectionTest`, 13 test | Mọi lỗi là `UNKNOWN`, trong vòng `read-timeout`; bulkhead nhả permit và hồi phục ngay; **tìm ra lỗi** 2xx với body cụt/hỏng bị coi là `ACCEPTED` với `body == null` rồi gây NPE trong saga ([Order ADR-025](../order/decisions/ADR-025-unreadable-success-body-is-unknown.md)) |
| Search `SnapshotExportClient` (Product, Inventory, Review) | `SnapshotExportClientFaultInjectionTest`, 10 test | Mọi lỗi là exception (không có trang rỗng hay cụt âm thầm) trong vòng timeout quảng bá; metric `search.outbound.http` đếm `io_error` và `server_error`; hồi phục ngay |

Client khác (Checkout, PDP BFF) có test breaker và bulkhead riêng; khi sửa chúng, thêm một `FaultServer` theo cùng mẫu.
