# Quy ước vận hành của Service Mesh

> **Trạng thái:** triển khai và kiểm chứng local bằng kind theo ADR-005; production vẫn cần kiểm chứng riêng.
> **Nguồn chân lý:** Tài liệu này định nghĩa hành vi bắt buộc của mesh và được ưu tiên hơn
> manifest hoặc kế hoạch khi có mâu thuẫn. Với identity header và route public, nó bổ sung —
> không thay thế — [gateway/runtime-contract.md](../gateway/runtime-contract.md).

## 1. Ranh giới trách nhiệm

Mesh chịu trách nhiệm cấp workload identity, mTLS cho mọi hop nội bộ trong phạm vi, thực thi
phân quyền service-to-service theo principal + path, retry/timeout connect-level trên route đã
khai báo, cân bằng tải L7 và telemetry của các hop đó. Mesh **không** chịu trách nhiệm xác thực
người dùng cuối (thuộc `gateway-auth`), rate limit edge (thuộc Traefik), business retry và
idempotency (thuộc service), authorization nghiệp vụ (thuộc service), truyền trace context trong
ứng dụng (thuộc service) và broker ACL Kafka (thuộc tài liệu từng service).

Ứng dụng **không nhìn thấy identity caller đã xác minh**. Bất kỳ kiểm tra caller nào trong ứng
dụng đều là defense-in-depth; `AuthorizationPolicy` mục 5 là nơi thực thi duy nhất.

## 2. Runtime được hỗ trợ

| Hạng mục | Quy ước |
|---|---|
| Mesh | Istio `1.31.3` ambient mode ([`deploy/mesh/versions.yaml`](../../deploy/mesh/versions.yaml)); pin exact version + digest cho istiod, ztunnel, waypoint image và `istio-cni`; cấm `latest` |
| Kubernetes | Phiên bản trong ma trận tương thích của bản Istio đã pin; CNI của cluster phải được `istio-cni` hỗ trợ ở ambient |
| Cài đặt | Helm chart chính thức (`base`, `istiod`, `cni`, `ztunnel`), values được version hóa; không `istioctl install` thủ công trên production |
| Profile | `ambient`; sidecar injection tắt mặc định (`istio-injection` không gắn cho namespace nào) |
| Edge | Traefik `v3.7.1` là workload trong `edge`; không deploy Istio Ingress Gateway |
| Traffic policy east-west | `VirtualService` + `DestinationRule` (waypoint thực thi); `HTTPRoute` chỉ dùng cho Traefik |
| Telemetry | `Telemetry` API → OpenTelemetry Collector (`observability`); Prometheus scrape endpoint chính xác qua waypoint |
| Local development | Docker Compose **không có mesh**; mọi bảo đảm trong tài liệu này chỉ tồn tại trên cluster |

## 3. Namespace, nhãn và yêu cầu workload

| Namespace | `istio.io/dataplane-mode` | `istio.io/use-waypoint` | mTLS |
|---|---|---|---|
| `edge` | `ambient` | — | STRICT, trừ port public `80`/`443` của Traefik và `3000` của Frontend: PERMISSIVE |
| `ecommerce` | `ambient` | `ecommerce-waypoint` | STRICT |
| `observability` | `ambient` | — | STRICT |
| `data` | `ambient` | — | STRICT |

Yêu cầu bắt buộc cho mọi workload trong `edge` và `ecommerce`:

- Một ServiceAccount riêng, `automountServiceAccountToken: false` trừ khi service cần
  Kubernetes API; tên trùng `id` trong [`services.yaml`](../../contracts/catalog/services.yaml).
- Kubernetes Service khai báo `name` và `appProtocol` cho từng port: `http` cho HTTP/1.1,
  `grpc` cho gRPC (`product-service` port gRPC), `http2` nếu có. Port không khai báo
  `appProtocol` được coi là TCP thuần và không có L7 policy.
- Không `hostNetwork`, không `hostPort`; pod dùng `hostNetwork` không được ztunnel bảo vệ.
- Job/CronJob trong hai namespace này chạy bình thường (không có sidecar cần thoát).
- Readiness/liveness probe của kubelet đi thẳng, không qua mTLS — không cần cấu hình thêm.
- Waypoint `ecommerce-waypoint`: `Gateway` với `gatewayClassName: istio-waypoint`, `istio.io/waypoint-for: all`, ≥2 replica,
  `PodDisruptionBudget minAvailable: 1`, HPA theo CPU, request/limit được load test xác nhận.

## 4. Xác thực transport

