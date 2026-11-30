# Headlamp local cho cụm kind ecommerce-mesh

Headlamp chạy trong **container Docker riêng** `ecommerce-headlamp`, cùng network `kind`
với hai node. UI: <http://localhost:4466>. Không triển khai Headlamp thành Pod,
không dùng hoặc đổi context `docker-desktop` trên Windows.

## Chạy và kiểm tra

Từ thư mục gốc repository, cần Docker Desktop Linux engine, Python và PyYAML:

```powershell
python deploy/mesh/headlamp/local.py start
python deploy/mesh/headlamp/local.py metrics
python deploy/mesh/headlamp/verify.py
```

- `start` áp RBAC chỉ đọc, cấp token 24 giờ và dựng lại container. Chạy lại lệnh này
  để gia hạn khi UI báo Unauthorized; sau đó tải lại trang. Token không được in ra terminal.
- `metrics` cài Metrics Server v0.9.1 từ release chính thức đã kiểm SHA-256. Đợi khoảng
  một phút để có mẫu CPU/RAM đầu tiên. Không cài Prometheus, Grafana, Loki hoặc Jaeger.
- `verify.py` đối chiếu UID của Node/Pod/Namespace qua proxy Headlamp với API trực tiếp;
  kiểm metrics, log, watch, RBAC và cổng loopback. Kết quả không chứa token hoặc nội dung log,
  được ghi tại `.tools/mesh/headlamp/verification.json`.

Chỉ cần chạy `metrics` lần đầu hoặc khi tạo lại node kind. Khi IP hoặc chứng chỉ kubelet
thay đổi, chạy lại `metrics` rồi restart deployment `metrics-server` để nạp CA mới.
Chứng chỉ phục vụ Metrics Server có hạn một năm; khi hết hạn, thay cặp
`.tools/mesh/headlamp/metrics-server.crt` và `.key`, rồi chạy lại `metrics`.

```powershell
# Dừng riêng Headlamp, giữ nguyên cụm và dữ liệu:
python deploy/mesh/headlamp/local.py stop

# Kiểm tra nhanh trạng thái:
python deploy/mesh/headlamp/local.py check
```

Container tự khởi động lại theo `unless-stopped` khi Docker lên; token vẫn hết hạn
sau 24 giờ và cần lệnh `start` để cấp lại. Không có tác vụ nền tự gia hạn.

## Kết nối và quyền

- Image Headlamp v0.46.0 được pin bằng digest trong `compose.yaml`.
- Chỉ publish `127.0.0.1:4466`, không publish ra LAN. Đây là giao diện local dùng chung
  quyền viewer cho người có thể truy cập máy; không có màn hình đăng nhập riêng.
- Kubeconfig chỉ chứa context `kind-ecommerce-mesh`, dùng DNS Docker
  `https://ecommerce-mesh-control-plane:6443` và xác minh CA của cụm.
  Không cần cổng API Windows `127.0.0.1:58454` hoạt động.
- ServiceAccount `kube-system/headlamp-viewer` có role `view` và quyền xem node,
  storage, RBAC, CRD và tài nguyên Istio/Gateway. Có thể xem log, không thể đọc Secret,
  exec hoặc tạo/sửa/xóa workload. RBAC được thực thi bởi Kubernetes, kể cả UI có hiện nút Create.
- Chỉ thư mục `.tools/mesh/headlamp/auth` được mount read-only vào Headlamp.
  Không mount Docker socket hoặc kubeconfig admin. Credential và khóa TLS nằm dưới
  `.tools/` đã được gitignore; không chia sẻ thư mục này.
- Metrics Server xác minh chứng chỉ kubelet bằng CA riêng của từng node và hostname
  trong SAN. `hostAliases` ánh xạ hostname tới IP node. API aggregation cũng xác minh
  chứng chỉ Metrics Server qua `caBundle`; không dùng `--kubelet-insecure-tls`.

Metrics Server cũng cung cấp dữ liệu cho các HPA đã tồn tại (`istiod`,
`ecommerce-waypoint`); chúng có thể scale theo cấu hình hiện hành. Lệnh này không đổi HPA.

## Đọc số liệu đúng trong kind

Hai node là container dùng chung một máy ảo Docker. Mỗi kubelet báo dung lượng của
cùng máy ảo, nên tổng capacity trên Overview **không phải hai máy vật lý độc lập**.
Ví dụ hai node cùng báo 16 CPU và khoảng 14.9 GiB sẽ được UI cộng thành 32 CPU và
khoảng 29.8 GiB. Dùng Docker Desktop / `docker stats` để xem mức dùng và giới hạn thực.

CPU/RAM từ Metrics Server là mẫu gần thời điểm hiện tại, không có lịch sử dài hạn.
Danh sách Events có cả lỗi cũ; dùng thời gian `Last Seen` và trạng thái Ready hiện tại
để phân biệt lỗi còn tồn tại. Pod `Running` vẫn có thể chưa `Ready`.

Tài liệu chính thức: [Headlamp Docker](https://headlamp.dev/docs/latest/development/#running-the-container-image),
[Metrics Server](https://github.com/kubernetes-sigs/metrics-server),
[Headlamp metrics](https://headlamp.dev/docs/latest/installation/metrics-server/).
