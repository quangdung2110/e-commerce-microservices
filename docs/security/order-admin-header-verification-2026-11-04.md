# Xác minh giả ADMIN từ Checkout tới Order — 04/11/2026

Kiểm tra lúc khoảng 15:47–15:48, múi giờ Asia/Bangkok. Chỉ thực hiện GET và đọc cấu hình; không thay đổi nghiệp vụ, policy hay mã ứng dụng.

## Kết luận

- Order vẫn tin `X-User-Id` và `X-User-Roles` khi thiết lập caller ADMIN. Bản thân filter không xác thực principal gateway hay chữ ký của danh tính người dùng.
- Trên cluster local **ecommerce-mesh đang chạy**, kịch bản Checkout giả ADMIN bị Istio chặn. Đã thử từ chính pod Checkout qua Service DNS và Pod IP: đều nhận `403 RBAC: access denied` từ Envoy.
- Nhận định P1 phù hợp với triển khai chỉ có NetworkPolicy/Compose và cho phép Checkout tới cùng listener Order. Không nên ghi nhận kịch bản này là còn khai thác được trên cluster mesh vừa kiểm tra.
- Chưa kiểm tra một môi trường production độc lập. Renderer GitOps vẫn kế thừa NetworkPolicy; việc có mesh trong local không chứng minh production có cùng lớp bảo vệ.

## Mã nguồn và cấu hình

1. `java/services/order-service/src/main/java/com/ecommerce/order/web/IdentityFilter.java:65`: nhánh `/api/v1/admin/` chỉ cần user ID parse được UUID và roles chứa ADMIN; dòng 76 tạo `Caller.Kind.ADMIN`. Không kiểm tra UUID đó có thực sự thuộc tài khoản quản trị.
2. `java/services/order-service/src/main/java/com/ecommerce/order/service/OrderQueryService.java:58`: caller ADMIN được bỏ qua kiểm tra chủ sở hữu khi xem đơn.
3. `java/services/order-service/src/main/java/com/ecommerce/order/web/OrderController.java:119`: nhóm endpoint ADMIN gồm xem/tìm đơn, yêu cầu hủy, yêu cầu hoàn tiền trước giao và xác nhận giao hàng. Ràng buộc trạng thái nghiệp vụ vẫn áp dụng.
4. `deploy/k8s/services/networkpolicies.yaml:266`: cho phép Checkout tới Order, không phân biệt path HTTP.
5. `deploy/mesh/generated/41-authorizationpolicies-ecommerce.yaml:471`: policy L7 chỉ cho principal Traefik vào route public/admin; Checkout chỉ được POST/GET nhóm checkout-order-submissions.
6. Cùng file, dòng 7: baseline L4 chỉ cho principal waypoint tới workload, hỗ trợ chặn đường gọi trực tiếp bỏ qua L7.
7. `scripts/cd/render.py:264`: production renderer đọc NetworkPolicy local rồi đổi namespace/selector; riêng bước này không sinh cơ chế xác thực principal theo HTTP route.
8. `go/services/api-gateway/config/dynamic.yml:48`: chain authenticated xóa header danh tính từ client trước khi ForwardAuth cấp lại danh tính. Cơ chế này bảo vệ request qua gateway; request gọi thẳng Order không chạy qua chain đó.

## Runtime đã kiểm tra

Context mặc định trên máy là `docker-desktop`, nhưng cluster cần kiểm tra nằm trong container kind `ecommerce-mesh-control-plane`. Đọc API bằng kubectl bên trong container với kubeconfig `/etc/kubernetes/admin.conf`; không đổi context trên máy.

- Namespace ecommerce có `istio.io/dataplane-mode=ambient` và `istio.io/use-waypoint=ecommerce-waypoint`.
- Có istiod, ztunnel và hai pod waypoint đang Running.
- Policy `allow-order-service` có trạng thái WaypointAccepted=True.
- Policy `l4-baseline` có trạng thái ZtunnelAccepted=True, chỉ cho principal `cluster.local/ns/ecommerce/sa/ecommerce-waypoint`.
- PeerAuthentication mặc định của mesh có mode STRICT.

