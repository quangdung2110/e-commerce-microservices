# E-Commerce Microservices Platform

Dự án cá nhân xây dựng nền tảng thương mại điện tử với frontend **Next.js** và **13 microservice nghiệp vụ** viết bằng **Java 21 / Spring Boot 4** và **Go**. Luồng chính đi từ tìm kiếm, xem sản phẩm và quản lý giỏ hàng đến checkout, đặt hàng, giữ tồn kho, thanh toán và hoàn tiền.

## Kiến trúc

```mermaid
flowchart LR
    Web["Next.js storefront"] --> Gateway["Traefik API Gateway"]
    Gateway --> Auth["Gateway Auth / Auth"]
    Gateway --> Read["Search / Product Detail BFF"]
    Gateway --> Buy["Cart / Checkout / Order"]
    Read --> Catalog["Product / Review"]
    Read --> ES[("Elasticsearch")]
    Buy --> Workflow["Temporal workflows"]
    Workflow --> Stock["Inventory / Payment / Promotion"]
    Writers["Service có transactional outbox"] --> PG[("PostgreSQL")]
    PG --> CDC["Debezium"]
    CDC --> Kafka[("Kafka")]
    Kafka --> ReadModels["Consumer / read model / tác vụ nền"]
```

- **Giao tiếp giữa các service.** HTTP và gRPC phục vụ luồng đồng bộ. Kafka chuyển sự kiện và tách các tác vụ nền. [OpenAPI, Protobuf và hợp đồng sự kiện](contracts/README.md)
- **Checkout và hoàn tiền.** Order điều phối Saga bằng Temporal. Các thao tác idempotent và checkpoint PostgreSQL giúp tiếp tục workflow sau timeout và bảo vệ trạng thái giữ hàng sau khi đã thu tiền. [Order và workflow](docs/order/README.md)
- **Đồng bộ read model.** Search dùng projection cấp sản phẩm trong Elasticsearch. Inventory theo dõi bằng chứng sự kiện outbox đã xuất hiện trên Kafka bằng checkpoint bền vững để hỗ trợ đối soát và replay. [Search](docs/search/README.md) · [Inventory](docs/inventory/README.md)
- **Lưu trữ.** PostgreSQL giữ dữ liệu nghiệp vụ. Redis phục vụ cache, trạng thái ngắn hạn và quota. MinIO lưu media đánh giá trong môi trường local.

## Thành phần

| Thành phần | Runtime | Vai trò |
|---|---|---|
| [Storefront](frontend/README.md) | Next.js / React | Tìm kiếm, xem sản phẩm, giỏ hàng và checkout |
| [API Gateway](docs/gateway/runtime-contract.md) / [Gateway Auth](go/services/gateway-auth/README.md) | Traefik / Go | Định tuyến, xác thực tại edge và rate limiting |
| [Auth](docs/auth/README.md) / [User](docs/user/README.md) | Go | Phiên đăng nhập, token, hồ sơ và địa chỉ người dùng |
| [Cart](docs/cart/README.md) | Go | Giỏ hàng, cập nhật qua WebSocket và dọn giỏ sau thanh toán |
| [Notification](docs/notification/README.md) | Go | Xử lý và gửi thông báo qua worker |
| [Product](docs/product/README.md) / [Product Detail BFF](docs/product-detail-bff/README.md) | Java | Quản lý catalog và tổng hợp dữ liệu trang chi tiết |
| [Search](docs/search/README.md) / [Review](docs/review/README.md) | Java | Duyệt danh mục, tìm kiếm tiếng Việt, xếp hạng và đánh giá |
| [Checkout](docs/checkout/README.md) / [Order](docs/order/README.md) | Java | Chuẩn bị checkout, tiếp nhận đơn và điều phối workflow |
| [Inventory](docs/inventory/README.md) / [Promotion](docs/promotion/README.md) | Java | Giữ và đối soát tồn kho, áp dụng khuyến mãi và voucher |
| [Payment](docs/payment/README.md) | Java | Tích hợp Stripe, xử lý webhook, thanh toán và hoàn tiền |

