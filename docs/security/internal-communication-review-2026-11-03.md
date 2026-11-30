# Review bảo mật giao tiếp nội bộ — 03/11/2026

Kết luận: **chưa đủ điều kiện xác nhận an toàn để đưa vào production**. Hệ thống có ma trận caller, kiểm tra header, SCRAM/ACL Kafka và gate phát hành, nhưng đường xác thực danh tính workload và mã hóa giữa các service chưa hoàn tất. Một service bị chiếm quyền có thể lợi dụng các kết nối được phép để giả danh caller hoặc người dùng có quyền cao hơn.

Đây là review mã nguồn/cấu hình và kiểm tra tự động ngoại tuyến; không phải chứng nhận tuân thủ một tiêu chuẩn như PCI DSS hoặc ISO 27001. Đối chiếu thực hành xác thực service, truyền danh tính, phân quyền tối thiểu và bảo vệ đường truyền của [OWASP Microservices Security](https://cheatsheetseries.owasp.org/cheatsheets/Microservices_Security_Cheat_Sheet.html).

## Phạm vi và giới hạn

- HTTP/gRPC giữa các service Java/Go; gateway và header danh tính; Kafka; kết nối Redis và các điểm quản trị hạ tầng liên quan; Docker Compose, Kubernetes local, manifest mesh và renderer GitOps production.
- Phân biệt ba luồng: `docker-compose.yml` / `deploy/k8s` phục vụ local; `deploy/mesh` là cấu hình mesh dự kiến; `deploy/gitops` / `scripts/cd` là luồng production riêng. Không quy cấu hình hạ tầng local thành cấu hình production.
- Docker daemon không kết nối được. Context Kubernetes là `docker-desktop`, nhưng API `127.0.0.1:6443` từ chối kết nối. Vì vậy chưa kiểm tra packet capture, chứng chỉ thực tế, enforcement của CNI/mesh, hay khai thác trên hệ thống đang chạy.
- Các kịch bản dưới đây được suy ra từ mã nguồn và semantics của policy. Chúng có điều kiện: attacker kiểm soát workload/caller có kết nối phù hợp hoặc có khả năng can thiệp đường truyền. Không kết luận người dùng Internet có thể trực tiếp gọi tất cả API nội bộ.
- Không thay đổi mã ứng dụng hay cấu hình triển khai trong review này.

## Các phát hiện

### F1 — P1: Header tự khai vẫn quyết định quyền của service caller

**Bằng chứng:**

- [Payment ServiceIdentityFilter.java:67](C:/Users/ASUS/MyProjects/e-commerce-microservices/java/services/payment-service/src/main/java/com/platform/paymentservice/adapter/in/http/ServiceIdentityFilter.java:67) đọc `X-Service-Identity`, so sánh chuỗi với allowlist rồi cho request đi tiếp. Filter không kiểm tra chứng chỉ hay token ký của caller.
- [Product GrpcServiceIdentityInterceptor.java:59](C:/Users/ASUS/MyProjects/e-commerce-microservices/java/services/product-service/src/main/java/com/platform/productservice/infrastructure/grpc/GrpcServiceIdentityInterceptor.java:59) thực hiện kiểm tra tương tự với metadata gRPC.
- [Cart service_identity.go:27](C:/Users/ASUS/MyProjects/e-commerce-microservices/go/services/cart-service/internal/api/middleware/service_identity.go:27) cũng dùng header tự khai. Mẫu này xuất hiện ở User, Inventory, Order, Promotion, Review và Notification.
- [Tài liệu CI/CD:65](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/cicd/phase-2.md:65) xác nhận bootstrap production chưa cài service mesh. [Renderer:264](C:/Users/ASUS/MyProjects/e-commerce-microservices/scripts/cd/render.py:264) kế thừa NetworkPolicy L3/L4 từ cấu hình local, không bổ sung xác thực workload bằng mật mã.

**Tác động:** nếu kiểm soát một service được phép kết nối tới đích, attacker có thể gửi tên service khác trong allowlist của route. Ví dụ Checkout được kết nối tới Inventory để preview, trong khi Order có quyền workflow tồn kho; không có lớp xác thực principal theo route thì việc đổi header thành `order-service` có thể vượt qua kiểm tra caller ở ứng dụng. Business validation vẫn có thể từ chối dữ liệu không hợp lệ; nó không chứng minh danh tính caller.

**Khắc phục:** triển khai workload identity có xác thực, ví dụ mTLS với ServiceAccount/SPIFFE principal và policy theo đích + method + path/RPC. Nếu chưa triển khai mesh, bổ sung service token ký, thời hạn ngắn, kiểm tra issuer/audience/scope ở service nhận và dùng TLS. Giữ header hiện tại phục vụ attribution; không dùng chuỗi tự khai làm bằng chứng cấp quyền.

**Tiêu chí đạt:** workload sai principal vẫn nhận 403 dù gửi đúng tên service được phép; kiểm tra cả Service DNS và Pod IP, HTTP lẫn gRPC.

### F2 — P1: Service nội bộ có thể giả danh user/ADMIN khi gọi trực tiếp route public

**Bằng chứng:** [Order IdentityFilter.java:65](C:/Users/ASUS/MyProjects/e-commerce-microservices/java/services/order-service/src/main/java/com/ecommerce/order/web/IdentityFilter.java:65) chấp nhận UUID trong `X-User-Id` và role `ADMIN` trong `X-User-Roles` để thiết lập caller ADMIN. Không xác minh request đến từ principal gateway trong nhánh này.

[NetworkPolicy của Order:266](C:/Users/ASUS/MyProjects/e-commerce-microservices/deploy/k8s/services/networkpolicies.yaml:266) cho Checkout, các caller tài chính, Traefik và Prometheus tới Order mà không giới hạn HTTP path. [Renderer production:274](C:/Users/ASUS/MyProjects/e-commerce-microservices/scripts/cd/render.py:274) giữ quan hệ caller đó khi đổi namespace. CNI thực thi NetworkPolicy vẫn không thể phân biệt `/internal/...` và `/api/v1/admin/...` trên cùng listener.

**Tác động:** Checkout bị chiếm quyền có thể gọi trực tiếp route admin của Order với UUID hợp lệ và `X-User-Roles: ADMIN`. Nó vượt qua lớp xác thực/phân quyền caller này mà không cần đi qua gateway. Các điều kiện nghiệp vụ của endpoint vẫn áp dụng. Đây là vấn đề truyền danh tính người dùng, khác với việc giả tên service ở F1.

**Khắc phục:** chỉ principal gateway được chạm các route public/admin; chỉ principal nghiệp vụ được chạm nhóm route nội bộ tương ứng. Hoặc truyền user assertion ký, có audience, thời hạn và scope, được service đích kiểm tra. Nếu tách listener public/internal, vẫn cần xác thực và phân quyền đúng caller trên từng listener.

**Tiêu chí đạt:** Checkout gọi internal submission hợp lệ thành công, nhưng cùng workload gọi route admin với header giả bị chặn trước controller. Kiểm tra thêm các service cũng tin `X-User-*`.

### F3 — P1: HTTP/gRPC production chưa có lớp bảo vệ đường truyền được triển khai

**Bằng chứng:**

- [Catalog production:97](C:/Users/ASUS/MyProjects/e-commerce-microservices/deploy/gitops/catalog.json:97) đặt các URL Checkout → Cart/User/Inventory/Promotion/Order là `http://`.
- [Catalog production:218](C:/Users/ASUS/MyProjects/e-commerce-microservices/deploy/gitops/catalog.json:218) đặt Notification → Auth là `http://auth-service:8081`.
- [Checkout ProductClient.java:88](C:/Users/ASUS/MyProjects/e-commerce-microservices/java/services/checkout-service/src/main/java/com/ecommerce/checkout/client/ProductClient.java:88) dùng `.usePlaintext()`; [Cart client.go:90](C:/Users/ASUS/MyProjects/e-commerce-microservices/go/services/cart-service/internal/infrastructure/product/client.go:90) dùng `insecure.NewCredentials()`.
- [Catalog production:160](C:/Users/ASUS/MyProjects/e-commerce-microservices/deploy/gitops/catalog.json:160) lấy JWKS bằng HTTP. Khi không có kênh xác thực máy chủ, nguồn khóa công khai cũng chưa được bảo vệ khỏi attacker có thể can thiệp đường truyền.

URL HTTP phía ứng dụng có thể phù hợp khi mesh thực sự mã hóa kết nối liên workload. Tuy nhiên bootstrap hiện chưa cài mesh và chưa có bằng chứng một lớp transport tương đương được platform cung cấp.

**Tác động:** attacker có khả năng quan sát/chỉnh sửa đường truyền có thể đọc hoặc can thiệp dữ liệu nội bộ. Đặc biệt [Auth DeliveryHandler](C:/Users/ASUS/MyProjects/e-commerce-microservices/go/services/auth-service/internal/api/handler/delivery_handler.go:15) xác nhận response có thể chứa OTP/reset token. HMAC request Auth giúp chứng minh caller có khóa nhưng không mã hóa response và không xác thực máy chủ cho client.

**Khắc phục:** triển khai mTLS thực tế cho các hop liên workload hoặc TLS trong ứng dụng, kiểm tra CA và tên máy chủ; bảo vệ cả JWKS, HTTP và gRPC. Giữ HMAC của Auth như lớp bổ sung khi cần.

**Tiêu chí đạt:** chứng minh traffic liên workload được mã hóa, chứng chỉ sai/không tin cậy bị từ chối và request plaintext từ ngoài đường bảo vệ không tới được nghiệp vụ.

### F4 — P1: Kafka/Redis client Go chưa hỗ trợ TLS đầy đủ cho luồng production

**Bằng chứng:**

- [Auth Kafka publisher.go:43](C:/Users/ASUS/MyProjects/e-commerce-microservices/go/services/auth-service/internal/infrastructure/kafka/publisher.go:43) và [User Kafka publisher.go:44](C:/Users/ASUS/MyProjects/e-commerce-microservices/go/services/user-service/internal/infrastructure/kafka/publisher.go:44) tạo Sarama config, thêm SASL nhưng không bật `Net.TLS.Enable` hay cấu hình CA/server name. Kafka config của các service này không có tùy chọn TLS.
- [Notification producer.go:159](C:/Users/ASUS/MyProjects/e-commerce-microservices/go/services/notification-service/internal/infrastructure/kafka/producer.go:159) dùng chung base config cho producer/consumer, cũng chỉ thêm SASL.
- [Auth Redis connection.go:21](C:/Users/ASUS/MyProjects/e-commerce-microservices/go/services/auth-service/internal/infrastructure/redis/connection.go:21) tạo `redis.Options` không có `TLSConfig`; User và Notification có mẫu tương tự. Đây là dữ liệu gồm trạng thái bảo mật và thông tin nhạy cảm của Auth.
- Java production đã đặt `SASL_SSL`, ví dụ [catalog.json:267](C:/Users/ASUS/MyProjects/e-commerce-microservices/deploy/gitops/catalog.json:267). Điều này không bật TLS cho client Go. Cart có tùy chọn TLS riêng, nhưng production catalog chưa bật các tùy chọn tương ứng.

**Tác động:** nếu data service chỉ nhận TLS, các client thiếu TLS sẽ không kết nối được. Nếu cho phép kết nối plaintext để chạy được, dữ liệu vẫn không được mã hóa. SCRAM chứng thực Kafka principal nhưng không mã hóa event payload; không đồng nghĩa password SCRAM được gửi nguyên văn. [Apache Kafka phân biệt SASL_PLAINTEXT và SASL_SSL](https://kafka.apache.org/39/security/authentication-using-sasl/).

**Khắc phục:** bổ sung TLS config, CA trust, kiểm tra tên máy chủ và cấu hình production cho toàn bộ client producer/consumer/Redis. Yêu cầu TLS ngoài dev, không hạ xuống plaintext khi lỗi. Nếu chọn tunnel/proxy của platform thay vì TLS ở ứng dụng, phải tích hợp và chứng minh từng hop được bảo vệ.

**Tiêu chí đạt:** Auth/User/Notification/Cart kết nối được tới broker/cache chỉ mở TLS; CA sai và hostname sai đều thất bại. Xác minh toàn bộ producer, consumer và DLQ.

### F5 — P1, cấu hình mesh dự kiến: Ngoại lệ Prometheus cho phép đi vòng kiểm soát L7

**Bằng chứng:** [l4-baseline:13](C:/Users/ASUS/MyProjects/e-commerce-microservices/deploy/mesh/generated/41-authorizationpolicies-ecommerce.yaml:13) cho phép principal Prometheus tới workload trong `ecommerce`, không có giới hạn `to.operation.ports`. Rule không giới hạn method/path. Nguồn sinh là [generate.py:277](C:/Users/ASUS/MyProjects/e-commerce-microservices/deploy/mesh/generate.py:277).

**Tác động dự kiến:** khi áp mesh này, Prometheus bị chiếm quyền có thể gọi trực tiếp Pod IP tới listener nghiệp vụ mà không qua waypoint. Filter ứng dụng vẫn tin các header tự khai như F1/F2, nên ngoại lệ scraper làm mất ranh giới phân quyền. Đây là suy luận từ manifest; chưa xác minh trên cluster. [Istio mô tả việc buộc đi qua waypoint bằng principal ở L4](https://istio.io/latest/docs/ambient/usage/waypoint/).

**Khắc phục:** tách metrics sang listener/port riêng và chỉ cho Prometheus tới port đó; listener nghiệp vụ chỉ nhận principal waypoint. Hoặc đưa scrape qua waypoint với allowlist `GET` đúng endpoint. Nếu metrics dùng chung port HTTP với nghiệp vụ, giới hạn port tại L4 vẫn chưa đủ.

Sửa generator/contract rồi sinh lại manifest. Không sửa riêng file generated vì sẽ bị ghi đè.

**Tiêu chí đạt:** Prometheus scrape thành công, nhưng gọi HTTP/gRPC nghiệp vụ trực tiếp bằng Pod IP hoặc gửi header service/user giả đều bị từ chối.

### F6 — P2, môi trường local: REST quản trị hạ tầng còn nằm trong vùng tin cậy rộng

**Bằng chứng:** [infra/networkpolicies.yaml:19](C:/Users/ASUS/MyProjects/e-commerce-microservices/deploy/k8s/infra/networkpolicies.yaml:19) cho toàn bộ namespace dự án tới phần lớn hạ tầng, không hạn chế theo caller/port. Kafka Connect REST không có lớp xác thực trong manifest; [Elasticsearch:41](C:/Users/ASUS/MyProjects/e-commerce-microservices/deploy/k8s/infra/elasticsearch.yaml:41) tắt security. Compose cũng dùng mạng nghiệp vụ chung cho nhiều thành phần.

**Tác động:** workload bị chiếm quyền trong vùng này có thể chạm control plane Connect, sửa/xóa connector hoặc thao tác chỉ mục Elasticsearch. SCRAM/ACL của Kafka không bảo vệ API quản trị Connect. Tài liệu [Kubernetes local:103](C:/Users/ASUS/MyProjects/e-commerce-microservices/deploy/k8s/README.md:103) còn nêu CNI Docker Desktop kubeadm không thực thi NetworkPolicy; chưa thể kiểm chứng CNI hiện tại vì cluster đang tắt.

**Khắc phục:** giới hạn Connect REST cho init/admin workload, Elasticsearch cho đúng client và quyền tương ứng; tách mạng Compose hoặc dùng CNI có enforcement. Bật xác thực/TLS khi môi trường được chia sẻ. Không dùng bộ hạ tầng local làm bằng chứng production đã được bảo vệ; production data plane được quản lý riêng.

## Các kiểm soát đã có

- Gateway có chain xóa header danh tính từ client trước ForwardAuth; danh sách response header danh tính rõ ràng. Cách làm này bảo vệ luồng đi qua gateway, với điều kiện không có đường truy cập trực tiếp vào nghiệp vụ.
- Các service có allowlist theo nhóm route, từ chối thiếu/sai tên caller; có kiểm tra đường dẫn đã decode ở nhiều filter. Đây là lớp bổ sung có ích sau khi xác thực principal thật.
- Kafka có SCRAM-SHA-512, principal riêng, ACL topic/group và mặc định từ chối khi không có ACL; connector có principal riêng. Không kết luận Kafka hoàn toàn không xác thực.
- Auth internal có HMAC request, kiểm tra thời gian, constant-time comparison; response nhạy cảm có no-store. Không kết luận mọi API nội bộ đều chỉ có header tên service.
- Có ServiceAccount riêng và cấu hình không tự mount token ở workload; có NetworkPolicy và thiết kế STRICT mTLS/default deny.
- GitOps production có cấu hình riêng, Java Kafka `SASL_SSL`, một số PostgreSQL `verify-full`, ExternalSecrets và gate readiness. [environments.example.json:12](C:/Users/ASUS/MyProjects/e-commerce-microservices/deploy/gitops/environments.example.json:12) để `transport_security_verified: false`; [render.py:103](C:/Users/ASUS/MyProjects/e-commerce-microservices/scripts/cd/render.py:103) chặn activation khi các điều kiện readiness chưa đạt. Gate này là biện pháp phòng ngừa, chưa phải bằng chứng traffic đã an toàn.

## Kiểm tra đã thực hiện

| Kiểm tra | Kết quả | Phạm vi chứng minh |
|---|---|---|
| `py -m unittest discover -s deploy/mesh/tests -v` | 29/29 pass | Manifest khớp contract và mô hình kiểm tra ngoại tuyến |
| `py -m unittest discover -s scripts/cd/tests -v` | 20/20 pass | Các gate/bundle/proof và kiểm tra CD bằng fixture, không chứng minh transport runtime |
| `py deploy/mesh/generate.py --check` | Pass, 12 file cập nhật | File generated khớp generator |
| `py deploy/k8s/generate.py --check` | Pass | Bộ local khớp nguồn Compose |
| Phân tích YAML l4-baseline và allow-order-service | Xác nhận rule Prometheus không có điều kiện port; rule Checkout → Order không giới hạn port | Cấu trúc policy, chưa phải enforcement runtime |
| Gọi `network_policies()` của renderer production với profile tổng hợp | Xác nhận quan hệ Checkout → Order vẫn không giới hạn port | Không tạo deployment; xác nhận F2 cũng liên quan luồng production |
| Docker/Kubernetes runtime | Không truy cập được | Chưa xác minh mTLS, negative tests, CNI hoặc hành vi endpoint thật |

Các test mesh hiện tại đánh giá L7 theo từng Service và kiểm tra sự tồn tại baseline L4. Chúng chưa chứng minh việc kết hợp L4/L7 chặn caller đi vòng waypoint; vì vậy 29 test pass không loại trừ F5. Unit test Payment hiện có trường hợp chỉ thêm tên `order-service` là đi qua filter; đó là hành vi của lớp header, không phải kiểm tra xác thực workload thật.

## Thứ tự xử lý đề xuất

1. Hoàn tất xác thực workload và ranh giới route; đóng F1/F2. Chọn mesh hoặc TLS + token ký nhất quán cho Java/Go.
2. Bảo vệ HTTP/gRPC/JWKS và toàn bộ kết nối data; đóng F3/F4. Giữ gate `transport_security_verified` chưa đạt tới khi có bằng chứng staging.
3. Thu hẹp quyền scraper trước khi áp mesh; đóng F5 và bổ sung kiểm tra trực tiếp Pod IP.
4. Thu hẹp API quản trị hạ tầng ở môi trường phát triển dùng chung; đóng F6.
5. Lưu bằng chứng negative tests trên staging: sai principal + đúng header; giả ADMIN từ caller nội bộ; scrape → nghiệp vụ; CA/hostname sai; plaintext bị từ chối; Kafka principal không được publish/consume topic ngoài ACL. Ghi nhận thêm vòng đời/rotation credential và chứng chỉ.

Đánh giá cuối cùng hiện tại: nền tảng kiểm soát đã có, nhưng **xác thực danh tính nội bộ và bảo vệ đường truyền chưa hoàn chỉnh**. Không bật readiness transport dựa riêng vào test schema, generator check hoặc việc service trả 401 khi thiếu header.
