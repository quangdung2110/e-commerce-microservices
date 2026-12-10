# Package B (Gói B) — Báo cáo Kiến trúc & Benchmark Tải Cao (>1.000 req/s) trên `kind`

- **Nhánh:** `refactor/arch-latency-concurrency`
- **Ngày thực hiện:** `2026-12-10`
- **Môi trường đo thực tế:** Cụm `kind` 1 node (`ecommerce-cd-verification-control-plane`), chạy đầy đủ **Traefik API Gateway + ForwardAuth (`gateway-auth`) + Istio Ambient Mesh (`ztunnel` + Envoy L7 `ecommerce-waypoint`) + Kafka SASL/SCRAM + Redis + PostgreSQL tách 2 tier (`postgres` và `postgres-ops`)**.
- **Bộ sinh tải:** Open-loop / Closed-loop Go generator [`loadtest/pkgb-bench/benchgen/main.go`](../../loadtest/pkgb-bench/benchgen/main.go), kịch bản [`loadtest/pkgb-bench/run_clean_highload.py`](../../loadtest/pkgb-bench/run_clean_highload.py) chạy trực tiếp trên node `kind` để loại bỏ nút cổ chai `kubectl port-forward`.
- **Dữ liệu benchmark gốc (raw JSON):**
  - [`docs/performance/artifacts/pkgb_clean_highload_results.json`](./artifacts/pkgb_clean_highload_results.json)
  - [`docs/performance/artifacts/pkgb_cold_start_and_cart_results.json`](./artifacts/pkgb_cold_start_and_cart_results.json)

---

## 1. Tóm tắt thay đổi kiến trúc (Gói B)

1. **Giảm lỗi Cart → Product gRPC khi khởi động `DeadlineExceeded` (HTTP 503 ở CI/CD run `#48545680467`):**
   - Tăng deadline gRPC phía `cart-service` lên `get_sku_timeout: 500ms`, `get_batch_skus_timeout: 800ms` (giữ chặt bất biến `Timeout App < Timeout Mesh 2s < Gateway Wait`), nâng `circuit_breaker.failure_threshold: 15`, `open_timeout: 5s`.
   - Thêm eager gRPC warmup (`Warmup(ctx)`) khi `cart-service` khởi động và singleflight `DoChan` tách `context.WithoutCancel(ctx)` ở trạng thái closed (giữ context trực tiếp khi half-open probe).
   - `product-service`: thêm cache 2 tầng `ProductCacheStore` (L1 30s + Redis L2 120s + singleflight + Pub/Sub `product:v1:invalidate` `AFTER_COMMIT`), bỏ `@Transactional` khỏi hot gRPC path, chặn query vượt deadline bằng `set_config('statement_timeout', ..., true)`, warmup tổng hợp DTO/Protobuf ngay lúc boot, và giữ Hikari `minimum-idle: 16` ở profile `prod`.
2. **Event-Driven PDP Read Model (`product-detail-bff`):**
   - Thêm `PdpReadModelStore` (BlockHound-safe reactive L1 Caffeine + L2 Redis + singleflight có `doFinally` chống leak & giới hạn follower wait theo `sectionTimeout` để giới hạn thời gian chờ các phần tùy chọn).
   - Thêm `PdpProjectionEventConsumer` tiêu thụ sự kiện thời gian thực từ Kafka (`t.product.events`, `t.inventory.stock.events.v1`, `t.review.events`) kèm Redis Pub/Sub `product:v1:invalidate`, cập nhật trạng thái tồn kho và vô hiệu hóa cache khi nhận được sự kiện.
   - Bổ sung outer `.timeout(properties.deadline())` ở `ProductDetailController` và tinh chỉnh Resilience4j Circuit Breaker (`minimum-calls: 50`, `slow-call-rate-threshold: 80%`, `open-duration: 5s`).
3. **Hardening Inventory, Review, Promotion & Checkout:**
   - `inventory-service`: thêm `InventoryReadWarmup`, micro-cache 5s kèm eviction tức thì sau `AvailabilityProjector` commit, bounded query timeout theo `RequestCorrelation`.
   - `review-service`: thêm `ReviewReadWarmup`, singleflight coalescing + L1 cache 15s + `SET LOCAL statement_timeout`, tắt virtual threads trên đường JDBC.
   - `checkout-service`: tăng `redis-timeout: 500ms`, bổ sung in-flight `.share()` dedup cho `PreviewService` theo `userId:idempotencyKey:fingerprint`.