[Chat](docs/chat/chat_design.md) và [Analytics](docs/analytics/analytics_design.md) có tài liệu thiết kế và nằm ngoài stack chạy hiện tại.

## Chạy local

Cài **Docker** với Linux containers và **Docker Compose** hỗ trợ `--wait`. Chạy từ thư mục gốc của repo. Lần đầu cần tải dependency, build image và chạy các job khởi tạo.

```bash
docker compose up -d --build --wait
docker compose ps
```

| Thành phần | Địa chỉ |
|---|---|
| Storefront | http://localhost:3000 |
| Traefik API Gateway | http://localhost:8088 |
| Grafana | http://localhost:3001 |
| Prometheus / Alertmanager | http://localhost:9090 / http://localhost:9093 |
| Jaeger / Temporal UI | http://localhost:16686 / http://localhost:8233 |

**Payment và Notification** là các profile tùy chọn. Bật cả hai để đưa Payment, Notification, Mailpit và LocalStack vào stack.

```bash
docker compose --profile payment --profile notification up -d --build --wait
```

Để thử thanh toán qua Stripe, sao chép các mục trong [`.env.checkout.example`](.env.checkout.example) vào `.env.local`, điền thông tin Stripe Sandbox theo [hướng dẫn Payment](docs/payment/development.md), rồi chạy lệnh dưới đây. `--env-file` chọn tệp cấu hình thay cho `.env` mặc định.

```bash
docker compose --env-file .env.local --profile payment up -d --build --wait
```

Khi bật cả hai profile, đặt `OBSERVABILITY_OPTIONAL_SERVICES=payment,notification` trong tệp môi trường để Prometheus theo dõi hai service này. Nếu chỉ bật một profile, dùng tên tương ứng.

Các JVM trong Compose được giới hạn 2 CPU mỗi container theo mặc định. Có thể chỉnh `LOCAL_JAVA_CPUS` trong tệp môi trường đang dùng.

## Observability và troubleshooting

| Tín hiệu | Luồng thu thập | Dùng để |
|---|---|---|
| Metrics | Prometheus → Grafana / Alertmanager | Theo dõi lưu lượng, độ trễ API, tỷ lệ lỗi và trạng thái dependency |
| Logs | Log có cấu trúc → Grafana Alloy → Loki | Lọc lỗi theo service, request hoặc trace |
| Traces | OpenTelemetry → Grafana Alloy → Jaeger | Xem thời gian ở từng chặng HTTP/gRPC và khoanh vùng dependency chậm hoặc trả lỗi |

Khi điều tra lỗi, bắt đầu từ khoảng thời gian và service bất thường trên dashboard Grafana. Tìm log tương ứng trong Loki rồi mở trace Jaeger theo trace ID để xem lỗi phát sinh ở chặng nào. Với lỗi khởi động local, dùng `docker compose ps` và `docker compose logs --tail=100 <service>` để kiểm tra healthcheck và log khởi tạo. [Runbook observability](docs/observability/runbook.md) · [Dashboard, datasource và alert rules](infra/observability)

## Bảo mật và triển khai Kubernetes

