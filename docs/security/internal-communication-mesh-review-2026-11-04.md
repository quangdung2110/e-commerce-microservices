# Review bảo mật giao tiếp nội bộ với mesh hiện tại — 04/11/2026

**Kết luận: chưa đủ điều kiện xác nhận toàn bộ giao tiếp nội bộ an toàn cho production.** Riêng HTTP/gRPC giữa các business service trong local ambient mesh đã có thiết kế bảo mật phù hợp và bằng chứng enforcement tích cực. Những khoảng hở chính còn lại nằm ở quyền truy cập datastore, hạ tầng ngoài mesh và egress; không nên tiếp tục quy lỗi giả caller/ADMIN đã được mesh chặn thành lỗ hổng đang khai thác được trên local này.

Đối chiếu các nguyên tắc: xác thực workload bằng mật mã, mã hóa đường truyền, phân quyền tối thiểu, chống bỏ qua enforcement, cô lập datastore và kiểm chứng vận hành. Đây không phải chứng nhận PCI DSS/ISO hay kiểm toán tuân thủ một bộ tiêu chuẩn cụ thể.

## Phạm vi và độ tin cậy

- Review working tree hiện tại, gồm các thay đổi chưa commit. Không sửa mã ứng dụng, policy triển khai hoặc trạng thái cluster.
- Hai Docker node `ecommerce-mesh-control-plane` và `ecommerce-mesh-worker` đang `paused=true` khi kiểm tra. Context mặc định `docker-desktop` không kết nối được API. Không chạy lại probe runtime hoặc tự resume cluster trong review này.
- Đã đọc trực tiếp evidence có sẵn của context `kind-ecommerce-mesh`: [54/54 regression](mesh-transport-evidence-2026-11-04/final/regression/results.json), [70/70 transport](mesh-transport-evidence-2026-11-04/final/transport-results.json), [workload enrollment](mesh-transport-evidence-2026-11-04/final/ztunnel-workloads.txt) và [chứng chỉ công khai](mesh-transport-evidence-2026-11-04/final/ztunnel-certificates.txt). Hai JSON kết quả có timestamp khoảng **22:17:46–22:17:48, Asia/Bangkok, 04/11/2026**. Đây là kết quả lịch sử cùng ngày, không phải probe vừa chạy trong review.
- Đã so sánh `spec` của toàn bộ 30 `PeerAuthentication`/`AuthorizationPolicy` hiện tại với [snapshot policy](mesh-transport-evidence-2026-11-04/final/regression/policies.yaml): không thiếu, không thừa, không khác spec. Snapshot có một `WaypointAccepted=False` cho `allow-chat-service`, lý do `TargetNotFound`; Chat chưa triển khai, không phải bằng chứng toàn bộ policy đều Accepted.
- Tự chạy lại: **42/42 unit/contract tests**, mesh generator `--check` và Kubernetes generator `--check` đều đạt. Các phép kiểm tra này không chứng minh network enforcement đang hoạt động trên cluster đã pause.
- Các phát hiện về datastore bên dưới được xác nhận từ cấu hình/mã nguồn; tác động khi workload bị chiếm quyền là suy luận bảo mật, chưa khai thác trực tiếp trên runtime trong lượt này. Không đọc dữ liệu khách hàng, Secret runtime, OTP hoặc reset token.

## Phần đã được bảo vệ trong mesh

| Hạng mục | Đánh giá và bằng chứng |
|---|---|
| Workload identity | ServiceAccount riêng; AuthorizationPolicy dùng principal `cluster.local/ns/.../sa/...`, không cấp quyền bằng tên tự khai trong header |
| Mã hóa HTTP/gRPC giữa workload đã enrollment | PeerAuthentication mesh-wide `STRICT`; snapshot có HBONE và chứng chỉ identity; negative tests plaintext bị reset |
| Phân quyền L7 | Waypoint kiểm principal + port + HTTP method/path hoặc gRPC path; public/admin giới hạn gateway; caller nghiệp vụ chỉ có nhóm route tương ứng |
| Chống gọi thẳng Pod IP | L4 baseline chỉ cho principal waypoint vào business workload; evidence có cả caller đúng và caller giả bị từ chối khi gọi Pod IP |
| Metrics | Prometheus chỉ được GET endpoint metrics tương ứng qua waypoint; không còn ngoại lệ L4 mở toàn bộ business listener |
| Quyền Kubernetes | Không tự mount token cho business workload; evidence có kiểm tra RBAC từ chối tạo Pod, sửa Deployment và tạo token đối với các principal đã thử |
| Notification → Auth | Có cả principal mesh và HMAC; evidence xác nhận caller sai, HMAC thiếu/hết hạn, plaintext và Pod IP bị chặn |