`PeerAuthentication` `default` trong `istio-system` đặt `mtls.mode: STRICT` toàn mesh.
`PeerAuthentication` riêng cho workload Traefik đặt `portLevelMtls` `80`/`443` = `PERMISSIVE`
vì LoadBalancer bên ngoài mesh kết nối trực tiếp. Frontend có ngoại lệ tương tự, chỉ port public `3000`.
Không listener nghiệp vụ trong `ecommerce` được PERMISSIVE; "mở tạm PERMISSIVE để debug" là vi phạm contract.

Chứng chỉ workload do istiod cấp, TTL 24 giờ, rotate tự động; alert khi chứng chỉ còn dưới 6 giờ
mà chưa rotate.

## 5. Ma trận phân quyền

Ký hiệu principal: `edge/traefik` = `cluster.local/ns/edge/sa/traefik`;
`ecommerce/<id>` = `cluster.local/ns/ecommerce/sa/<id>`. Mỗi namespace có một policy default-deny
(ALLOW không rule). Policy L7 gắn `targetRefs` tới Service đích và được waypoint thực thi;
policy L4 gắn `selector` và được ztunnel thực thi.

Listener nghiệp vụ trong `ecommerce` chỉ nhận principal của waypoint ở L4. Không có ngoại lệ L4
cho Prometheus: scraper đi qua waypoint và chỉ được `GET` đúng metrics path/cổng HTTP khai báo trong
`topology.yaml`. URI template `{*}` giữ nguyên ranh giới segment của path; không nới rule thành suffix.
Mỗi grant gắn với port của listener đích. Traffic trực tiếp Pod IP vẫn phải qua cùng kiểm soát.

### 5.1 Namespace `edge` (L4, ztunnel)

| Đích | Port | Được phép từ |
|---|---|---|
| Traefik | `80`, `443` | Bất kỳ (PERMISSIVE; bảo vệ bằng LoadBalancer/firewall) |
| `frontend` | `3000` | Bất kỳ (public UI, PERMISSIVE chỉ trên cổng này) |
| Traefik | `8090` metrics | `observability/prometheus` |
| `gateway-auth` | HTTP | `edge/traefik` |
| `gateway-auth` | metrics | `observability/prometheus` |

### 5.2 Namespace `ecommerce` (L7, waypoint)

Route public dùng path theo contract trong `contracts/http/*`; nơi gateway route matrix còn dùng
prefix khác (`/api/users/**`) thì contract được ưu tiên và
gateway matrix phải được đối soát (mục 11). `X` = mọi method của route.

