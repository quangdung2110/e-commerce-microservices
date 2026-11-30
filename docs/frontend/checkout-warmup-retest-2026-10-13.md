# Warm-up Checkout/Promotion và đo lại cold/idle — 13/10/2026

Đã bổ sung warm-up cho đường Redis Lua của Preview và đường voucher options ở cả Promotion lẫn
Checkout. Giữ nguyên Redis 200 ms, Promotion options 1.000 ms, deadline voucher route 1.500 ms và
Preview 5.000 ms. Hai image cuối đã chạy ở local; không sửa timeout/bulkhead/circuit nghiệp vụ.

**Không tái hiện hai lỗi P1 trong các mẫu đo cuối.** Sau idle vẫn có độ trễ đáng kể: voucher đầu
tốn 1,36 giây toàn request, gần deadline route 1,5 giây. Kết quả xác nhận warm-up bao phủ thêm
cold path và hoạt động trong budget; chưa chứng minh mọi timeout trước đây chỉ do warm-up,
hoặc bảo đảm SLO dưới tải/idle lâu hơn.

## 1. Thay đổi

- Checkout `SessionStore.warmupReadPath()` chạy thật `peek_preview` qua Spring reactive script
  executor, Lettuce EVALSHA và MULTI decoder dùng chung với request. Ba lượt trên namespace
  `checkout:warmup:{UUID}:*` không tồn tại; không tạo key/customer workflow. `CheckoutConfig`
  chuyển từ SCRIPT LOAD bất đồng bộ sau ready sang runner load + execute trước nhận traffic.
- Redis startup read/load retry backoff 100–500 ms trong budget startup 30s. Không thêm retry
  cho request nghiệp vụ. Lỗi hoặc hết startup budget khiến readiness đóng/startup thất bại.
- Promotion `DiscoveryService.warmupOptions()` dùng query wallet/public, snapshot version/
  pipeline/projection, AST, budget reads, ranking và display DTO của options; bỏ lazy-expiry
  mutation ở lượt service trực tiếp. Candidate ID -1 chỉ trong bộ nhớ giúp catalog rỗng vẫn
  khởi tạo evaluator/DTO/cache read path.
- `VoucherReadWarmup` còn gọi HTTP loopback đúng options endpoint để khởi tạo servlet,
  controller, validation và JSON converter. UUID kỹ thuật mới không có ví; lazy-expiry SQL của
  lượt HTTP cập nhật 0 dòng. Không tạo ví/claim/reservation/receipt/outbox hay sửa budget.
  Cache-aside có thể ghi snapshot cache bình thường. Budget startup 30s, ba rounds.
- Checkout gọi chính `PromotionClient.options()` trong startup khi feature flag bật: encoder,
  outbound pool, response tree và contract decoder đều đi qua đường thật. Chờ Promotion ready
  trong budget startup hiện có; read probes không còn dừng sau hai retry. Runtime guard không đổi.
- Promotion readiness gồm `readinessState`, `promotionRuntime`, `voucherReadWarmup`; liveness
  vẫn là process. Có metric startup riêng cho Redis và voucher, không dùng customer IDs làm tag.

Source chính: [CheckoutConfig](../../java/services/checkout-service/src/main/java/com/ecommerce/checkout/config/CheckoutConfig.java),
[SessionStore](../../java/services/checkout-service/src/main/java/com/ecommerce/checkout/store/SessionStore.java),
[PromotionClient](../../java/services/checkout-service/src/main/java/com/ecommerce/checkout/client/PromotionClient.java),
[ClientTransports](../../java/services/checkout-service/src/main/java/com/ecommerce/checkout/client/ClientTransports.java),
[DiscoveryService](../../java/services/promotion-service/src/main/java/com/platform/promotionservice/service/DiscoveryService.java),
[VoucherReadWarmup](../../java/services/promotion-service/src/main/java/com/platform/promotionservice/config/VoucherReadWarmup.java).
Runbook [Checkout](../checkout/operations.md), [Promotion](../promotion/operations.md) đã cập nhật.

## 2. Đo qua route/Guard/pool thật của Checkout

`LivePromotionIdleTest` opt-in: Checkout chạy source production, Redis Testcontainers thật và
Promotion image thật trên network local. Cart/User/Product/Inventory là fixture test để có quote
hợp lệ mà không cần thêm tồn kho hoặc tạo Order. Timeout hai đường P1 bằng production.
Không có fixture Preview pre-warm; startup runners là phần chuẩn bị duy nhất trước lượt đầu.

| Đo, đơn vị ms | Lượt đầu | Lượt đầu sau idle 15 phút | Budget giữ nguyên |
|---|---:|---:|---:|
| Redis `peek_preview`, vòng đời command ở Checkout | 4,594 | 78,833 | 200 |
| Promotion options, thời gian trong DependencyGuard gồm HTTP/decode | 60,466 | 492,917 | 1.000 |
| Preview hợp lệ, tổng phía test client | 710,836 | 760,826 | route 5.000 |
| Voucher route, tổng phía test client | 544,350 | 1.361,974 | route 1.500 |

Mỗi phase có sáu Preview và sáu voucher request; tất cả 24 request trả 200. Sau idle, options
được gọi **trước Preview** để đo đúng pool Promotion chưa được request khác làm nóng.
Idle từ 12:37:41 tới khoảng 12:52:41 UTC+7, không có business keep-alive. Các lượt tiếp theo
sau idle: Redis khoảng 2,9–4,0 ms; guard options khoảng 40,2–90,9 ms.
Test hoàn tất, xác minh **0 Order POST**. Không Submit/payment.