Nguồn cấu hình: [namespace enrollment](../../deploy/mesh/generated/00-namespaces.yaml), [STRICT và ngoại lệ public](../../deploy/mesh/generated/20-peerauthentication.yaml), [waypoint](../../deploy/mesh/generated/30-waypoint.yaml), [authorization business](../../deploy/mesh/generated/41-authorizationpolicies-ecommerce.yaml), [coverage report](../../deploy/mesh/generated/coverage-report.md).

`http://`, `usePlaintext()` hoặc gRPC insecure credentials phía ứng dụng không tự tạo lỗ hổng transport giữa hai workload khi HBONE/mTLS thực sự bảo vệ hop đó. Kết luận này không áp dụng cho đích ngoài enrollment.

## Các phát hiện còn mở

### F1 — P1: Redis dùng chung quyền với Auth, cho phép đi vòng ranh giới API

**Bằng chứng:** [Redis manifest, dòng 34–47](../../deploy/k8s/infra/redis.yaml) chỉ cấu hình `requirepass`, không có ACL phân quyền theo service. Kiểm tra giá trị cấu hình generated cho thấy Auth, Cart, User, Notification, Order, Promotion và gateway-auth dùng cùng mật khẩu Redis; báo cáo không lưu giá trị mật khẩu. Ví dụ vị trí: [Auth dòng 89](../../deploy/k8s/services/auth-service.yaml), [Cart dòng 57](../../deploy/k8s/services/cart-service.yaml), [Order dòng 77](../../deploy/k8s/services/order-service.yaml). Prefix key và số database không thay thế ACL.

Auth lưu render state có PII và secret OTP/reset trong [delivery_store.go dòng 21–32, 46–61](../../go/services/auth-service/internal/infrastructure/redis/delivery_store.go); [keybuilder.go](../../go/services/auth-service/internal/common/keybuilder/keybuilder.go) còn có key denylist, revoked-before, OTP và reset. Các client Redis Go hiện truyền password nhưng không cấu hình username riêng, ví dụ [Auth connection.go dòng 21–32](../../go/services/auth-service/internal/infrastructure/redis/connection.go).

**Tác động:** khi kiểm soát một service có credential Redis chung và kết nối tới Redis, attacker có thể đọc/sửa key ngoài phạm vi service của mình, bao gồm render state OTP/reset hoặc trạng thái thu hồi token. Mesh chặn Cart → Auth HTTP không chặn Cart dùng credential chung để thao tác trực tiếp Redis. Không kết luận điều này tạo được JWT mới hoặc bỏ qua mọi kiểm tra nghiệp vụ.

**Khắc phục:** tách instance bảo mật của Auth hoặc dùng Redis ACL với user riêng, key pattern và command/channel tối thiểu. gateway-auth chỉ có quyền cần để đọc revocation và nhận tín hiệu liên quan. Bổ sung username/ACL support vào client và tách credential tương ứng. TLS/mTLS vẫn cần nhưng không tự khắc phục credential dùng chung.

**Tiêu chí đóng:** Cart/Order không thể GET/SET/DEL key Auth bằng credential của chúng; gateway-auth không thể sửa revocation state; luồng Auth và invalidation vẫn hoạt động. Dùng key fixture tổng hợp, không đọc secret thật.

### F2 — P1: API hạ tầng và Checkout Redis thiếu ranh giới xác thực/cô lập

**Bằng chứng:** namespace `data` không enrollment trong [topology.yaml dòng 9](../../deploy/mesh/topology.yaml). [infra/networkpolicies.yaml dòng 19–34](../../deploy/k8s/infra/networkpolicies.yaml) cho cả bốn namespace dự án tới hầu hết workload data, không tách caller hay port; ZooKeeper có rule riêng. [kind.yaml](../../deploy/mesh/kind.yaml) dùng networking mặc định; snapshot workload có `kindnet`. [Bằng chứng triển khai trước, dòng 105](mesh-p1-fix-2026-11-04.md) cũng ghi rõ CNI kind hiện tại không enforce NetworkPolicy.

[Kafka Connect](../../deploy/k8s/infra/kafka-connect.yaml) mở REST 8083, không cấu hình xác thực REST; SASL trong file dùng cho kết nối broker. [Elasticsearch dòng 41–42](../../deploy/k8s/infra/elasticsearch.yaml) đặt `xpack.security.enabled=false`. [checkout-redis.yaml dòng 33–43](../../deploy/k8s/infra/checkout-redis.yaml) không cấu hình password/ACL; [Checkout dòng 59–60](../../deploy/k8s/services/checkout-service.yaml) dùng Redis URL không có credential. Checkout lưu workflow state và idempotency tại [SessionStore.java dòng 28 trở đi](../../java/services/checkout-service/src/main/java/com/ecommerce/checkout/store/SessionStore.java).

