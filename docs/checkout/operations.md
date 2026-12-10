---
doc_id: checkout-operations
service: checkout-service
scope: current
status: implemented
owners:
  - Checkout Service team
evidence:
  - ../../contracts/http/checkout/v1/openapi.yaml
  - ../mesh/runtime-contract.md
  - ../gateway/runtime-contract.md
verified_against_commit: null
---

# Checkout Service — Operations

Mọi giá trị dưới đây là giá trị khởi điểm của
[ADR-014](./decisions/ADR-014-resilience-budget-and-mesh-gateway-split.md); đây là release
gate cần load test xác nhận (giỏ 50 dòng, voucher có rule category) trước khi bật route.

## SLO

| SLI | Mục tiêu | Đo |
|---|---:|---|
| Preview availability | 99,9 % / 30 ngày | Response không phải `5xx`; `4xx` nghiệp vụ tính là thành công |
| Preview latency tại Checkout | p95 ≤ 1 s, p99 ≤ 3 s | Từ lúc nhận request tới khi ghi xong response |
| Submit availability | 99,9 % / 30 ngày | Response không phải `5xx`; `202` tính là thành công |
| Submit latency | p95 ≤ 4 s, p99 ≤ 12 s | Gồm thời gian Order chờ `PAYMENT_READY` |
| Voucher options availability | 99,5 % / 30 ngày | Không phải `5xx` |
| Voucher options latency | p95 ≤ 600 ms | |
| Kết quả chưa rõ | ≤ 0,1 % lần Submit | Submit trả `202 RESULT_UNKNOWN` |
| Đơn trùng | 0 | Hai `order_id` khác nhau cho cùng `checkout_token`; bất kỳ lần nào cũng là sự cố |

Latency kỳ vọng của provider để timeout có ý nghĩa (provider cần xác nhận và ghi vào
operations của mình; hiện là known gap):

| Dependency | p99 kỳ vọng |
|---|---:|
| Cart checkout snapshot | ≤ 100 ms |
| User address snapshot | ≤ 150 ms |
| Product `GetBatchSkus` (≤ 50 SKU) | ≤ 200 ms |
| Inventory allocation preview (≤ 50 dòng) | ≤ 500 ms |
| Promotion calculation | ≤ 300 ms |
| Promotion voucher options | ≤ 500 ms |
| Order submission POST (tới `PAYMENT_READY`) | ≤ 5 s |
| Order submission GET | ≤ 200 ms |

## Health và degradation