| Đích | Path / operation | Method | Được phép từ | Nguồn |
|---|---|---|---|---|
| `auth-service` | `/api/v1/auth/**` | X | `edge/traefik` | gateway matrix |
| `auth-service` | `/.well-known/**` | GET | `edge/traefik`, `edge/gateway-auth` | gateway matrix; `gateway-verifies-auth-tokens` |
| `auth-service` | `/internal/v1/auth/notification-deliveries/*/content` | POST | `ecommerce/notification-service` | `notification-resolves-auth-delivery-content`; Auth OpenAPI khai báo POST (operation idempotent theo `delivery_id`, không consume OTP/token) |
| `user-service` | `/api/v1/users/**` | X | `edge/traefik` | User OpenAPI v1 |
| `user-service` | `/internal/v1/users/*/addresses/*/checkout-snapshot` | GET | `ecommerce/checkout-service` | `checkout-reads-user-address-snapshot` |
| `cart-service` | `/api/v1/carts/**` | X | `edge/traefik` | Cart OpenAPI v1 |
| `cart-service` | `/internal/v1/carts/*/checkout-snapshot` | GET | `ecommerce/checkout-service` | `checkout-reads-cart-snapshot` |
| `product-service` | `/api/v1/products/**`, `/api/v1/categories/**`, `/api/v1/attributes/**` | X | `edge/traefik` | gateway matrix |
| `product-service` | `/internal/v1/products/export`, `/internal/v1/categories/export` | X | `ecommerce/search-service` | `search-reindexes-product-catalog` |
| `product-service` | `/internal/v1/products/*/snapshot` | GET | `ecommerce/search-service`, `ecommerce/promotion-service` | `search-reindexes-product-catalog`, `promotion-validates-product-snapshot` |
| `product-service` | `/internal/v1/product-details/*` | GET | `ecommerce/product-detail-bff` | `product-detail-bff-queries-product-catalog` |
| `product-service` (port `grpc`) | `/ecommerce.product.v1.ProductService/*` | POST | `ecommerce/cart-service`, `ecommerce/checkout-service` | `cart-and-checkout-query-product-skus` |
| `promotion-service` | `/api/v1/me/**`, `/api/v1/promotion-discovery`, `/api/v1/admin/**` | X | `edge/traefik` | gateway matrix |
| `promotion-service` | `/internal/v1/promotion-discount-calculations` | POST | `ecommerce/checkout-service` | `checkout-calculates-promotions` |
| `promotion-service` | `/internal/v1/promotion-voucher-options` | POST | `ecommerce/checkout-service` | `checkout-lists-voucher-options` |
| `promotion-service` | `/internal/v1/promotion-allocation/{reservations,cancellations,confirmations}` | POST | `ecommerce/order-service` | `order-commands-promotion-allocation` |
| `promotion-service` | `/internal/v1/promotion-allocation/technical-cancellations` | POST | `ecommerce/promotion-legacy-migrator` | `legacy-migrator-technical-cancels-promotion-allocation` |
| `inventory-service` | `/api/v1/admin/inventory/**` | X | `edge/traefik` | `warehouse-admin-operates-inventory` |
| `inventory-service` | `/internal/inventory/v1/allocation-previews` | POST | `ecommerce/checkout-service` | `checkout-previews-inventory-allocation` |
| `inventory-service` | `/internal/inventory/v1/reservations/**`, `/internal/inventory/v1/refund-scopes/**`, `/internal/inventory/v1/commands/*` | X | `ecommerce/order-service` | `order-commands-inventory-workflow` |
| `inventory-service` | `/internal/inventory/v1/sku-availabilities:batch-get` | POST | `ecommerce/product-detail-bff` | `product-detail-bff-queries-inventory-availability` |
| `inventory-service` | `/exports/inventory/v1/**` | X | `ecommerce/search-service` | `search-exports-inventory-availability` |
| `review-service` | `/api/v1/reviews/**`, `/api/v1/admin/reviews/**` | X | `edge/traefik` | gateway matrix |
| `review-service` | `/internal/v1/reviews/products/*/pdp-summary` | GET | `ecommerce/product-detail-bff` | `product-detail-bff-queries-review-summary` |
| `review-service` | `/internal/v1/reviews/rating-aggregate-exports**` | X | `ecommerce/search-service` | `search-reindexes-review-rating-aggregates` |
| `search-service` | `/api/v2/search/**` | X | `edge/traefik` | gateway matrix |
| `product-detail-bff` | `/api/v1/storefront/products/**` | GET | `edge/traefik` | `storefront-queries-product-detail`; gateway matrix |
| `checkout-service` | `/api/v1/checkout/preview`, `/api/v1/checkout/submit` | POST | `edge/traefik` | `gateway-routes-checkout` |
| `checkout-service` | `/api/v1/checkout/submissions/*`, `/api/v1/checkout/previews/*/voucher-options` | GET | `edge/traefik` | `gateway-routes-checkout` |
| `order-service` | `/api/v1/orders/**`, `/api/v1/admin/orders/**`, `/api/v1/order-operations/**`, `/api/v1/admin/order-operations/**`, `/api/v1/payment-support-tickets/**`, `/api/v1/admin/payment-support-tickets/**` | X | `edge/traefik` | Order public OpenAPI v1 |
| `order-service` | `/internal/v1/checkout-order-submissions` | POST | `ecommerce/checkout-service` | `checkout-creates-order` |
| `order-service` | `/internal/v1/checkout-order-submissions/*` | GET | `ecommerce/checkout-service` | `checkout-creates-order` |
| `order-service` | `/internal/v1/orders/*/financial-reconciliation-case` | GET | `ecommerce/finance-ops`, `ecommerce/accounting-ops` | `finance-ops-decides-order-financial-reconciliation` |
| `order-service` | `/internal/v1/orders/*/financial-reconciliation-decisions` | POST | `ecommerce/finance-ops`, `ecommerce/accounting-ops` | `finance-ops-decides-order-financial-reconciliation` |
| `payment-service` | `/v1/payments/webhook/stripe` | POST | `edge/traefik` | gateway public `/api/payments/webhook/stripe` rewrite sang service path này; route public duy nhất của Payment |
| `payment-service` | `/v1/payments/initiate`, `/v1/payments/{transactionId}/cancel`, `/v1/payments/{transactionId}/refund` | POST | `ecommerce/order-service` | `order-initiates-payment`; policy triển khai phải dùng match tương đương nhưng không được bao trùm webhook |
| `auth-service` | `/internal/v1/auth/users/*/notification-contact` | GET | `ecommerce/notification-service` | `notification-resolves-auth-contact` |
| `notification-service` | `/api/v1/notifications/**` | X | `edge/traefik` | `gateway-routes-notification-inbox` |
| `notification-service` | `/internal/v1/notifications/requests/*`, `/internal/v1/notifications/deliveries` | GET | `ecommerce/order-service`, `ecommerce/finance-ops` | `support-queries-notification-status` |
| `notification-service` | `/internal/v1/notifications/ops/**` | X | `ecommerce/notification-ops` | `notification-ops-operates-notification`; không route qua Gateway |
| `payment-service` | `/v1/payments/{transactionId}`, `/v1/payments/{transactionId}/client-data`, `/v1/refunds/{refundTransactionId}` | GET | `ecommerce/order-service` | `order-initiates-payment` |
| `payment-service` | `/internal/v1/payment/**` | X | `ecommerce/finance-ops`, `ecommerce/accounting-ops` | Payment ADR-028; operations allowlist; actor/maker-checker vẫn do ứng dụng kiểm tra |
| `chat-service` | `/ws/**` | GET (Upgrade) | `edge/traefik` | gateway matrix |
| Mọi service | metrics path/cổng HTTP trong `topology.yaml` | GET | `observability/prometheus` | mục 9; qua waypoint, không được gọi nghiệp vụ |
| Mọi service có health check | health path/caller chính xác trong `topology.yaml` | GET | Theo `health_checks` | Health check của Traefik và startup probe Promotion của Checkout; không mở toàn bộ actuator |

