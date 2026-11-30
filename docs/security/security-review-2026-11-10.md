# Rà soát bảo mật hệ thống e-commerce — 10/11/2026

## Phạm vi và cách đọc

Rà soát worktree `feat/order-service` tại HEAD `f3565f07`, gồm các thay đổi local đang có. Tôi đối chiếu Traefik, Auth, Order, Inventory, Checkout, Payment, Istio Ambient, các backend dữ liệu và bộ render GitOps. Các cấu hình Compose, kind và GitOps được đánh giá riêng vì chúng áp dụng các lớp bảo vệ khác nhau.

Các phát hiện bên dưới dựa trên mã nguồn và cấu hình đã render. Docker Engine không phản hồi và API kind từ chối kết nối tại thời điểm rà soát. Tác động mô tả theo điều kiện truy cập của từng phát hiện. Mức P1 dành cho đường dẫn có thể làm lộ dữ liệu nhạy cảm, vượt quyền quản trị hoặc can thiệp quy trình đơn hàng. P2 dành cho các điểm làm tăng phạm vi ảnh hưởng sau khi một workload hoặc đường truyền bị kiểm soát.

## Phát hiện

### 1. P1 — Credential quản trị PostgreSQL và Kafka có sẵn trong repo

**Phạm vi** · Kubernetes local, kể cả khi cài mesh. Compose cũng dùng credential dev mặc định cho PostgreSQL và Kafka khi thiếu cấu hình thay thế.