## Kết quả thử trực tiếp

Dùng UUID giả `11111111-1111-4111-8111-111111111111`, order ID `9223372036854775807` và token checkout giả để không đọc dữ liệu khách hàng hay tạo giao dịch.

| Nguồn và request | Kết quả | Ý nghĩa |
|---|---|---|
| Pod Checkout → `http://order-service:8080/api/v1/admin/orders/9223372036854775807`, header user ID giả + ADMIN | 403, `server: istio-envoy`, `RBAC: access denied` | Mesh chặn trước ứng dụng |
| Cùng request, thêm `X-Service-Identity: traefik` | 403, `RBAC: access denied` | Đổi tên service trong header không đổi principal thật |
| Pod Checkout → Pod IP Order `10.244.1.41:8080`, cùng path và header ADMIN | 403, `RBAC: access denied` | Đường Pod IP đã thử cũng bị chặn |
| Pod Checkout → `/internal/v1/checkout-order-submissions/11111111-1111-4111-8111-111111111111`, `X-Service-Identity: checkout-service` | 404, JSON Order có `code: NOT_FOUND` | Request nội bộ hợp lệ đã tới ứng dụng; token giả không tồn tại |
| Bên trong pod Order → localhost:8080, path ADMIN ở trên, role USER | 403 từ ứng dụng | Filter từ chối thiếu quyền ADMIN |
| Bên trong pod Order → localhost:8080, cùng user ID/path, đổi role thành ADMIN | 404 từ ứng dụng | Header đã vượt kiểm tra quyền; đơn giả không tồn tại |

Hai thử nghiệm localhost chủ động bỏ qua ranh giới liên workload để xác nhận hành vi ứng dụng. Chúng không chứng minh Checkout vượt được mesh. Không gọi các endpoint ghi dữ liệu.

## Giải thích lỗi

Header HTTP do bên gửi kiểm soát. Nếu Order coi chuỗi `ADMIN` là bằng chứng quyền mà không xác thực nguồn gửi, bên kiểm soát một workload có đường kết nối tới Order có thể tự khai mình là quản trị viên. Đây là giả mạo danh tính dẫn tới leo thang đặc quyền qua ranh giới service.

NetworkPolicy chuẩn lọc kết nối theo IP/pod/namespace/port ở L3/L4, không lọc HTTP path. Khi public/admin và internal dùng cùng port, quyền kết nối mạng tới port đó không tự giới hạn caller vào route internal. Istio waypoint bổ sung policy L7 dựa trên principal workload đã xác thực và HTTP path/method; chính lớp này đang chặn kịch bản kiểm tra.

Nếu lớp bảo vệ đó bị bỏ qua hoặc không được triển khai, quyền ADMIN giả có thể mở quyền xem đơn của người khác và gọi các thao tác quản trị theo điều kiện nghiệp vụ. Audit cũng có thể ghi nhận actor ID do attacker tự khai.

## Hành động phù hợp

- Ghi trạng thái phát hiện: **đã được giảm thiểu trên local mesh đã kiểm tra; ứng dụng vẫn phụ thuộc ranh giới mesh/gateway**.
- Giữ policy principal + route, baseline chống bỏ qua waypoint và kiểm tra âm Checkout → Order admin qua cả DNS lẫn Pod IP trong xác minh triển khai.
- Xác minh riêng production có cùng enforcement trước khi đóng phát hiện cho production. Nếu cần chạy Order ngoài ranh giới mesh tin cậy, bổ sung user assertion/token có chữ ký và kiểm tra issuer/audience/expiry/quyền; chỉ thêm header tự khai hoặc TLS mã hóa đơn thuần không giải quyết việc cấp quyền theo route.

Nguồn tham khảo: [Kubernetes NetworkPolicy](https://kubernetes.io/docs/concepts/services-networking/network-policies/), [Istio ambient L7](https://istio.io/latest/docs/ambient/usage/l7-features/).