- `/health/live`: chỉ process.
- `/health/ready`: Redis trả lời, Lua scripts đã `SCRIPT LOAD`, và cấu hình bắt buộc ở
  [Cấu hình](#cấu-hình) hợp lệ (khoá HMAC/mã hoá, base URL, CDN và placeholder). Không fan-out
  tới downstream; circuit mở không làm mất readiness. Spring Boot chỉ quảng bá trạng thái
  sẵn sàng sau khi warm-up startup bên dưới hoàn tất; orchestrator phải tôn trọng readiness.
  Lỗi downstream sau đó không chạy lại warm-up.

| Điều kiện | Hành vi công khai | Tính vào circuit breaker | Owner xử lý |
|---|---|---|---|
| Cart/User/Product/Inventory timeout, lỗi kết nối, `5xx`, response sai contract | `503 CHECKOUT_UNAVAILABLE` + `Retry-After` | Có | Dependency + Checkout |
| Promotion calculation như trên (khi có voucher) | `503 CHECKOUT_UNAVAILABLE`; không bao giờ "không giảm giá" | Có | Promotion + Checkout |
| Dependency `400`/`401`/`403` | `503 CHECKOUT_UNAVAILABLE`; alert cấu hình | Không | Checkout + platform |
| User `429` | `503 CHECKOUT_UNAVAILABLE` | Không | User |
| Circuit mở, bulkhead đầy, deadline còn < 200 ms trước một wave | `503`, không gọi dependency (`circuit_open`/`bulkhead_rejected`/`budget_skipped`) | Không | Checkout |
| Kết quả nghiệp vụ (giỏ rỗng, SKU unavailable, address `404`, `REJECT_ALL`, `eligible=false`) | `422` theo error catalog | Không | — |
| Promotion voucher options lỗi | `503 VOUCHER_OPTIONS_UNAVAILABLE`; Preview/Submit không bị ảnh hưởng | Có (circuit riêng) | Promotion |
| Order POST `503 SUBMISSION_IN_PROGRESS` | `202 PREPARING`, token `RETRYABLE`; recovery cùng token | Có | Order + Checkout |
| Order POST timeout/`503` khác, gồm response capacity `ORDER_UNAVAILABLE` | `202 RESULT_UNKNOWN`, recovery cùng token | Có | Order + Checkout |
| Order POST `400`/`401`/`403` | `503`, token `RETRYABLE`; alert cấu hình | Không | Checkout + platform |
| Order POST `409`/`422` ngoài catalog | `409 SUBMISSION_REJECTED`; alert `contract_violation` | Không | Checkout + Order |
| Redis lỗi/timeout | `503 CHECKOUT_UNAVAILABLE`; readiness `false` nếu kéo dài | — | Checkout + platform |
| Client hủy request | Preview/voucher options: hủy mọi lời gọi. Submit sau claim: chạy tiếp, ghi kết quả | Không | — |

Response sai contract gồm body không parse được, vi phạm schema, hoặc vi phạm ràng buộc mà
Checkout kiểm tra ([interfaces.md](./interfaces.md#mapping-cart--product--báo-giá)): plan
Inventory không phủ đúng dòng, Promotion `subtotal` khác `total_amount`, `product_id` không
phải UUID.

## Resilience

| Dependency | Timeout Checkout | Retry Checkout | Timeout mesh | Retry mesh | Bulkhead khởi điểm |
|---|---:|---:|---:|---|---:|
| Cart | `min(500 ms, còn lại − 100 ms)` | 0 | 1 s | 2 lần, lỗi kết nối | 10 |
| User | `min(500 ms, còn lại − 100 ms)` | 0 | 2 s | 2 lần, lỗi kết nối | 10 |
| Product gRPC | `min(1 000 ms, còn lại − 100 ms)` | 0 | 2 s | 2 lần, lỗi kết nối/`unavailable` | 10 |
| Inventory | `min(3 000 ms, còn lại − 100 ms)` | 0 | 4 s | 0 | 20 |
| Promotion calculation | `min(2 000 ms, còn lại − 100 ms)` | 0 | 3 s | 0 | 15 |
| Promotion voucher options | `min(1 000 ms, còn lại − 100 ms)` | 0 | 2 s | 0 | 10 |
| Order POST | `min(13 000 ms, còn lại − 200 ms)` | 0 trong request; recovery dùng cùng payload/key | 15 s | 0 | 50 |
| Order GET | `min(2 000 ms, còn lại − 100 ms)` | 0 | 15 s | 0 | 10 |
| Redis | 200 ms mỗi lệnh/script | 0 | — | — | một kết nối Lettuce multiplex, không pool (không có lời gọi blocking nào cần connection riêng) |

- **Deadline:** Preview 5 000 ms, voucher options 1 500 ms, Submit và status 20 000 ms, tính
  từ lúc Checkout nhận request. Gateway chờ response header tối đa 25 giây cho route business
  nên deadline nội bộ luôn nhỏ hơn Gateway ít nhất một giây.
- **Retry:** ứng dụng không retry trong request. Retry duy nhất là retry lỗi kết nối của
  mesh (Cart, User, Product) và luồng recovery của Submit.
- **Circuit breaker** riêng cho từng dependency mỗi pod: cửa sổ 10 giây, tối thiểu 20 lời
  gọi, mở khi tỷ lệ lỗi hoặc lời gọi chậm ≥ 50 % (chậm = vượt 80 % timeout Checkout), mở 10
  giây, half-open 5 lời gọi. `4xx` nghiệp vụ và `400`/`401`/`403` không tính.
- **Bulkhead** là semaphore không hàng chờ, cỡ `max(10, ceil(RPS mỗi pod × p99 kỳ vọng × 2))`;
  bảng tính cho Preview 20 RPS, Submit 5 RPS, voucher options 10 RPS, status 10 RPS mỗi pod.
  Connection pool không nhỏ hơn bulkhead.
- **Shutdown:** readiness `false` ngay khi SIGTERM, chờ request đang chạy tối đa 25 giây.

Không dùng token, user ID, SKU hay promotion ID làm metric label.

## Metric

Mesh cung cấp golden metric theo cạnh gọi; các metric dưới đây là ngữ nghĩa chỉ Checkout
biết.

| Metric | Label | Ý nghĩa |
|---|---|---|
| `http_server_requests_seconds` | `uri` (template), `method`, `status` | RED theo route |
| `checkout_problems_total` | `operation`, `code` | Mỗi problem trả ra, theo error catalog |
| `checkout_dependency_calls_seconds` (timer) | `dependency`, `outcome` | `outcome` ∈ `success`, `business_reject`, `timeout`, `connect_error`, `5xx`, `4xx`, `contract_violation`, `circuit_open`, `bulkhead_rejected`, `budget_skipped`; lời gọi không phát đi ghi 0 giây |
| `checkout_preview_cas_total` | `result` | `created`, `superseded_previous`, `active_changed`, `in_flight_blocked`, `idempotent_replay`, `idempotency_mismatch` |
| `checkout_state_transitions_total` | `from`, `to` | Chuyển state |
| `checkout_recovery_total` | `outcome` | `resolved_success`, `resolved_conflict`, `resolved_failed`, `still_preparing`, `reposted`, `not_accepted`, `unknown` |
| `checkout_voucher_options_dropped_total` | `reason` | Item Promotion bị bỏ: `source` (UNKNOWN), `distribution_mode` (tổ hợp không map được) hoặc `discount_type` (loại discount chưa biết) |
| `checkout_promotion_budget_guard_total` | `value` | Phân bố `budget_guard` từ Promotion |
| `checkout_cart_lines` (histogram) | — | Số dòng mỗi Preview |
| `checkout_redis_seconds` (timer) | `operation` | Độ trễ lệnh/script Redis |
| `checkout_redis_failures_total` | `operation`, `kind` | Lỗi thao tác Redis, gồm `timeout` và `other`. Đối chiếu với Redis SLOWLOG và độ trễ phía client. |
| `checkout_preview_redis_timing_seconds` | `stage` | Đo chẩn đoán `peek_preview` khi bật cờ. Đọc riêng histogram từ HTTP tới lúc subscribe, từ subscribe tới kết quả hoặc lỗi và hai đoạn phía Lettuce từ write tới phản hồi đầu tiên rồi tới completion. |
| `resilience4j_circuitbreaker_state` | `name` | Trạng thái circuit từng dependency |

## Alert

- Availability hoặc latency vượt SLO (burn rate).
- Bất kỳ `contract_violation` nào, bất kỳ `401`/`403` nào từ dependency, bất kỳ
  `SUBMISSION_REJECTED` nào.
- Tỷ lệ `RESULT_UNKNOWN` > 0,1 % Submit trong 15 phút; `SUBMISSION_NOT_ACCEPTED` tăng.
- Circuit Order mở; circuit dependency khác mở liên tục quá 5 phút.
- Redis lỗi, eviction > 0 hoặc memory > 80 %.
- `bulkhead_rejected` tăng đều mà dependency khoẻ (thiếu capacity).

## Log và span

Log production là JSON (`LogstashEncoder`; profile `dev`/`test` in dạng text). Mỗi dòng có
`@timestamp`, `level`, `service` (`checkout-service`), `message` và `traceId`/`spanId` khi có
span. Dòng truy cập `request completed` (một dòng cho mỗi request `/api/**`) thêm `method`,
`route` (template, không bao giờ là path thật), `status`, `problem_code`, `duration_ms`,
`request_id`, `trace_id`. Gateway và Checkout redact segment `{checkout_token}` trong path;
token chỉ log fingerprint ngắn không đảo ngược. Không log payload Order, địa chỉ, header xác
thực hay secret.

### Span

Spring tạo span server cho mỗi request và span client cho mỗi lời gọi `WebClient`. Checkout
thêm các span con dưới đây (`Spans`, không sinh metric; tên và attribute cố định, giá trị
attribute là tập hữu hạn như nhãn metric):

| Span | Bao quanh | Attribute |
|---|---|---|
| `checkout.preview` | WF-01 Preview: replay/guard, bốn wave, ghi Redis | `problem` |
| `checkout.voucher_options` | WF-08 khay voucher | `problem` |
| `checkout.submit` | WF-02/WF-03 từ tra cứu token tới ghi kết quả, kể cả phần chạy tách khỏi request | `problem`, `cancelled` |
| `checkout.recovery` | WF-04: Order GET rồi resolve hoặc re-POST (từ status hoặc Submit trùng) | `problem`, `cancelled` |
| `checkout.dependency` | Một lời gọi qua `DependencyGuard` (Cart, User, Product gRPC, Inventory, Promotion, Order) | `dependency`, `outcome` (cùng giá trị `outcome` của `checkout_dependency_calls_seconds`) |
| `checkout.redis` | Một lệnh hoặc script Redis | `operation` |

Cây span: server → use case → `checkout.dependency` / `checkout.redis`; span client HTTP nằm
dưới `checkout.dependency` của nó. Lời gọi không phát đi (circuit mở, bulkhead đầy, hết budget)
không có span, chỉ có metric `budget_skipped`/`circuit_open`/`bulkhead_rejected`. Problem
nghiệp vụ (`4xx`) không đánh dấu span lỗi; problem `5xx` và exception thì có. `cancelled=true`
khi client ngắt kết nối giữa chừng (phần việc sau claim vẫn chạy tiếp ngoài span đã đóng).

Hiện chưa có exporter OTLP: span chỉ tồn tại trong process và được tương quan qua `trace_id` của
problem và của log. Xuất trace là việc chung của nền tảng (không service Java nào trong
repository có exporter), không thuộc phạm vi Checkout.

## Cấu hình

Biến môi trường map sang Spring property tương ứng
([ADR-013](./decisions/ADR-013-java-spring-webflux-runtime.md)). Secret lấy từ secret manager,
không commit.

| Variable | Default | Bắt buộc | Ghi chú |
|---|---|---|---|
| `SERVER_PORT` | `8080` | Không | Khớp `servers` của OpenAPI và upstream Gateway |
| `CHECKOUT_REDIS_URL` | none | Có | Redis riêng `noeviction`, ví dụ `redis://checkout-redis:6379/0`; TLS và auth ngoài local |
| `CHECKOUT_TOKEN_HMAC_KEYS`, `CHECKOUT_TOKEN_HMAC_ACTIVE_VERSION` | none | Có | Secret, dạng `v1:<base64>,v2:<base64>` (≥ 32 byte mỗi khoá); giữ version cũ tới khi mọi record dùng nó hết TTL (≥ 24 giờ) |
| `CHECKOUT_ENCRYPTION_KEYS`, `CHECKOUT_ENCRYPTION_ACTIVE_VERSION` | none | Có | Secret, cùng định dạng, đúng 32 byte mỗi khoá (AES-256); envelope encryption; xoay vòng như HMAC |
| (guard secret) | profile khác `dev`/`local`/`test` | — | `StartupSecretGuard` dừng service khi một phiên bản khoá HMAC/AES là khoá dev của docker-compose hoặc có dấu hiệu placeholder (kể cả sau khi giải mã base64) ([mesh ADR-004](../mesh/decisions/ADR-004-secrets-client-ip-network-split-and-internal-signing.md)); docker-compose chạy profile `local` |
| `CHECKOUT_CART_BASE_URL` | none | Có | Ví dụ `http://cart-service:8080` |
| `CHECKOUT_USER_BASE_URL` | none | Có | Cổng internal, ví dụ `http://user-service:8083` |
| `CHECKOUT_PRODUCT_GRPC_TARGET` | none | Có | Ví dụ `product-service:9091` |
| `CHECKOUT_INVENTORY_BASE_URL` | none | Có | Ví dụ `http://inventory-service:8080` |
| `CHECKOUT_PROMOTION_BASE_URL` | none | Có | Ví dụ `http://promotion-service:8085` |
| `CHECKOUT_ORDER_BASE_URL` | none | Có | Ví dụ `http://order-service:8080` |
| `CHECKOUT_PREVIEW_EARLY_INVENTORY` | `false` | Không | Thử chạy allocation preview ngay sau Cart, song song với User và Product. Đo p99 Preview, tỷ lệ lỗi và số lời gọi Inventory trên mỗi quote thành công trước khi bật. |
| `CHECKOUT_PREVIEW_REDIS_TIMING` | `false` | Không | Bật histogram chẩn đoán cho `peek_preview`. Giai đoạn phía Lettuce chỉ đo lệnh EVALSHA có digest trùng script và đã nhận phản hồi. |
| `CHECKOUT_VOUCHER_OPTIONS_ENABLED` | `false` | Không | Bật khi Promotion có `promotion-voucher-options`; tắt thì endpoint trả `503 VOUCHER_OPTIONS_UNAVAILABLE` và không gọi Promotion |
| `CHECKOUT_MEDIA_CDN_BASE_URL` | none | Có | URL tuyệt đối, không có `/` cuối; phải bằng `PDP_MEDIA_CDN_BASE_URL`/`CDN_BASE_URL` của Search |
| `CHECKOUT_MEDIA_PLACEHOLDER_URL` | none | Có | Bằng `PDP_MEDIA_PLACEHOLDER_URL` |
| `CHECKOUT_MEDIA_REQUIRE_HTTPS` | `true` | Không | Chỉ local đặt `false` |
| `CHECKOUT_QUOTE_TTL` | `20m` | Không | `expires_at` của báo giá |
| `CHECKOUT_SESSION_RETENTION` | `30m` | Không | TTL session trước submit và recovery sau claim |
| `CHECKOUT_PREVIEW_IDEMPOTENCY_TTL` | `5m` | Không | |
| `CHECKOUT_SUBMIT_OWNER_TIMEOUT` | `30s` | Không | Phải lớn hơn deadline Submit |
| `CHECKOUT_SUBMIT_RETRY_WINDOW` | `2m` | Không | Phải lớn hơn timeout mesh Order + 5 giây |
| `CHECKOUT_SUCCESS_RESULT_TTL` | `24h` | Không | |
| Deadline, timeout, circuit breaker, bulkhead | Theo [Resilience](#resilience) | Không | Đổi giá trị production phải cập nhật ADR-014 và giữ quy tắc timeout Checkout < mesh, deadline < Gateway − 1 s |
| `TRACING_SAMPLING_PROBABILITY` | `0.1` | Không | Xác suất lấy mẫu trace (`management.tracing.sampling.probability`); compose local đặt `1.0`. Chưa có biến cho exporter vì chưa có exporter |

Thiếu cấu hình bắt buộc thì service không khởi động (validate lúc start) thay vì chạy với URL hỏng.
Các bất biến timeout (Checkout < mesh, deadline < Gateway − 1 giây, owner timeout > deadline
Submit, cửa sổ retry > 20 giây) cũng được kiểm lúc khởi động. Prometheus ở `/actuator/prometheus`;
probe ở `/health/live` và `/health/ready`.

## Runbook

### Startup và điều tra timeout client

- `CHECKOUT_CLIENT_WARMUP_TIMEOUT` mặc định `30s`, `CHECKOUT_CLIENT_WARMUP_ROUNDS` mặc định `3`
  (hợp lệ 1–10). Một `ApplicationRunner` khởi tạo Reactor Netty và thực hiện GET chỉ đọc
  Cart/User bằng UUID zero cùng `GetBatchSkus` UUID zero, trên chính pool/channel dùng bởi
  request thật. GET Cart/User chấp nhận 200/404 và gRPC phải trả batch hợp lệ. Promotion phải
  trả 200 ở readiness; khi voucher options bật, warm-up gọi chính `PromotionClient.options()`
  bằng UUID/context kỹ thuật mới để làm nóng request encoder, response tree và contract decoder.
  POST này chỉ là truy vấn voucher; lazy expiry cho UUID không có ví cập nhật 0 dòng. Không tạo
  cart, quote, ví, claim, reservation, promotion hay order.
- Mỗi read tối đa 5 giây, connect HTTP startup tối đa 1 giây, retry backoff
  100–500 ms trong budget startup (không còn trần hai lần retry); tổng bị chặn bởi timeout startup. Đây là retry riêng lúc startup,
  không đi qua circuit/bulkhead business và không thay đổi deadline hay retry của request.
  Thất bại làm startup thất bại; orchestrator phải chờ readiness và retry rollout theo backoff.
  Local Compose chờ Cart/User/Product healthy. Sau startup, readiness vẫn chỉ kiểm tra local/Redis.
- Một runner Redis riêng `CHECKOUT_REDIS_WARMUP_TIMEOUT=30s`, `CHECKOUT_REDIS_WARMUP_ROUNDS=3`
  nạp các script rồi chạy thật `peek_preview` qua `EVALSHA`/MULTI decoder ba lần, trên namespace
  `checkout:warmup:{UUID}:*` không tồn tại, không tạo key. Startup retry read/load trong budget;
  nếu không hoàn tất thì app không nhận traffic. `SCRIPT LOAD`/`SCRIPT EXISTS` không thay cho
  bước này. `checkout_redis_startup_warmup_seconds{outcome}` ghi thời gian/kết quả startup.
  Timeout Redis nghiệp vụ vẫn 200 ms; deadline Preview/voucher và circuit/bulkhead không đổi.
- Probe đi qua chính WebClient/byte-array codec và observation của request thật; các reader
  Jackson Cart/User được resolve lúc tạo client. Không chỉ gọi low-level `HttpClient.warmup()`:
  hàm này chưa khởi tạo đầy đủ WebClient pipeline và chưa tạo kết nối tới provider.
- `checkout_client_startup_warmup_seconds{outcome}` đo startup. HTTP transport xuất
  `reactor_netty_http_client_*` cho DNS, connect, response và `reactor_netty_connection_provider_*`
  cho pool/pending acquire. URI label chỉ là tên dependency; `checkout_client_decode_seconds{type}`
  đo Jackson parse riêng. Không dùng ID/token/slug làm metric label.
- Log `dependency call failed` có dependency, outcome, duration_ms, budget_ms, request_id,
  trace_id. Log `Product RPC completed` có grpc_status, duration_ms và headers_ms; `-1` nghĩa là
  chưa nhận headers. Đối chiếu với log `Product RPC handled` và metric
  `product_grpc_server_handling_seconds` phía Product bằng request_id. Thời gian tới headers
  gồm cả kết nối/hàng chờ/mạng/server, không được diễn giải là riêng DNS hoặc DB.
- Nếu sau idle vẫn timeout: giữ trace/log cả hai phía, kiểm tra DNS/connect/pool, GC/CPU và
  provider handling trước khi đổi budget. Warm-up giảm chi phí khởi tạo; không chứng minh mọi
  timeout trước đây là cold start và không bảo đảm kết nối tồn tại qua mọi khoảng idle.
- Regression phải có request đầu tiên không pre-warm từ fixture, empty/valid Preview, địa chỉ
  đổi, thiếu tồn, CART_CHANGED và token superseded; outage thật vẫn fail closed.

**`CHECKOUT_UNAVAILABLE` tăng:** xem `checkout_dependency_calls_seconds` theo `dependency`,
`outcome` và circuit state để biết dependency nào; chuyển on-call owner. Không bật degraded
mode (không tồn tại), không tắt circuit breaker để ép gọi.

**`401`/`403` từ dependency:** `403` `text/plain` là waypoint mesh chặn principal
`checkout-service`; `401`/`403` problem+json là provider từ chối `X-Service-Identity`. Kiểm
tra `AuthorizationPolicy` và allowlist của provider.

**`RESULT_UNKNOWN` tăng:** kiểm tra latency/`503` của Order và thời gian Order chờ
`PAYMENT_READY`. Không yêu cầu người dùng đặt lại; status endpoint tự phân giải. Nếu Order
GET cũng lỗi, chờ Order phục hồi.

**Nghi ngờ đơn trùng:** truy Order theo `checkout_token`; một token chỉ có một workflow
`order-checkout-{checkout_token}`. Hai token cho cùng giỏ trong vài phút là hai lần đặt hàng
hợp lệ, không phải lỗi idempotency.

**Mất Redis:** Preview/Submit trả `503`. Với submission đã claim trước sự cố, tra Order theo
token để xác nhận kết quả và hỗ trợ người dùng thủ công.

**Voucher options lỗi:** chỉ ảnh hưởng khay voucher; đặt hàng vẫn chạy. Kiểm tra Promotion và
cờ `CHECKOUT_VOUCHER_OPTIONS_ENABLED`.

### Rollout

1. Promotion triển khai `promotion-voucher-options` (đã có; ở môi trường mà Promotion chưa có thì giữ cờ tắt).
2. Deploy Checkout tối thiểu hai replica; readiness đạt.
3. Contract test và smoke test nội bộ với Cart, User, Product, Inventory, Promotion, Order.
4. Load test đạt SLO ở trên.
5. Bật route Gateway theo canary; theo dõi problem code, `RESULT_UNKNOWN`, recovery.
6. Bật `CHECKOUT_VOUCHER_OPTIONS_ENABLED` khi Promotion sẵn sàng.

Rollback route trước nhưng giữ service chạy tối thiểu 30 phút để các token đã phát hành vẫn
truy vấn được status.