Kustomize sinh Secret từ giá trị literal được commit cho tài khoản khởi tạo PostgreSQL và `kafka-admin`. PostgreSQL dùng Secret đó cho cấu hình khởi tạo, còn script Kafka đưa tài khoản admin vào `KAFKA_SUPER_USERS`. Policy ingress của `data` cho cả namespace dự án tới hai backend. Mesh egress cũng mở PostgreSQL 5432 và Kafka 9092 cho mọi pod `ecommerce`. Kiểm tra manifest render xác nhận các điều kiện này. [Secret generator](../../deploy/k8s/infra/kustomization.yaml#L68) · [PostgreSQL](../../deploy/k8s/infra/postgres.yaml#L44) · [Kafka bootstrap](../../infra/kafka/broker-entrypoint.sh#L25) · [Ingress data](../../deploy/k8s/infra/networkpolicies.yaml#L15) · [Mesh egress](../../deploy/mesh/generated/80-networkpolicies.yaml#L132) · [Compose](../../docker-compose.yml#L26)

Nếu backend đang dùng các giá trị đó, một pod có đường mạng và biết cấu hình repo có thể đăng nhập bằng quyền quản trị, vượt giới hạn của role PostgreSQL và Kafka ACL cấp cho từng dịch vụ. Hậu quả có thể gồm đọc/sửa dữ liệu đơn hàng và tài khoản, đọc event hoặc thay đổi ACL broker.

**Cách đóng** · Sinh credential riêng theo môi trường, xoay mật khẩu trên backend đã khởi tạo, giới hạn đường vào của job quản trị, rồi thu hẹp ingress/egress theo workload và cổng. Xác nhận credential mặc định bị từ chối, pod ứng dụng thông thường không truy cập được đường quản trị và migration/CDC vẫn chạy.

### 2. P1 — GitOps cho phép gọi thẳng API quản trị bằng header tự khai

**Phạm vi** · Bundle staging/production sinh từ GitOps, khi cluster sử dụng các policy được render mà chưa có lớp L7 tương đương. Compose có cùng rủi ro cho caller đã tiếp cận trực tiếp cổng backend.

Bộ render GitOps sao chép policy L4 của local và chuyển selector vào namespace môi trường. Bundle cho `checkout-service` kết nối trực tiếp tới Order và Inventory, cùng cổng phục vụ API quản trị. Lệnh kiểm tra tĩnh xác nhận rule ingress của cả hai service không giới hạn cổng. Order nhận UUID từ `X-User-Id` và role từ `X-User-Roles`, rồi tạo caller ADMIN nếu header hợp lệ. Inventory kiểm tương tự. Traefik có xác thực JWT và lọc header khi request đi qua gateway. Kết nối trực tiếp từ workload không đi qua bước đó. [GitOps renderer](../../scripts/cd/render.py#L254) · [Policy nguồn](../../deploy/k8s/services/networkpolicies.yaml#L216) · [Order IdentityFilter](../../java/services/order-service/src/main/java/com/ecommerce/order/web/IdentityFilter.java#L65) · [Inventory IdentityFilter](../../java/services/inventory-service/src/main/java/com/ecommerce/inventory/web/IdentityFilter.java#L77)

Nếu Checkout bị chiếm quyền, caller có thể tự khai ADMIN để vượt kiểm tra quyền tại ứng dụng. Order có endpoint đọc chi tiết đơn, yêu cầu hoàn tiền trước khi giao và xác nhận giao hàng dưới role này. Việc ghi vẫn chịu các điều kiện nghiệp vụ. [Order admin controller](../../java/services/order-service/src/main/java/com/ecommerce/order/web/OrderController.java#L119)

**Cách đóng** · Thực thi quyền theo danh tính workload và method/path tại cluster đích, hoặc xác minh danh tính người dùng tại backend bằng chứng thực mà caller nội bộ không thể tự tạo. Với tài khoản và đơn fixture, kiểm chứng Checkout vẫn gọi được API nội bộ cần thiết, request trực tiếp có header ADMIN bị chặn và admin hợp lệ qua gateway vẫn hoạt động.

### 3. P1 — Cart và Auth dùng chung quyền Redis

**Phạm vi** · Kubernetes local và cấu hình Compose dùng Redis chung. Checkout Redis đã được tách riêng.

Redis chung chỉ cấu hình `requirepass`, áp dụng cho user mặc định. Kiểm tra manifest render xác nhận Auth và Cart dùng cùng password. Auth lưu thông tin người nhận và dữ liệu render cho OTP/reset, cùng các key thu hồi access token. Phạm vi key hoặc số database trong client không giới hạn quyền của user Redis. [Redis manifest](../../deploy/k8s/infra/redis.yaml#L34) · [Auth](../../deploy/k8s/services/auth-service.yaml#L85) · [Cart](../../deploy/k8s/services/cart-service.yaml#L55) · [Dữ liệu delivery](../../go/services/auth-service/internal/infrastructure/redis/delivery_store.go#L21) · [Key thu hồi](../../go/services/auth-service/internal/common/keybuilder/keybuilder.go#L28) · [Redis ACL](https://redis.io/docs/latest/operate/oss_and_stack/management/security/acl/)

Một Cart pod bị chiếm quyền có thể đọc hoặc sửa key bảo mật của Auth bằng chính credential đang dùng cho Cart, ảnh hưởng luồng OTP/reset và tính toàn vẹn của revocation.

**Cách đóng** · Tách Redis bảo mật của Auth, hoặc cấp ACL riêng theo dịch vụ với giới hạn key, command và channel. Kiểm chứng Cart không đọc hoặc ghi được key Auth. Gateway-auth chỉ được thực hiện các thao tác cần cho revocation và cập nhật JWKS.

### 4. P1 — Temporal gRPC cho phép workload ngoài Order truy cập

**Phạm vi** · Kubernetes local, kể cả khi cài mesh. Compose cũng chạy Temporal với cấu hình dev.

Temporal chạy ngoài mesh, mở frontend gRPC 7233 và dùng image `auto-setup:1.25.2` mà không cấu hình xác thực client hoặc authorizer. Template đúng phiên bản mặc định để authorizer rỗng. Cả ingress của `data` lẫn mesh egress cho pod ứng dụng đều cho phép đường tới Temporal. Order dùng Temporal để điều phối các workflow nghiệp vụ. [Temporal manifest](../../deploy/k8s/infra/temporal.yaml#L34) · [Topology](../../deploy/mesh/topology.yaml#L5) · [Mesh egress](../../deploy/mesh/generated/80-networkpolicies.yaml#L210) · [Temporal config v1.25.2](https://github.com/temporalio/temporal/blob/v1.25.2/docker/config_template.yaml#L248-L267) · [Temporal authorization](https://docs.temporal.io/references/service-configuration#authorization) · [Order workflow](../../java/services/order-service/src/main/java/com/ecommerce/order/workflow/OrderWorkflows.java#L14)

Theo cấu hình, workload khác có thể tiếp cận API có quyền đọc history hoặc can thiệp workflow, ví dụ terminate một saga đang chạy. Quyền đó có thể làm gián đoạn xử lý đơn hàng hoặc làm lộ dữ liệu trong workflow history.

**Cách đóng** · Giới hạn 7233 cho Order và thành phần vận hành được phê duyệt. Bật xác thực client và phân quyền theo namespace workflow. Kiểm chứng từ pod trái quyền bằng thao tác chỉ đọc, rồi thử riêng các lệnh thay đổi trạng thái trên workflow fixture.

### 5. P2 — Egress GitOps mở HTTPS cho mọi pod ứng dụng

Policy mặc định từ chối egress, nhưng policy bổ sung áp dụng `podSelector: {}` và mở TCP 443 tới một dải IPv4 rộng. Điều này cho phép workload bị chiếm quyền truyền dữ liệu ra đích HTTPS mà không cần quyền gọi Stripe theo danh tính workload. Policy egress waypoint local không được render vào bundle GitOps. [GitOps egress](../../scripts/cd/render.py#L254) · [Cấu hình egress local](../../deploy/mesh/generated/61-egress-authorizationpolicies.yaml) · [Quy tắc cộng dồn của NetworkPolicy](https://kubernetes.io/docs/reference/kubernetes-api/networking/network-policy-v1/)

**Cách đóng** · Giới hạn egress theo workload và đích đã duyệt. Kiểm chứng Payment vẫn gọi được Stripe và pod khác không mở được kết nối trực tiếp tới đích HTTPS ngoài allowlist.

### 6. P2 — Docker Compose cấp quyền tiếp cận Docker daemon cho gateway và Alloy

Traefik và Alloy mount trực tiếp `/var/run/docker.sock`. Mount `:ro` không lọc lệnh API qua Unix socket. Nếu tiến trình có quyền dùng socket bị chiếm quyền, attacker có thể mở rộng phạm vi sang các container, volume và quyền mà Docker daemon quản lý. Đây là rủi ro sau khi tiến trình bị chiếm quyền. [Traefik mount](../../docker-compose.yml#L1539) · [Alloy mount](../../docker-compose.yml#L1650) · [Docker Engine security](https://docs.docker.com/engine/security/)

**Cách đóng** · Chuyển discovery sang cấu hình file hoặc đặt API proxy giới hạn endpoint. Với Alloy, dùng nguồn log có phạm vi quyền phù hợp. Kiểm chứng workload vẫn lấy được route hoặc log cần thiết và không thể gọi API thay đổi trạng thái Docker.

### 7. P2 — Cấu hình local truyền dữ liệu nhạy cảm qua các hop plaintext

Compose publish cổng HTTP 8088 trên host và router API dùng entrypoint `web`. Base Kubernetes cũng publish gateway tới cổng HTTP và Auth dùng refresh cookie với `Secure=false` theo mặc định dev. Bên trong kind, Redis chung và kết nối PostgreSQL của Auth dùng plaintext, Kafka dùng `SASL_PLAINTEXT`. Istio mTLS của các dịch vụ ứng dụng không bao phủ các đích `data` ngoài mesh. [Compose gateway](../../docker-compose.yml#L1546) · [Local Kubernetes gateway](../../deploy/k8s/services/api-gateway.yaml#L27) · [Auth cookie](../../go/services/auth-service/configs/application.yaml#L95) · [Auth PostgreSQL](../../deploy/k8s/services/auth-service.yaml#L56) · [Kafka listener](../../deploy/k8s/infra/kafka.yaml#L53) · [Redis](../../deploy/k8s/infra/redis.yaml#L34)

Điều kiện tác động là có khả năng quan sát hoặc can thiệp đường truyền tương ứng. Khi dùng máy khác hoặc mạng chia sẻ để truy cập môi trường, cấu hình này làm tăng nguy cơ lộ token và dữ liệu. GitOps có Ingress TLS và đặt `AUTH_REFRESH_COOKIE_SECURE=true`, với redirect HTTPS do ingress controller chịu trách nhiệm. [GitOps Ingress](../../scripts/cd/render.py#L337) · [GitOps Auth](../../deploy/gitops/catalog.json#L34)

**Cách đóng** · Giới hạn cấu hình HTTP cho loopback hoặc mạng lab cô lập. Khi có người dùng từ xa, kiểm chứng redirect HTTPS và cookie Secure. Bật TLS có xác minh CA/tên đích cho các kết nối dữ liệu nhạy cảm.

## Kiểm soát đã đối chiếu

- Traefik lọc header danh tính trước khi gọi Gateway Auth trên các route dùng chain `authenticated`. Gateway Auth xác minh JWT theo thuật toán, issuer, audience, thời hạn và kiểm tra revocation. Order/Inventory cần duy trì ranh giới gateway ở từng môi trường để các header chuyển tiếp có giá trị. [Gateway chain](../../go/services/api-gateway/config/dynamic.yml#L27) · [JWT verifier](../../go/services/gateway-auth/internal/domain/service/verifier.go#L50)
- Cấu hình kind dùng Istio `STRICT` cho service mesh và tách quyền caller tại waypoint theo method/path. Bản sửa ngày 06/11 đã tách ACL và TLS của Checkout Redis, bật xác thực Elasticsearch và giới hạn API Kafka Connect bằng mTLS. Báo cáo của lần triển khai đó ghi nhận 55/55 kiểm tra data đạt. Phạm vi ma trận đó gồm ba endpoint được sửa. [Istio PeerAuthentication](../../deploy/mesh/generated/20-peerauthentication.yaml) · [Policy nguồn](../../deploy/mesh/traffic-policy.yaml) · [Kết quả lần sửa data](data-endpoint-p1-fix-2026-11-06.md) · [Phạm vi script](../../deploy/mesh/verify_data_security.py#L18)
- Webhook Stripe giới hạn kích thước request và kiểm chữ ký trên payload nhận được, có kiểm thời gian chữ ký. CI có gate Trivy cho mã nguồn và image đã build. [Webhook controller](../../java/services/payment-service/src/main/java/com/platform/paymentservice/adapter/in/webhook/StripeWebhookController.java#L23) · [Webhook verifier](../../java/services/payment-service/src/main/java/com/platform/paymentservice/stripe/StripeWebhookVerifier.java#L43) · [Quy trình scan](../../scripts/ci/scan.sh)

## Kiểm chứng trong lần rà soát

| Kiểm tra | Kết quả |
| --- | --- |
| `python deploy/mesh/generate.py --check` | 13 file sinh khớp cấu hình nguồn |
| `python deploy/k8s/generate.py --check` | Manifest services khớp Compose và generator |
| `python -m unittest discover -s deploy/mesh/tests` | 44/44 đạt |
| `python -m unittest discover -s scripts/cd/tests -q` | 20/20 đạt |
| Render Kustomize local và chạy hàm sinh NetworkPolicy GitOps với fixture | Xác nhận đường mạng và điều kiện cấu hình ở các phát hiện 1–5. Giá trị secret được đối chiếu trong bộ nhớ |
| Docker Engine và Kubernetes API kind | Không kết nối được. Chưa chạy probe thực tế trong lần này |

Ưu tiên xử lý đường vượt quyền GitOps trước khi expose staging/production. Với môi trường local có dữ liệu dùng chung, xoay credential PostgreSQL/Kafka và thu hẹp policy data trước, sau đó xử lý Redis Auth và Temporal. Cần kiểm thử lại trên cluster đích bằng fixture, gồm cả các luồng hợp lệ và các caller bị từ chối. Đợt này tập trung vào ranh giới dịch vụ và cấu hình triển khai. BOLA theo từng API, CVE theo digest image, hiệu lực policy trên CNI đích và quyền của kho dữ liệu production còn cần kiểm chứng riêng.
