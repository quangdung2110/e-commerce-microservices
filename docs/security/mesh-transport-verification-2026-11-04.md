# Kiểm chứng HTTP/gRPC và Notification → Auth trên mesh local

Hoàn tất: 04/11/2026, 22:18 (Asia/Bangkok). Phạm vi: context `kind-ecommerce-mesh`,
kubeconfig riêng `.tools/mesh/kubeconfig`. Không triển khai production hoặc thay đổi context mặc định.

## Kết quả

Đã khắc phục cấu hình cắt sớm RPC tại waypoint và phần khởi tạo database còn thiếu của Notification.
Các kiểm tra cuối chứng minh những luồng HTTP/gRPC được kiểm tra hoạt động qua mesh, trong khi
caller giả danh, kết nối plaintext và đường đi vòng bằng Pod IP bị từ chối.
Luồng ứng dụng thật gửi OTP và reset token vào Mailpit thành công.

| Bộ kiểm tra | Kết quả cuối | Bằng chứng |
|---|---:|---|
| Auth content, HMAC, giả caller, plaintext, Pod IP và 50 RPC kết nối mới | 70/70 | [transport-results.json](mesh-transport-evidence-2026-11-04/final/transport-results.json) |
| Hồi quy HTTP/gRPC, authorization, metrics, public gateway và Kubernetes RBAC | 54/54 | [regression/results.json](mesh-transport-evidence-2026-11-04/final/regression/results.json) |
| Luồng ứng dụng thật: đăng ký → email OTP → xác minh → yêu cầu reset → email reset | 5/5 | [notification-flow-results.json](mesh-transport-evidence-2026-11-04/notification-flow-results.json) |
| Backend gRPC trả lời sau 1,25 giây; đối chiếu budget cũ/mới | 6/6 hành vi đúng kỳ vọng | [grpc-budget-results.json](mesh-transport-evidence-2026-11-04/grpc-budget-results.json) |
| Unit/contract tests, gồm kiểm tra không xuất secret và không coi timeout là rejection | 42/42 | `py -m unittest discover -s deploy/mesh/tests -q` |

[Tổng hợp máy đọc được](mesh-transport-evidence-2026-11-04/summary.json).

## 1. Timeout gRPC

Lỗi được tái hiện ở request hợp lệ Checkout → Product qua Service DNS. Trong một lượt 30 RPC,
request 26 và 27 trả `UNAVAILABLE`; thời gian đo trong Pod khoảng 1.210 và 1.298 ms.
Waypoint `ecommerce-waypoint-6f6468c55d-l4n6w` ghi `UT` ở 1.001 và 1.004 ms.
[Log lỗi trước sửa](mesh-transport-evidence-2026-11-04/ecommerce-waypoint-6f6468c55d-l4n6w-grpc-failures.json).