**Tác động:** workload ngoài tập caller dự kiến có thể có đường tới REST quản trị Connect, API dữ liệu Elasticsearch hoặc workflow store Checkout. Với endpoint không đòi xác thực, đây là đường sửa/xóa dữ liệu hoặc cấu hình mà authorization HTTP giữa business service không kiểm soát. Tác động cụ thể còn phụ thuộc operation/validation; không khẳng định đã thay đổi giao dịch thực tế. Kafka SCRAM/ACL không bảo vệ REST Connect.

**Khắc phục:** dùng CNI có enforcement; giới hạn data ingress theo đúng workload và port, kể cả traffic giữa các pod data. Bật authentication/authorization cho Connect REST và Elasticsearch; cấp quyền riêng cho init/admin. Checkout Redis cần ACL/auth và chỉ Checkout được kết nối. Chỉ bật ambient cho data mà không bổ sung policy sẽ không thay thế toàn bộ các kiểm soát này.

**Tiêu chí đóng:** caller sai trong và ngoài namespace ecommerce bị từ chối trên kết nối mới; caller hợp lệ vẫn hoạt động; không credential hoặc sai credential không được truy cập. Đặc biệt phải kiểm tra policy thật trên CNI, không chỉ kiểm tra YAML tồn tại.

### F3 — P1: Mã hóa chưa bao phủ các hop tới data ngoài mesh

**Bằng chứng:** [ztunnel snapshot](mesh-transport-evidence-2026-11-04/final/ztunnel-workloads.txt) ghi Kafka, Redis, Checkout Redis và Postgres ở namespace data với waypoint `None`, protocol `TCP`, trong khi business workload có HBONE. [Kafka dòng 59–60](../../deploy/k8s/infra/kafka.yaml) dùng `SASL_PLAINTEXT`; [Kafka Connect dòng 65–74](../../deploy/k8s/infra/kafka-connect.yaml) cũng dùng `SASL_PLAINTEXT`; Redis manifest không cấu hình TLS.

[Auth publisher.go dòng 43–57](../../go/services/auth-service/internal/infrastructure/kafka/publisher.go), [User publisher.go dòng 44–60](../../go/services/user-service/internal/infrastructure/kafka/publisher.go) và [Notification baseConfig dòng 159–174](../../go/services/notification-service/internal/infrastructure/kafka/producer.go) thêm SASL nhưng không bật/configure TLS. Redis client của [Auth](../../go/services/auth-service/internal/infrastructure/redis/connection.go), [User](../../go/services/user-service/internal/infrastructure/redis/connection.go) và [Notification](../../go/services/notification-service/internal/infrastructure/redis/connection.go) cũng không có TLSConfig. Đây là khoảng hở mã nguồn nếu đưa các client đó tới endpoint production chỉ nhận TLS; không chỉ là hạn chế của kind.

**Tác động:** không thể gọi toàn bộ đường truyền nội bộ là encrypted chỉ vì business HTTP/gRPC có mTLS. Broker authentication bằng SCRAM không mã hóa event payload; AUTH Redis không mã hóa phiên kết nối. Attacker có khả năng quan sát/chỉnh sửa mạng có thể tiếp cận dữ liệu nhạy cảm trên các hop không được bảo vệ. Không khẳng định password SCRAM được gửi nguyên văn.

**Khắc phục:** dùng TLS ứng dụng với CA/hostname verification, hoặc enrollment/proxy bảo vệ được toàn bộ hop tới data và xác minh rõ phạm vi. Bổ sung TLS support cho mọi producer/consumer/DLQ/Redis client liên quan; không hạ xuống plaintext khi lỗi. Kiểm tra riêng database và các data service còn lại.

**Tiêu chí đóng:** các client thật kết nối được tới TLS-only endpoint; CA sai, hostname sai và plaintext đều thất bại; có evidence của hop mạng liên node. Với giải pháp mesh, xác minh enrollment, chứng chỉ và enforcement tại data destination.

### F4 — P2: Egress allowlist chưa được thực thi như một ranh giới bảo mật

**Bằng chứng:** [topology.yaml dòng 72](../../deploy/mesh/topology.yaml) chú thích rằng mọi đích ngoài cluster khác bị `REGISTRY_ONLY` chặn. [istiod values dòng 12–17](../../deploy/mesh/helm/istiod.values.yaml) đã ghi việc enforcement ambient còn cần xác minh. [80-networkpolicies.yaml](../../deploy/mesh/generated/80-networkpolicies.yaml) chỉ có Ingress; [ServiceEntry](../../deploy/mesh/generated/60-serviceentries.yaml) chỉ gắn annotation `mesh.ecommerce/owner`, không có rule ràng buộc principal của owner vào outbound destination. Không có egress gateway trong lớp mesh hiện tại.