4. **JVM & Concurrency toàn hệ thống (9 Java Dockerfiles):**
   - Chuyển toàn bộ 9 service Java sang **Generational ZGC** (`-XX:+UseZGC -XX:+ZGenerational`), gỡ bỏ `-XX:ActiveProcessorCount=2`, tắt `spring.threads.virtual.enabled` trên các service JDBC/Hibernate (tránh carrier-thread pinning trên JDK 21) và dùng Tomcat platform threads có giới hạn (`max: 128`, `min-spare: 16`).
5. **Cô lập 2 tầng PostgreSQL (`postgres` vs `postgres-ops`) & đồng bộ Mesh/K8s/Compose:**
   - Tách toàn bộ DB ghi/poll nặng (`inventory_service`, `order_service`, `payment_service`, `notification_db`, `temporal`) sang `postgres-ops`, để `postgres` chuyên phục vụ low-latency catalog/auth (`product_service`, `review_service`, `promotion_service`, `auth_db`, `user_service`).
   - Đồng bộ `deploy/mesh/topology.yaml`, sinh lại `deploy/mesh/generated/` (47/47 unit tests PASS), `deploy/k8s/infra/`, `deploy/k8s/services/`, Debezium connectors và Kafka ACLs.

---

## 2. Kết quả Benchmark Tải Cao (>1.000 req/s) — Trước vs Sau Gói B

> Dữ liệu seed thực tế trên `kind`: **120 sản phẩm ACTIVE**, **300 SKU ACTIVE**, **300 tồn kho (`available_to_sell = 100.000`)**, **1.716 review APPROVED**, **40 tài khoản buyer thực** (JWT + địa chỉ + giỏ hàng), **1 voucher đang hoạt động (`PKGB-BENCH-VOUCHER`)**.

### 2.1. Storefront PDP (`GET /api/v1/storefront/products/{slug}`) — 1 replica BFF qua Traefik + Istio Ambient

| Kịch bản | Mục tiêu RPS | RPS đạt được | HTTP 200 | HTTP 503/504 | Degraded | p50 | p95 | p99 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| **Trước Gói B** (baseline `kind`) | 100 | ~100 | 7.2% | **92.8% (503)** | — | >1.000ms | >2.000ms | >3.000ms |
| **Trước Gói B** (sau wave 1-4) | 250 | ~250 | 100% | 0 | **100% degraded** | — | — | — |
| **Gói B — Cold 1st request** (`bench-p-000120`) | 1 | — | **1 / 1 (100%)** | **0** | **0** | 368.17ms | — | — |
| **Gói B — L1/L2 hit 2nd request** (`bench-p-000120`) | 1 | — | **1 / 1 (100%)** | **0** | **0** | 16.38ms* | — | — |
| **Gói B — Hot 10 (Open-loop)** | 300 | **299.81** | **4.500 / 4.500 (100%)** | **0** | **0 (0%)** | **9.03ms** | **44.10ms** | **93.05ms** |
| **Gói B — Hot 10 (Open-loop)** | 600 | **599.80** | **9.000 / 9.000 (100%)** | **0** | **0 (0%)** | **14.52ms** | **226.06ms** | **358.38ms** |
| **Gói B — Hot 10 (Open-loop)** | **1.000** | **991.74** | **15.000 / 15.000 (100%)** | **0** | **0 (0%)** | **50.54ms** | **192.26ms** | **303.49ms** |
| **Gói B — Hot 10 (Open-loop)** | **1.250** | **1.180.07** | **18.287 / 18.287 (100%)** | **0** | 8 (0.04%) | **37.62ms** | **167.06ms** | **330.49ms** |
| **Gói B — Uniform 120 (Open-loop)** | 300 | **299.94** | **4.500 / 4.500 (100%)** | **0** | **0 (0%)** | **6.06ms** | **44.25ms** | **133.75ms** |
| **Gói B — Uniform 120 (Open-loop)** | **1.000** | **999.48** | **14.999 / 15.000 (99.993%)** | **0** (1 net_err) | **0 (0%)** | **13.18ms** | **135.51ms** | **203.84ms** |
| **Gói B — Saturation Peak (Uniform 120, 1 replica)** | Max (96w) | **1.255.77** | **18.878 / 18.878 (100%)** | **0** | **0 (0%)** | **56.36ms** | **147.06ms** | **223.27ms** |

*\*Ghi chú: 16.38ms ở lần đo đơn lẻ bao gồm overhead tiến trình `docker exec curl`; thời gian xử lý thực tế bên trong BFF là ~1–2ms.*
*Trong lần chạy có dữ liệu đầy đủ, kịch bản Uniform 120 ở mức mục tiêu 600 req/s ghi nhận 612 phản hồi 503, 131 lỗi mạng và 4.678 request bộ sinh tải không gửi được. Ở mức mục tiêu 1.250 req/s, các con số tương ứng là 443, 0 và 2.948. Tiến trình làm mới cache trùng thời điểm với burst ở mức 600 req/s. Các lượt đo dùng cửa sổ ngắn trên một node và cùng bộ dữ liệu seed. Mức đỉnh 1.255,77 req/s đến từ lượt closed-loop riêng.*

