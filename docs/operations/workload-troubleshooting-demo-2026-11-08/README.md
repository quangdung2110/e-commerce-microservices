# Demo troubleshooting workload: Metrics Server Running nhưng không Ready

Thực hiện trực tiếp ngày 2026-11-08 trên cluster local `kind-ecommerce-mesh` của dự án.
Đây là lỗi đang tồn tại khi kiểm tra, không phải lỗi được chủ động chèn vào workload.
Kết quả: đã sửa ánh xạ hostname → IP của riêng Deployment `kube-system/metrics-server`;
Pod mới Ready, Metrics API khả dụng và truy vấn CPU/RAM thành công.

## 1. Triệu chứng và phạm vi ảnh hưởng

- Hai node đều `Ready` nhưng Metrics Server `Running`, `0/1 Ready`.
- `kubectl top nodes` trả `error: Metrics API not available`.
- Các HPA được quan sát ban đầu có CPU target `<unknown>`; thiếu metrics có thể ảnh hưởng quyết định scale.
- Metrics Server là workload hạ tầng; sự cố của nó không tự chứng minh backend bị lỗi nghiệp vụ.

Dùng kubeconfig riêng của dự án. Context mặc định trên máy lúc kiểm tra là `docker-desktop`;
các lệnh dưới đây không thay đổi context đó.

```powershell
$kc = '.tools/mesh/kubeconfig'
kubectl --kubeconfig $kc get nodes -o wide
kubectl --kubeconfig $kc -n kube-system get pods -l k8s-app=metrics-server
kubectl --kubeconfig $kc top nodes
kubectl --kubeconfig $kc get apiservice v1beta1.metrics.k8s.io
```

`Running` chỉ cho thấy container đang chạy. Cần kiểm tra Ready và chức năng thực tế của workload.

## 2. Đi từ triệu chứng đến bằng chứng

```powershell
kubectl --kubeconfig $kc -n kube-system logs deployment/metrics-server --tail=30 --timestamps
kubectl --kubeconfig $kc -n kube-system get deployment metrics-server -o yaml
```

Log trước sửa chứa hai lỗi đối xứng:

```text
certificate is valid for ecommerce-mesh-control-plane, not ecommerce-mesh-worker
certificate is valid for ecommerce-mesh-worker, not ecommerce-mesh-control-plane
Failed probe ... metric-storage-ready ... no metrics to serve
```

Deployment dùng `--kubelet-preferred-address-types=Hostname` và `hostAliases`.
Đối chiếu chúng với địa chỉ Node API và Docker cho thấy:

| Hostname | IP trong hostAliases trước sửa | InternalIP thực tế lúc kiểm tra |
|---|---|---|
| ecommerce-mesh-control-plane | 172.26.0.3 | 172.26.0.2 |
| ecommerce-mesh-worker | 172.26.0.2 | 172.26.0.3 |

```powershell
docker inspect ecommerce-mesh-control-plane ecommerce-mesh-worker --format '{{.Name}} {{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}'
docker exec ecommerce-mesh-control-plane openssl x509 -in /var/lib/kubelet/pki/kubelet.crt -noout -subject -ext subjectAltName
docker exec ecommerce-mesh-worker openssl x509 -in /var/lib/kubelet/pki/kubelet.crt -noout -subject -ext subjectAltName
```

Chứng chỉ kubelet của mỗi node có đúng DNS SAN của chính nó. Khi Metrics Server gọi tên worker,
ánh xạ cũ đưa kết nối đến control-plane và ngược lại; TLS từ chối do hostname không khớp.

Chuỗi nguyên nhân đã xác nhận:

```text
hostAliases sai IP → kết nối nhầm kubelet → TLS hostname mismatch
→ không scrape được node → không có metrics → readiness thất bại → kubectl top thất bại
```

Các container node vừa khởi động lại trước khi kiểm tra. Ánh xạ tĩnh bị lỗi thời sau thay đổi địa chỉ
là cách giải thích phù hợp với dữ liệu hiện tại; không có lịch sử Docker IP để khẳng định chính xác
thời điểm và cơ chế IP bị đổi. Điều đã xác nhận trực tiếp là ánh xạ đang ngược với địa chỉ thực tế.

## 3. Khắc phục đã thực hiện

Đọc `InternalIP` mới từ Node API, xác nhận đúng hai node local mong đợi rồi tạo
[hostaliases-fix.json](hostaliases-fix.json). Chỉ patch `spec.template.spec.hostAliases`:

```powershell
# File này ghi IP tại thời điểm demo. Đối chiếu Node API trước khi dùng lại.
kubectl --kubeconfig $kc -n kube-system patch deployment metrics-server --type=merge --patch-file docs/operations/workload-troubleshooting-demo-2026-11-08/hostaliases-fix.json
kubectl --kubeconfig $kc -n kube-system rollout status deployment/metrics-server --timeout=90s
```

Thay đổi Pod template khiến Deployment tự rollout; không cần restart thêm.
TLS verification, CA và chứng chỉ phục vụ được giữ nguyên. Không dùng `--kubelet-insecure-tls`.
Không thay đổi code hoặc Deployment của các service nghiệp vụ.

Khi địa chỉ node hoặc CA kubelet lại đổi, workflow có sẵn của dự án có thể dựng lại cấu hình từ
Node API và chứng chỉ hiện tại:

```powershell
python deploy/mesh/headlamp/local.py metrics
# Nếu chỉ CA thay đổi mà Pod template không đổi, restart để tiến trình nạp CA mới:
kubectl --kubeconfig $kc -n kube-system rollout restart deployment/metrics-server
kubectl --kubeconfig $kc -n kube-system rollout status deployment/metrics-server --timeout=90s
```

Workflow này được đọc từ source trong lần demo; lần sửa thực tế chỉ dùng patch nhỏ ở trên.
Ánh xạ vẫn là cấu hình tĩnh, cần đồng bộ lại sau khi địa chỉ node thay đổi.

## 4. Xác minh chức năng sau sửa

```powershell
kubectl --kubeconfig $kc -n kube-system get pods -l k8s-app=metrics-server
kubectl --kubeconfig $kc get apiservice v1beta1.metrics.k8s.io
kubectl --kubeconfig $kc top nodes
kubectl --kubeconfig $kc -n ecommerce top pods
kubectl --kubeconfig $kc -n kube-system logs deployment/metrics-server --timestamps
```

| Kiểm tra | Trước | Sau |
|---|---|---|
| Metrics Server | 0/1 Ready | 1/1 Ready, rollout thành công |
| Metrics API | Không truy vấn được bằng `top` | Available=True |
| `top nodes` | Metrics API not available | Trả CPU/RAM của cả hai node |
| `top pods -n ecommerce` | Chưa lấy được trong bước kiểm tra trước sửa | Trả CPU/RAM workload |
| Log Pod thay thế | — | Không có lỗi scrape kubelet/TLS trong toàn bộ log được thu |

Số liệu CPU/RAM là mẫu tại thời điểm kiểm tra, không phải benchmark hay lịch sử sử dụng tài nguyên.
Hai node kind dùng chung máy ảo Docker; không cộng capacity để suy ra tài nguyên vật lý độc lập.

## 5. Bằng chứng và giới hạn

- [Trạng thái trước sửa](metrics-deployment-before.json), [Node IP](nodes-before.txt), [log lỗi](metrics-log-before.txt), [top trước sửa](top-before.txt).
- [DNS SAN chứng chỉ kubelet](kubelet-certificate-names.txt), [patch](hostaliases-fix.json), [kết quả patch](fix-result.txt).
- [Trạng thái sau sửa](metrics-deployment-after.json), [Pod sau sửa](metrics-pods-after.txt), [Metrics API](apiservice-after.json), [log sau sửa](metrics-log-after.txt).
- [Node CPU/RAM](top-nodes-after.txt), [workload CPU/RAM](top-ecommerce-pods-after.txt), [workload readiness](ecommerce-pods-after.txt).

Deployment snapshots chỉ lưu trường phục vụ chẩn đoán, không lưu Secret hay kubeconfig.
Các thay đổi đã có sẵn trong working tree được giữ nguyên. Không khởi chạy benchmark hoặc giao dịch demo.

Trong bước khảo sát ban đầu, Checkout cũng không Ready và log lần chạy trước báo
`Outbound client warm-up failed; refusing startup traffic`, cùng Product RPC `UNAVAILABLE`.
Checkout vẫn không Ready ở snapshot cuối; nguyên nhân sâu của đường gRPC chưa được kết luận hoặc sửa
trong ca demo Metrics Server này. Việc metrics hoạt động không đồng nghĩa mọi workload đã khỏe.