**Tác động:** chưa có cơ sở xác nhận chỉ Payment gọi Stripe và chỉ Notification gọi SES/SQS, hoặc service bị chiếm quyền không thể gửi dữ liệu ra đích khác. Annotation owner không tự cấp hay từ chối quyền. Đây là thiếu enforcement/evidence; chưa chạy thử kết nối ra Internet trong review.

[Istio Security Best Practices](https://istio.io/latest/docs/ops/best-practices/security/#securing-egress-traffic) nêu `REGISTRY_ONLY` không phải ranh giới bảo mật mạnh. [Hướng dẫn ambient egress](https://istio.io/latest/docs/ambient/usage/egress-gateway/) mô tả waypoint/authorization cho ServiceEntry; cần kết hợp kiểm soát mạng chống đường đi trực tiếp.

**Khắc phục:** thực thi default-deny egress bằng CNI/firewall hỗ trợ, kết hợp egress gateway/proxy phù hợp ambient và authorization theo principal/đích. Đảm bảo không có đường trực tiếp bỏ qua proxy. Cập nhật chú thích/tài liệu chỉ sau khi đã có test xác nhận.

**Tiêu chí đóng:** owner đúng tới provider cần thiết thành công; service khác tới cùng provider bị chặn; domain/IP ngoài allowlist và đường trực tiếp đều bị chặn. Dùng endpoint kiểm thử được kiểm soát, không gửi dữ liệu nhạy cảm.

## Các giới hạn chưa thể coi là đã xác minh

- Rotation chứng chỉ qua hết vòng đời; CA không tin cậy, CA outage và khôi phục; hành vi fail-closed khi waypoint/ztunnel/control plane gặp sự cố.
- Audit/alert và tracing đầy đủ trên cluster; hiện bằng chứng triển khai ghi observability stack chưa được cài đầy đủ. Chưa xác minh runtime rằng query string nhạy cảm được loại bỏ khỏi waypoint access log.
- Toàn bộ luồng nghiệp vụ và toàn bộ route/caller trên runtime. 54 regression và 70 transport cases không đồng nghĩa phủ mọi endpoint. Finance review-cases 503 vẫn là lỗi ứng dụng riêng; không tính 503 là positive authorization pass.
- App Order vẫn tin header user/ADMIN tại filter. Với policy hiện tại đây là giả định tin cậy gateway được mesh bảo vệ, không phải bằng chứng Checkout đang vượt được mesh. Giữ negative tests theo cả DNS và Pod IP; nếu chạy ngoài mesh cần cơ chế xác thực tương đương. Xem [xác minh Order](order-admin-header-verification-2026-11-04.md).
- Production là môi trường độc lập: [renderer](../../scripts/cd/render.py) có NetworkPolicy riêng nhưng không tự chứng minh Istio đã được triển khai. Cờ mẫu `transport_security_verified=false` trong [environments.example.json](../../deploy/gitops/environments.example.json) không được bật chỉ dựa trên test local. Các phát hiện cấu hình local không tự khẳng định production đang dùng cùng data backend thiếu bảo vệ.

## Ưu tiên xử lý

1. Tách quyền Redis/Auth và bảo vệ Checkout Redis; chặn đường truy cập hạ tầng không cần thiết bằng CNI có enforcement và auth ở endpoint.
2. Hoàn tất bảo vệ transport tới data, đặc biệt Kafka và Redis, đồng thời giữ nguyên principal + route policy đang hoạt động cho HTTP/gRPC.
3. Thực thi và kiểm chứng egress, rồi chạy lại negative tests, rotation/failure scenarios trên cluster mục tiêu đang hoạt động.
4. Chốt riêng deployment production bằng evidence của chính môi trường đó.

Tóm tắt số liệu, hash nguồn và giới hạn của lượt review: [evidence JSON](internal-communication-mesh-review-evidence-2026-11-04.json).

## Tham chiếu

- [Istio PeerAuthentication: STRICT trong ambient chống kết nối bỏ qua mesh](https://istio.io/latest/docs/reference/config/security/peer_authentication/).
- [Istio: xác minh mTLS](https://istio.io/latest/docs/ambient/usage/verify-mtls-enabled/).
- [Kubernetes NetworkPolicy: cần network plugin thực thi policy](https://kubernetes.io/docs/concepts/services-networking/network-policies/).
- [Redis security: ACL và TLS](https://redis.io/docs/latest/operate/oss_and_stack/management/security/).
- [kind networking và CNI mặc định](https://kind.sigs.k8s.io/docs/user/configuration/#disable-default-cni).