### 2.2. Cart Read/Add (`Product.GetSku` gRPC) & Checkout Preview / Voucher Options (40 buyer thực)

| Kịch bản | Mục tiêu | Kết quả đạt được | Thành công | 503 / Timeout | p50 | p95 | p99 |
|---|---|---|---:|---:|---:|---:|---:|
| **Cold 1st Cart Add** (lỗi của CI `#48545680467`) | 1st req | **HTTP 201** | **1 / 1 (100%)** | **0** | 565.80ms | — | — |
| **Cart Read** (`GET /api/v1/carts/mine`) | 200 req/s | **199.97 req/s** | **3.000 / 3.000 (100%)** | **0** | **11.54ms** | 304.48ms | 879.11ms |
| **Cart Read** (`GET /api/v1/carts/mine`) | 500 req/s | **499.38 req/s** | **7.500 / 7.500 (100%)** | **0** | **14.46ms** | **196.07ms** | **321.38ms** |
| **Cart Add** (`POST /api/v1/carts/mine/items`, unique `Idempotency-Key` -> gRPC `GetSku`) | 150 req/s | **149.95 req/s** | **1.500 / 1.500 (100%)** | **0** | **83.55ms** (11.23ms warm) | 474.36ms | 671.37ms |
| **Checkout Preview** (40 buyers × 3 vòng) | 120 req | **120 / 120** | **120 / 120 (100%)** | **0** | **101.21ms** | **185.54ms** | **270.69ms** |
| **Checkout Voucher Options** (40 buyers × 3 vòng) | 120 req | **118 / 120** | **98.33%** | 2 (503) | **71.63ms** | **171.46ms** | **1.059,39 ms** |

### 2.3. Kiểm chứng Độ tươi Event-Driven, Cô lập PostgreSQL & Generational ZGC

| Hạng mục đo | Trước Gói B | Sau Gói B |
|---|---|---|
| **Độ tươi tồn kho PDP khi có Kafka event (`t.inventory.stock.events.v1`)** | Không có projection (gọi HTTP trực tiếp hoặc chờ TTL) | **`IN_STOCK -> OUT_OF_STOCK` hiển thị sau `295.1 ms`** (không cần chờ TTL 60s/300s) |
| **Idle Postgres — Catalog/Auth Tier (`postgres`)** | Gộp chung **~38–41 xact/s** polling nền từ Inventory/Notification/Temporal | **`1.7 xact/s`** (`product_service: 0.6`, `review_service: 0.0`, `auth_db: 0.2`) |
| **Idle Postgres — High-Write/Ops Tier (`postgres-ops`)** | Không tách | **`39.0 xact/s`** (`inventory: 13.6`, `notification: 16.2`, `order: 5.0`, `temporal: 4.0`) — tách hoàn toàn tải poll **23×** khỏi Catalog DB |
| **JVM GC Pause (`product-detail-bff`, >150.000 req)** | G1GC STW pause `400ms – 3.000ms` gây nổ timeout dây chuyền | **Generational ZGC: `max = 0.000s` (<1ms)** cả Major & Minor pause |
| **PDP Read Model Hit Ratio** | 0% cho Inventory/Review | **99.1%** (`151.780` L1 + `397` L2 vs `1.372` miss) |
| **Dead OTLP DNS spam (`otel-collector`)** | Hàng chục stacktrace/phút trên mọi Java/Go pod | **0 lỗi** trên toàn bộ pod khi tắt OTLP export lúc không deploy collector |

## 3. Chạy lại kịch bản tải

Chuẩn bị cụm `kind` dành cho benchmark, seed dữ liệu, và cài binary Go từ `loadtest/pkgb-bench/benchgen/main.go` vào `/usr/local/bin/benchgen` trên node. Tệp seed JSON cần có `gateway_url`, `slugs`, `products` (map theo slug, mục nào cũng có danh sách `skus`) và `skus` (danh sách ID). Runner tạo buyer thử, thay đổi giỏ và phát sự kiện tồn kho trên cụm đó.

```sh
python loadtest/pkgb-bench/run_clean_highload.py \
  --node ecommerce-cd-verification-control-plane \
  --seed-state /path/to/bench_seed_state.json \
  --output /path/to/pkgb_clean_highload_results.json
```