[Raw phase/timing](./checkout-warmup-evidence-2026-10-13/live-checkout-idle-probes.jsonl),
[summary](./checkout-warmup-evidence-2026-10-13/live-measurement-summary.json),
[test log](./checkout-warmup-evidence-2026-10-13/live-checkout-idle-test.log).

## 3. Đo bổ sung trên đúng image local

Hai container riêng dùng đúng image cuối, `traefik.enable=false`, chỉ cổng nội bộ. Promotion đo
tắt worker/consumer; dependencies và cache/DB thật vẫn dùng chung local. UUID kỹ thuật không
có account/cart/wallet. Preview trả 422 CART_EMPTY đúng kỳ vọng; options provider trả 200,
có client abort 1.000 ms. Không tạo quote hoặc thay đổi stock ở probe này.

- Redis lượt đầu 2,589 ms; sau hơn **25 phút idle** 17,913 ms, sáu lượt sau idle đều đạt.
- Options provider lượt đầu 36,030 ms server / 41,641 ms client, hai item. Các lượt provider
  ở file `isolated-idle.jsonl` là **follow-up** sau test qua Guard đã gọi lại provider; không dùng
  chúng làm kết quả first-after-15-minute-idle của Promotion.
- Counter Lua giữ 6 từ lượt đầu 12:30 tới trước lượt lại 12:55. Provider counter giữ 21 trong
  cửa sổ idle của test qua Checkout; sau sáu options idle tăng đúng thành 27. Mỗi delta probe
  image chứa đúng một request. Health/metrics không làm tăng hai business counter này.

[First](./checkout-warmup-evidence-2026-10-13/isolated-first.jsonl),
[idle/follow-up](./checkout-warmup-evidence-2026-10-13/isolated-idle.jsonl),
[baseline](./checkout-warmup-evidence-2026-10-13/idle-baseline-after-live-first.jsonl),
[counter gần cuối idle](./checkout-warmup-evidence-2026-10-13/idle-counter-check-4.jsonl),
[timeout đọc từ JAR](./checkout-warmup-evidence-2026-10-13/runtime-timeout-proof.txt).

## 4. Regression và các vấn đề đã sửa trong quá trình làm

- **153 test Checkout**, **25 test Promotion**, **1 diagnostic live/idle**: đạt, tổng 179.
  Bao gồm Lua state machine, first valid Preview, options flag bật/tắt, timeout/outage recovery,
  AST/cache batching, discovery/HTTP contract, readiness và bounded startup failure.
- Test HTTP startup audit chụp toàn bộ wallet/claim/receipt/outbox/budget trước runner và so với
  sau warm-up; không thay đổi. Catalog rỗng vẫn parse AST/serialize DTO, không ghi promotion -1.
- Cold handshake Redis trên JVM test từng vượt 200 ms lúc startup: thêm retry chỉ trong budget
  startup, rồi toàn suite đạt. Đây là sự cố startup test quan sát được, không phải chứng minh
  handshake là nguyên nhân của request Preview P1 gốc.
- Warm options khi feature flag tắt khiến startup của test flag-disabled thất bại: đã đặt warm
  options dưới feature flag; regression bật/tắt đạt.
- Bản giữa chỉ warm service đo options đầu gần 935 ms phía client; đã bổ sung đường HTTP thật
  và decoder ở Checkout. Dữ liệu/campaign và tải local thay đổi trong khi đo, nên không dùng
  các số giữa đó để suy ra mức tăng tốc thống kê hay chia nguyên nhân chính xác.
- Một unit test startup failure có budget 2s bị khởi tạo cold JVM chiếm hết trước expected error;
  test dùng budget startup 30s và đạt lại. Test hung-startup vẫn kiểm deadline 200 ms riêng.
- Harness ban đầu dùng sai field address và metrics endpoint; đã sửa, giữ log riêng. SKU QA
  báo INSUFFICIENT_STOCK là business reject đúng; không sửa kho. Giỏ QA có phiên khác sử dụng:
  guard không xóa cả giỏ; đã dọn đúng phần thêm của lượt này.
- Lượt idle đầu trên container `compose run` bị traffic Gateway xen vào do kế thừa label
  Traefik. Số liệu đó đã loại bỏ, giữ log và thay bằng container label false; counter chứng minh
  cửa sổ cuối không có request xen vào. Request/Submit của phiên khác trong log loại bỏ không
  phải do warm-up/latency probe gửi.

[Test summaries và evidence](./checkout-warmup-evidence-2026-10-13/README.md).

## 5. Kết luận và giới hạn

Warm-up mới thực thi đúng các đường đã xác định còn lạnh; runtime chính đã rollout và health
đạt. Hai P1 không tái hiện ở các mẫu cold/idle giữ nguyên timeout. Tuy nhiên first-after-idle
chậm hơn warm calls nhiều và voucher tổng 1,36s gần deadline 1,5s; không kết luận vấn đề độ ổn
định đã được giải quyết trong mọi điều kiện. Chưa có load test/p95/p99 hoặc JFR của đoạn idle
mới để phân biệt wake-up/reconnect/scheduling/GC và phần xử lý local.

Các phép đo kiểm hai đường P1, không thay cho toàn bộ luồng thương mại trên UI. Test caller
có fixture cho bốn dependency ngoài phạm vi; probe image dùng giỏ rỗng/context kỹ thuật.
Không tăng timeout, không thêm business retry hay keep-alive định kỳ. Các instance đo tạm đã
dừng/dọn sau khi thu evidence; dữ liệu runtime chính được giữ.