Không có rule nào cho `analytics-service` inbound HTTP: service này chỉ nhận Kafka.
`notification-service` nhận HTTP từ Traefik (inbox), từ support workload (status) và từ
`notification-ops` (ops); SES event đi qua SNS → SQS nên không có webhook route. Mọi path
không xuất hiện trong bảng bị từ chối. Khi thêm interaction mới vào
`interactions.yaml`, PR phải kèm dòng mới trong bảng này và policy tương ứng.

Hai provider giả lập local `mailpit` và `localstack` dùng mTLS + policy L4 theo đích/cổng,
chỉ cho `notification-service` tới SMTP `1025` và AWS API giả lập `4566`. Chúng đặt
`istio.io/use-waypoint: none` trên Service/Pod; không được tái sử dụng ngoại lệ này cho service nghiệp vụ.
Nguồn cấu hình: `local_tcp_providers` trong topology. UI Mailpit qua port-forward của operator.

### 5.3 Namespace `observability` (L4, ztunnel)

| Đích | Port | Được phép từ |
|---|---|---|
| OTel Collector | OTLP gRPC/HTTP | `edge/*`, `ecommerce/*`, `istio-system/*` (waypoint/ztunnel) |
| Prometheus, Jaeger, Loki | UI/API | `observability/grafana`; operator qua port-forward, không public |
| Grafana | HTTP | Theo chính sách truy cập nội bộ, ngoài phạm vi mesh |

## 6. Quy ước identity header