Generator đặt tổng timeout `2s`, nhưng suy ra `perTryTimeout: 1s` bằng công thức chia ngân sách
cho số lần thử. Một lần gọi bị cắt ở giây thứ nhất mặc dù chưa dùng hết giới hạn tổng 2 giây.
`per_try_timeout` là giới hạn riêng cho mỗi lần thử, bên trong giới hạn tổng của route
([Envoy API](https://www.envoyproxy.io/docs/envoy/latest/api-v3/config/route/v3/route_components.proto)).

Đã bổ sung override `per_try_timeout_s: 2` riêng cho route Product gRPC, cập nhật generator,
runtime contract và file generated, rồi apply lên local. Giữ tổng timeout 2 giây và điều kiện retry
`connect-failure,refused-stream,unavailable`. Deadline ngắn hơn do ứng dụng đặt vẫn có hiệu lực.
Không nới authorization hoặc tắt mTLS.

Kiểm chứng nhân quả bằng Pod/Service/policy tạm: backend thực sự chờ 1,25 giây trước khi trả
kết quả gRPC. Với cap 1 giây, 3/3 lần trả `UNAVAILABLE` kèm timeout; với cap 2 giây, 3/3 lần `OK`.
Các tài nguyên này đã được dọn. Sau apply, cả hai waypoint có route tổng/per-try đều `2s`:

- [Route waypoint gr7k2](mesh-transport-evidence-2026-11-04/final/ecommerce-waypoint-6f6468c55d-gr7k2-routes.json)
- [Route waypoint l4n6w](mesh-transport-evidence-2026-11-04/final/ecommerce-waypoint-6f6468c55d-l4n6w-routes.json)

Sau sửa, 50/50 RPC kết nối mới thành công, cùng các RPC trong bộ hồi quy.
Một phép thử bổ sung kéo dài 6 phút với kênh giữ lâu và kênh mới đạt 26/26 ngay trước thay đổi budget;
vì vậy chưa có bằng chứng tuổi kết nối 5 phút là nguyên nhân timeout.
[Mẫu đo tuổi kết nối](mesh-transport-evidence-2026-11-04/grpc-connection-age.jsonl).

Giới hạn chẩn đoán: đã xác nhận và sửa lớp cấu hình cắt RPC ở 1 giây. Chưa xác định chắc chắn
nguyên nhân tầng thấp khiến một số request ban đầu mất hơn 1 giây; không suy rằng sửa budget
đã loại bỏ mọi nguồn gây chậm hoặc đáp ứng SLO tải lớn.

## 2. Notification → Auth

Phát hiện database `notification_db` trống (0 bảng public), trong khi Notification được đánh Ready
bởi `/livez`. Worker lặp lỗi SQLSTATE `42P01` vì thiếu `notification_delivery`, `outbox`, `provider_event`
và các bảng khác. Sự kiện thử trước migration bị chuyển DLQ sau khi hết retry.

Đã chạy các migration có sẵn bằng `notifctl migrate up`; schema ở version 4, `dirty=false`.
Bổ sung init container `notification-migrate` dùng cùng image ứng dụng và embedded migration
trong generator Kubernetes local. Đổi startup/readiness probe sang `/readyz`, rồi render bằng
Kustomize và rollout Notification. Init container chạy thành công; Deployment có 1 replica Ready.
Đã kiểm tra quyền thao tác bảng của role `notification_service` và ghi nhận 5 delivery `SENT`
tại thời điểm chụp; không có warning/error mới trong cửa sổ 2 phút đã kiểm tra.
[Runtime Notification](mesh-transport-evidence-2026-11-04/notification-runtime.json).

Kiểm tra transport dùng hai delivery tổng hợp (OTP/reset), có TTL 10 phút, không gắn với challenge
hoặc reset token có thể đổi mật khẩu. Probe dùng ServiceAccount `notification-service` và cùng nguồn
cấu hình khóa HMAC của Notification. Các fixture Redis và Pod probe được dọn sau test.

| Tình huống | Kết quả |
|---|---|
| Principal Notification + HMAC đúng → Auth qua Service DNS | 200; nội dung khớp fixture; `Cache-Control: no-store` |
| Principal Notification thiếu HMAC hoặc HMAC hết hạn | 401 từ ứng dụng |
| Principal Checkout khai tên Notification qua Service DNS | 403 từ mesh |
| Gọi trực tiếp Pod IP Auth, kể cả principal Notification | 403 |
| Pod ngoài mesh gọi Auth qua Service DNS hoặc Pod IP | Kết nối bị reset |
| gRPC plaintext tới Product qua Service DNS hoặc Pod IP | Kết nối bị reset; không tính timeout là pass |

Ngoài probe, đã chạy luồng bằng các process ứng dụng thật:

1. Gọi đăng ký tài khoản tổng hợp `@example.invalid` qua gateway, nhận 202.
2. Auth phát Kafka event; worker Notification lấy content từ Auth và gửi vào Mailpit local.
3. Dùng OTP nhận trong email để xác minh tài khoản, nhận 204.
4. Yêu cầu reset mật khẩu, nhận 202; Mailpit nhận email có token reset hợp lệ về hình dạng.

Không gửi email ra nhà cung cấp bên ngoài. Các tài khoản kiểm tra còn được giữ trong database local.
Evidence chỉ lưu trạng thái, boolean và địa chỉ email tổng hợp; không lưu mật khẩu, OTP, reset URL,
chữ ký request hoặc nội dung email. File mật khẩu thử tạm trong `.tmp` đã được xóa.

## 3. Mã hóa và phạm vi kết luận

Snapshot cuối chứa [HBONE workload enrollment](mesh-transport-evidence-2026-11-04/final/ztunnel-workloads.txt),
[metadata chứng chỉ công khai](mesh-transport-evidence-2026-11-04/final/ztunnel-certificates.txt) và
[policy được áp dụng](mesh-transport-evidence-2026-11-04/final/regression/policies.yaml).
Auth và Notification dùng HBONE; policy `STRICT` và các phép thử plaintext âm xác nhận đường bảo vệ
được thực thi trong phạm vi kiểm tra. Không thay HTTP phía ứng dụng thành HTTPS vì mTLS do mesh đảm nhiệm.

Không kết luận toàn hệ thống không còn lỗi. Endpoint Finance Payment review-cases vẫn trả 503
`DEPENDENCY_UNAVAILABLE` cho caller hợp lệ, được giữ riêng trong diagnostic của bộ hồi quy;
không tính phản hồi này là positive authorization pass. Hệ thống tracing đầy đủ, TLS data plane,
rotation/CA failure, load/SLO và production không thuộc chứng nhận này.

Các bằng chứng trước sửa ở thư mục gốc (48/50) được giữ để đối chiếu. `auth-retest` là lượt kiểm tra
trung gian thành công; **kết quả chốt sau sửa nằm ở `final/`**. Không dùng kết quả local để bật
`transport_security_verified` của production.

## Chạy lại

```powershell
py deploy/mesh/verify_grpc_budget.py
py deploy/mesh/verify_transport.py --grpc-count 50 --output docs/security/mesh-transport-evidence-2026-11-04/final
py deploy/mesh/verify_notification_flow.py
py deploy/mesh/verify_live.py --reuse-probes --output docs/security/mesh-transport-evidence-2026-11-04/final/regression
py -m unittest discover -s deploy/mesh/tests -q
py deploy/mesh/generate.py --check
py deploy/k8s/generate.py --check
```