- **Edge.** Traefik và Gateway Auth xử lý xác thực ở biên. Traefik loại bỏ header danh tính do client gửi trước khi chuyển tiếp request. [Quy ước Gateway](docs/gateway/runtime-contract.md)
- **Service mesh.** Istio ambient trên Kubernetes dùng `PeerAuthentication` ở chế độ `STRICT` để mã hóa và xác thực kết nối nội bộ trong mesh. `AuthorizationPolicy` tại waypoint giới hạn quyền gọi API theo workload identity, HTTP method và path. Các workload dữ liệu tự vận hành trong cụm Kind có allowlist theo ServiceAccount và cổng. [Cấu hình và kiểm chứng mesh](deploy/mesh/README.md)
- **Môi trường triển khai.** Docker Compose chạy local. Kubernetes trên Docker Desktop có bộ Kustomize riêng. Cụm Kind là đường kiểm chứng local cho Istio ambient. Staging và production có luồng GitOps riêng, yêu cầu cấu hình môi trường và kiểm chứng trên cụm đích. [Kubernetes local](deploy/k8s/README.md) · [GitOps](deploy/gitops/README.md)
- **CI/CD.** GitHub Actions chạy kiểm tra contract, test service và kiểm tra manifest mesh, đồng thời build và quét image qua các workflow tương ứng. [Workflows](.github/workflows) · [Thiết kế CI](docs/cicd/phase-1.md) · [Triển khai GitOps](docs/cicd/phase-2.md)

## Kết quả benchmark local

| Kịch bản | Kết quả và điều kiện đo |
|---|---|
| Trang chi tiết sản phẩm | p99 giảm từ **78,1 xuống 19,3 ms** ở **200 request/s** sau khi thêm cache catalog trong tiến trình và gộp các lookup đồng thời. [Báo cáo PDP](docs/performance/pdp-catalog-cache-benchmark-2026-10-17.md) |
| Duyệt danh mục | Throughput tăng từ **6,6 lên 340 request/s** với **60.000 sản phẩm** khi thay gom SKU theo từng truy vấn bằng projection cấp sản phẩm trong Elasticsearch. [Báo cáo Search](docs/performance/search-scale-benchmark.md) |
| Duyệt → chi tiết → bình luận | Đạt SLO ở **1.000 người dùng mô phỏng đồng thời** trong ba lượt k6 gọi trực tiếp API trên Compose, sau khi làm nóng và tắt observability. [Báo cáo CCU](docs/performance/browse-ccu-baseline-2026-10-30.md) |

Các số liệu mô tả từng kịch bản benchmark local. Đọc báo cáo để xem điều kiện tải, dữ liệu, giới hạn tài nguyên và các lần vượt ngưỡng.

## Phát triển và kiểm thử

Build trong container dùng toolchain từ Dockerfile. Khi chạy trực tiếp, dùng **Go 1.26.11**, **Java 21 với Maven**, hoặc **Node.js 24 với npm** tùy thành phần.

Các lệnh dưới đây chạy từ thư mục gốc, mỗi lệnh trong một subshell riêng. Một số bài kiểm thử tích hợp cần Docker đang chạy.

```bash
(cd go/services/cart-service && go test ./...)
(cd java/services/checkout-service && mvn verify)
(cd frontend && npm ci && npm test)
```

Khi thay đổi API hoặc sự kiện, cập nhật hợp đồng tương ứng và chạy [các kiểm tra contract](contracts/tools/README.md). Nếu sửa policy hoặc đầu vào sinh manifest, chạy kiểm tra theo [hướng dẫn mesh](deploy/mesh/README.md) trước khi mở pull request.

## Cấu trúc repo

| Đường dẫn | Nội dung |
|---|---|
| [`frontend/`](frontend) | Storefront Next.js |
| [`go/services/`](go/services) | Service Go và cấu hình Traefik |
| [`java/services/`](java/services) | Service Spring Boot |
| [`contracts/`](contracts) | Danh mục service và tương tác, OpenAPI, Protobuf, AsyncAPI, JSON Schema |
| [`deploy/`](deploy) | Kubernetes, Istio, GitOps và công cụ vận hành |
| [`infra/`](infra) | Cấu hình hạ tầng và observability |
| [`loadtest/`](loadtest) | Kịch bản và fixture benchmark |
| [`scripts/`](scripts) | Kiểm tra, tự động hóa và công cụ vận hành |
| [`docs/`](docs/README.md) | Chỉ mục thiết kế, ADR, runbook và báo cáo |

## Giấy phép

[MIT License](LICENSE).