| Header | Ai đặt | Mesh bảo đảm | Ứng dụng được phép làm |
|---|---|---|---|
| `X-User-Id`, `X-User-Roles`, `X-User-Session-Id`, `X-Token-Jti` | `gateway-auth` qua Traefik, theo [gateway/runtime-contract.md §6.1](../gateway/runtime-contract.md#61-ánh-xạ-identity-header) | Chỉ `edge/traefik` chạm được route public | Tin trên route public; bỏ qua trên `/internal/**`, `/exports/**` |
| `X-Service-Identity` | Service caller, giá trị = ServiceAccount name của chính nó | **Không** xác minh giá trị; chỉ bảo đảm principal caller được phép chạm path | Log, audit, problem detail, allowlist defense-in-depth; không dùng làm bằng chứng authorization duy nhất |
| `X-Request-Id`, `traceparent`, `tracestate` (gRPC: `x-request-id`, `traceparent`, `tracestate`) | Caller/gateway | Waypoint giữ nguyên và tạo span con | Propagate tiếp; định dạng và quy tắc khi không có request gốc theo [contracts ADR-002](../../contracts/decisions/ADR-002-correlation-and-trace-propagation.md) |

Traefik xoá `X-Service-Identity` do client gửi cùng nhóm `X-User-*`
([gateway/runtime-contract.md §4](../gateway/runtime-contract.md#4-luồng-xử-lý-request)). Service
gọi internal API bắt buộc gửi `X-Service-Identity`; thiếu header là lỗi contract phía caller dù
mesh đã cho phép.

Mọi service kiểm `X-Service-Identity` (gRPC: `x-service-identity`) với allowlist cấu hình được theo nhóm route;
thiếu là `401`/`UNAUTHENTICATED`, không thuộc allowlist là `403`/`PERMISSION_DENIED`
([contracts ADR-004](../../contracts/decisions/ADR-004-service-identity-allowlist.md)). Review không còn dùng bearer token.

## 7. Traffic policy east-west

Mesh-wide `defaultHttpRetryPolicy.attempts: 0` (nếu bản đã pin hỗ trợ; nếu không, mọi
`VirtualService` phải khai báo `attempts` tường minh). Không route nào dựa vào retry mặc định
của Istio.

| Route đích | Retry mesh | Timeout mesh | Ghi chú |
|---|---|---|---|
| `GET /internal/v1/products/*/snapshot`, `GET /internal/v1/product-details/*` | 2 lần, `connect-failure,refused-stream` | 3 giây | Idempotent read. PDP BFF cắt `product-details` ở `min(400 ms, deadline còn lại − 50 ms)` và không retry ở ứng dụng ([Product Detail BFF ADR-004](../product-detail-bff/decisions/ADR-004-resilience-budget-and-mesh-split.md), [ADR-007](../product-detail-bff/decisions/ADR-007-hot-path-clarifications.md)); mesh là giới hạn ngoài |
| gRPC `ProductService/GetSku`, `GetBatchSkus` | 2 lần, `connect-failure,refused-stream,unavailable` | 2 giây | Proto ghi deadline 500 ms / 1 giây; mesh là giới hạn ngoài. Per-try cap 2 giây, dùng chung deadline tổng 2 giây, không chia thành cap 1 giây; không tăng deadline của caller |
| `GET .../checkout-snapshot` (User) | 2 lần, `connect-failure,refused-stream` | 2 giây | Checkout budget 500 ms |
| `GET /internal/v1/carts/*/checkout-snapshot` | 2 lần, `connect-failure,refused-stream` | 1 giây | Pure Cart read; Checkout budget 500 ms |
| `POST /internal/inventory/v1/allocation-previews` | 0 | 4 giây | Advisory nhưng POST; Checkout budget 3 giây |
| `POST /internal/v1/promotion-discount-calculations` | 0 | 3 giây | Pure query nhưng POST; Checkout budget 2 giây |
| `POST /internal/v1/promotion-voucher-options` | 0 | 2 giây | Pure query nhưng POST; Checkout budget 1 giây, lỗi chỉ ảnh hưởng khay voucher ([Checkout ADR-017](../checkout/decisions/ADR-017-voucher-options-read-composition.md)) |
| `POST /internal/v1/promotion-allocation/{reservations,cancellations,confirmations}` | 0 | 10 giây | Order Temporal activity sở hữu retry; Order cắt ở 8 giây ([Order ADR-023](../order/decisions/ADR-023-per-dependency-timeouts-and-inbound-deadline.md)) |
| `POST /internal/v1/promotion-allocation/technical-cancellations` | 0 | 10 giây | Legacy migrator only; proof verification before mutation |
| `POST /internal/inventory/v1/reservations/**`, `/refund-scopes/**` | 0 | 10 giây | Order Temporal activity sở hữu retry; Order cắt ở 8 giây (Order ADR-023) |
| `GET /internal/inventory/v1/commands/*`, `GET .../reservations/*`, `GET .../refund-scopes/*` | 0 | 10 giây | Order query sau kết quả UNKNOWN; không có retry mesh vì Order sở hữu replay. Order cắt ở 8 giây (Order ADR-023) |
| `GET /v1/payments/{transactionId}`, `GET /v1/payments/{transactionId}/client-data`, `GET /v1/refunds/{refundTransactionId}` | 0 | 15 giây | Order đọc `client-data` ngay trong request của Checkout và query sau UNKNOWN; Order cắt ở 10 giây và còn bị kẹp bởi `X-Request-Timeout-Ms` của Checkout (Order ADR-023) |
| `POST /internal/v1/checkout-order-submissions`, `POST /v1/payments/initiate`, `POST /v1/payments/*/cancel`, `POST /v1/payments/*/refund` | 0 | 15 giây | Caller sở hữu retry/recovery bằng stable idempotency key; mesh không retry. Checkout cắt Order POST ở 13 giây (Order chờ `PAYMENT_READY` tối đa 12 giây), GET recovery ở 2 giây, và query Order status sau timeout thay vì nhân ba deadline ([Checkout ADR-014](../checkout/decisions/ADR-014-resilience-budget-and-mesh-gateway-split.md)). Webhook không nằm trong policy này |
| `/internal/v1/reviews/rating-aggregate-exports**`, `/internal/v1/products/export`, `/internal/v1/categories/export`, `/exports/inventory/v1/**` | 0 | 30 giây | Export session/page |
| `/internal/v1/payment/**` | 0 | 30 giây | Finance/Accounting Ops; không retry mutation tự động; maker-checker và idempotency tại ứng dụng |
| `GET /internal/v1/reviews/products/*/pdp-summary`, `POST .../sku-availabilities:batch-get` | 2 lần / 0 | 2 giây | BFF cắt ở `min(300 ms, deadline còn lại − 50 ms)`, không retry ở ứng dụng, có circuit breaker riêng và degrade theo contract ([Product Detail BFF ADR-004](../product-detail-bff/decisions/ADR-004-resilience-budget-and-mesh-split.md)); mesh là giới hạn ngoài |
| `POST /internal/v1/auth/notification-deliveries/*/content` | 2 lần, `connect-failure,refused-stream` | 2 giây | POST nhưng idempotent theo `delivery_id` (Auth OpenAPI ghi rõ retry cùng `delivery_id` trả cùng nội dung); chỉ retry lỗi kết nối, không retry sau khi đã nhận response |
| `GET /internal/v1/auth/users/*/notification-contact` | 2 lần, `connect-failure,refused-stream` | 2 giây | Pure read; Notification cache 15 phút và có bulkhead theo lane |
| `GET /internal/v1/notifications/requests/*`, `GET /internal/v1/notifications/deliveries` | 2 lần, `connect-failure,refused-stream` | 3 giây | Pure read cho support tooling |
| `/internal/v1/notifications/ops/**` | 0 | 10 giây | Caller sở hữu retry bằng `Idempotency-Key`; mesh không retry |
| `GET /internal/v1/checkout-order-submissions/*` | 0 | 15 giây | Checkout đọc lại submission bằng cùng token khi recovery; Checkout cắt ở 2 giây ([Checkout ADR-014](../checkout/decisions/ADR-014-resilience-budget-and-mesh-gateway-split.md)). Caller sở hữu recovery nên mesh không retry. Thêm 2026-10-16 ([mesh ADR-001](decisions/ADR-001-manifests-generated-from-runtime-contract.md)): route đã có ở mục 5.2 nhưng chưa có dòng ở đây |
| `GET/POST /internal/v1/orders/*/financial-reconciliation-case`, `.../financial-reconciliation-decisions` | 0 | 10 giây | Finance Ops và Accounting Ops thao tác bằng `Idempotency-Key`; caller sở hữu retry. Thêm 2026-10-16 như dòng trên |
| Route public từ Traefik | 0 | Không đặt ở mesh | Traefik sở hữu ngân sách timeout và retry edge |

Mọi route trong bảng trên MUST có dòng ở đây trước khi caller được gọi nó, và timeout hiệu dụng của caller
(giá trị nó gửi trong `X-Request-Timeout-Ms` hoặc đặt làm deadline gRPC, [contracts ADR-003](../../contracts/decisions/ADR-003-deadline-propagation.md))
MUST nhỏ hơn timeout mesh của route ít nhất 1 giây. Mesh không đọc header này.

`DestinationRule` per service: `outlierDetection` (5 lỗi 5xx liên tiếp → eject 30 giây, tối đa
50 % endpoint), `connectionPool` giới hạn theo load test, `loadBalancer: LEAST_REQUEST`. Giá trị
là chính sách khởi điểm, phải được load test xác nhận và ghi vào manifest version hóa.

## 8. Egress

Trên kind local, `NetworkPolicy` mặc định chặn egress từ pod trong `ecommerce`, rồi mở DNS,
HBONE và các đích/cổng nội bộ cần thiết. Chỉ pod của waypoint `ecommerce-egress` được mở
TCP/443 tới Internet. Waypoint mặc định từ chối và cấp quyền theo danh tính mTLS trên từng
`ServiceEntry`. Payment được phép tới `api.stripe.com:443` với TLS xuyên suốt tới Stripe.
Notification dùng Mailpit và LocalStack trong cluster. AWS SES/SQS mặc định đóng trên local.
Đích trong `data` dùng Kubernetes Service và ztunnel kiểm tra danh tính ở L4.
`deploy/mesh/topology.yaml` khai báo caller theo ServiceAccount và cổng cho từng đích.
Local mesh stack gắn ServiceAccount riêng cho máy chủ, job bootstrap và exporter. NetworkPolicy
trong mesh mở cổng HBONE 15008 theo đích. Ngoại lệ cho probe của kubelet chỉ dùng địa chỉ SNAT
link-local và cổng probe được khai báo. Các lớp TLS, xác thực và quyền do Redis, Kafka,
PostgreSQL hay Elasticsearch quản lý tiếp tục áp dụng theo cấu hình của từng listener.
`REGISTRY_ONLY` vẫn được cấu hình;
NetworkPolicy chịu trách nhiệm chặn đường ra trực tiếp.

Kindnet dùng hàng đợi nftables có cờ `bypass`. Phạm vi kiểm chứng là pod dùng mạng của cluster
khi bộ thực thi NetworkPolicy hoạt động, kể cả khi waypoint egress dừng.

## 9. Quy ước khả năng quan sát

### Trace

`Telemetry` `default` trong `istio-system`: provider `opentelemetry` trỏ
`otel-collector.observability.svc:4317`, `randomSamplingPercentage` theo môi trường (100 % dev,
production theo quyết định chung với gateway). Envoy dùng W3C `traceparent`; waypoint tiếp tục
context đang có, không tạo trace ID riêng nếu request đã có `traceparent` hợp lệ. Ứng dụng
propagate `traceparent`/`tracestate` sang mọi outbound call và Kafka header; mesh không làm thay.

### Nhật ký

Waypoint access log JSON ra stdout với tối thiểu: `start_time`, `method`, `path`,
`response_code`, `response_flags`, `duration`, `source_principal`, `destination_service`,
`trace_id`, `x_request_id`. Không log Authorization, cookie, body, `X-User-*` giá trị. OTel
Collector thu qua `filelog` receiver và export sang Loki cùng pipeline với Traefik access log.

### Metrics và cảnh báo

Prometheus scrape waypoint và ztunnel qua port `15020` (`/stats/prometheus`) và istiod
(`15014`). Bắt buộc có: `istio_requests_total` theo `destination_service`, `response_code`,
`response_flags`, `source_principal`; `istio_request_duration_milliseconds`; `istio_tcp_*`
từ ztunnel; `pilot_xds_push_errors`, `citadel_server_root_cert_expiry_timestamp`. Alert có
owner/runbook cho: tỉ lệ `403` từ waypoint tăng đột biến (policy sai), `response_flags` `UF`/`UO`
(waypoint không tới được upstream / overflow), waypoint replica < 2, chứng chỉ sắp hết hạn,
istiod push error, ztunnel restart. Cardinality: không thêm label theo `request_id`, path đầy
đủ hay user.

## 10. Bảo mật và tiêu chí xác minh

- Workload trong `edge`, `ecommerce` và `data` dùng ServiceAccount riêng. Chỉ cổng công khai
  của Traefik và Frontend ở mode `PERMISSIVE`.
- NetworkPolicy L3/L4 mặc định chặn ingress `ecommerce` và `data`. Egress từ `ecommerce`
  đến `data` chỉ đi qua HBONE, theo đích quy định cho từng ứng dụng.
- Manifest Istio (Helm values, `PeerAuthentication`, `AuthorizationPolicy`, `VirtualService`,
  `DestinationRule`, `ServiceEntry`, `Telemetry`) version hóa, validate trong CI bằng
  `istioctl analyze` và policy lint.

Release mesh chỉ hoàn thành khi: `istioctl ztunnel-config workload` cho thấy mọi pod `edge`/
`ecommerce`/`observability`/`data` ở mode HBONE; kết nối plaintext từ pod ngoài mesh vào `ecommerce`
bị từ chối; từng dòng mục 5.2 có test dương (principal đúng → `2xx`) và test âm (principal khác
→ `403 RBAC: access denied`); `X-Service-Identity` giả từ principal không được phép vẫn bị `403`;
`X-User-*` gửi từ principal không phải Traefik không tới được route public; gRPC từ Cart phân bố
đều trên ≥2 pod Product; route `attempts: 0` không bị retry khi upstream reset sau khi nhận
request; waypoint mất 1 replica không làm lỗi request; trace từ Traefik → waypoint → service →
waypoint → service liên kết một `trace_id` trên Jaeger; access log waypoint correlate được trên
Loki; và load test ghi nhận p95/p99 thêm do waypoint, CPU/RAM ztunnel và waypoint.

Tầng dữ liệu local cũng phải qua `verify_data_mesh.py` và `verify_data_security.py`.
Các kiểm thử kết nối bằng danh tính hợp lệ qua Service DNS. Với danh tính sai,
caller ngoài mesh hoặc sai quyền theo cổng, kiểm thử cả Service DNS lẫn Pod IP.
TLS và ACL của Checkout Redis, Elasticsearch và Kafka Connect được kiểm riêng.

## 11. Khoảng cách với trạng thái hiện tại

Cân bằng gRPC không còn phụ thuộc hoàn toàn vào waypoint: client round-robin theo DNS và Product đóng kết nối quá tuổi
([contracts ADR-007](../../contracts/decisions/ADR-007-grpc-channel-balancing-and-keepalive.md)). Cổng gRPC của Product vẫn cần
`appProtocol: grpc` (mục 3); ở cụm không có waypoint nó phải là Service headless.

Repository có manifest mesh sinh từ tài liệu này ([`deploy/mesh/`](../../deploy/mesh/README.md), [mesh ADR-001](decisions/ADR-001-manifests-generated-from-runtime-contract.md)):
Namespace, ServiceAccount, `PeerAuthentication`, waypoint, `AuthorizationPolicy` (L4 và L7), `VirtualService`, `DestinationRule`,
`ServiceEntry`, `Telemetry`, `NetworkPolicy` và Helm values Istio 1.31.3. Theo ADR-005, chúng đã được triển khai
trên cluster kind local cùng Deployment/Service thực từ `deploy/k8s`, appProtocol và digest đã được pin.
Kiểm chứng caller/route/port, HTTP/gRPC, header giả, Pod IP, plaintext, metrics và RBAC nằm tại
[`mesh-p1-evidence-2026-11-04`](../security/mesh-p1-evidence-2026-11-04/results.json). Không suy rộng
kết quả này thành toàn bộ tiêu chí mục 10: retry, phân bố gRPC nhiều backend, tracing, rotation và performance
vẫn cần kiểm chứng riêng. Production chưa triển khai/kiểm chứng bởi công việc local này.
docker-compose không có mesh nên `X-Service-Identity` và `X-User-*` vẫn spoof
được trong môi trường local — tài liệu từng service đã ghi nhận điều này và không được coi
Compose là bằng chứng bảo mật. Từ [mesh ADR-002](decisions/ADR-002-local-runtime-exposure-and-broker-auth.md), phạm vi spoof thu về
máy dev và mạng compose: chỉ gateway và frontend nghe trên mọi interface, cổng service/hạ tầng bind `127.0.0.1`; `deploy/k8s`
chỉ có LoadBalancer cho Traefik và frontend, kèm NetworkPolicy L4 dẫn xuất từ mục 5.2 (chỉ có tác dụng với CNI thực thi
NetworkPolicy). Từ [mesh ADR-003](decisions/ADR-003-kafka-sasl-scram-and-acls.md), Kafka xác thực SASL/SCRAM theo principal của
từng client và chỉ chủ sở hữu topic được ghi (ACL), nên một container trong mạng compose không còn giả được event của service khác;
REST của Kafka Connect vẫn không xác thực. Từ [mesh ADR-004](decisions/ADR-004-secrets-client-ip-network-split-and-internal-signing.md),
compose tách network: frontend chỉ thấy gateway (`ecommerce-edge`), Mailpit/LocalStack chỉ thấy Notification, Temporal UI và Grafana
có network riêng; NetworkPolicy của `deploy/k8s` chỉ mở cổng nội bộ của Auth (8081) cho Notification và của User (8083) cho Checkout;
API nội bộ của Auth đòi `X-Service-Signature` (HMAC khoá chung với Notification) như lớp thứ hai khi chưa có mesh. Trong
`ecommerce-network`, header `X-Service-Identity` của các route nội bộ khác vẫn giả được. Gateway route matrix vẫn còn prefix legacy
`/api/users/**` (route `/api/payments/**` ngoài webhook đã bỏ 2026-09-19); Order public routes đã được đối soát theo OpenAPI
v1; Product Detail BFF đã có dòng `/api/v1/storefront/products/**`; Cart đã có dòng `/api/v1/carts/mine`
và `/api/v1/carts/mine/items`. Inventory admin đã có dòng `/api/v1/admin/inventory/**` trong gateway matrix, khớp mục 5.2 ([Inventory ADR-024](../inventory/decisions/ADR-024-admin-surface-and-error-catalog.md)). Review Service
đã chuyển từ static bearer token sang allowlist `X-Service-Identity` ([Review ADR-015](../review/decisions/ADR-015-service-identity-header-replaces-bearer-tokens.md)). Kế hoạch triển khai chuyển các khoảng cách này thành công việc; một
năng lực không được gọi là "hoàn thành" trước khi tiêu chí xác minh của nó đạt.
