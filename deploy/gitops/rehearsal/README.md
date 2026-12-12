# Diễn tập GitOps trên kind

Application `ecommerce-gitops-rehearsal` theo dõi nhánh `codex/staging-verification`
của repo ứng dụng. Nó tự đồng bộ thư mục `workload` vào namespace
`ecommerce-rehearsal`. Workload HTTP nhỏ phục vụ đúng nội dung `index.html` từ
ConfigMap. Khi file đổi, Kustomize sinh tên ConfigMap mới và cập nhật Pod template.

Trên cụm kind riêng `ecommerce-gitops-local` đã cài Argo CD:

```powershell
$cluster = @('--kubeconfig', '.tools/gitops-local/kubeconfig', '--context', 'kind-ecommerce-gitops-local')
kubectl @cluster apply -f deploy/gitops/rehearsal/application.yaml
kubectl @cluster -n argocd get application ecommerce-gitops-rehearsal
kubectl @cluster -n ecommerce-rehearsal rollout status deployment/gitops-check
kubectl @cluster -n ecommerce-rehearsal exec deployment/gitops-check -- wget -qO- http://127.0.0.1:8080/
```

Sau khi commit và push thay đổi `workload/index.html` vào nhánh theo dõi, đợi Argo CD
ghi nhận SHA mới ở `.status.sync.revision` và báo `Synced`, `Healthy`. Kiểm tra lại
HTTP để xác nhận Pod phục vụ nội dung mới. Mở giao diện Argo CD qua loopback:

```powershell
kubectl @cluster -n argocd port-forward svc/argocd-server 18080:443 --address 127.0.0.1
```

Bài diễn tập kiểm chứng luồng Git đến Kubernetes local bằng workload thử. Tiêu chí
nghiệm thu release và kết nối dữ liệu staging nằm ở
[tài liệu CD](../../../docs/cicd/phase-2.md).

## Stack ứng dụng trên staging local

`stack-application.yaml` đồng bộ các tài nguyên ứng dụng, dữ liệu và exporter
từ `stack/resources.yaml`. Chạy `python deploy/gitops/rehearsal/render-stack.py`
khi thay đổi manifest gốc. Script tách Secret vào
`.tools/gitops-local/stack-secrets.yaml`, nằm ngoài Git.

Chuẩn bị Istio ambient và các manifest `deploy/mesh/generated` trên đúng cụm
kind trước khi áp dụng Application. Nạp image build từ Compose project
`ecommerce-staging-local` vào node kind, rồi nạp các Secret đã tách và chạy
`deploy/k8s/data_credentials.py` với kubeconfig riêng của cụm. Các Service
`LoadBalancer` của bản local được render thành `ClusterIP` để dùng qua port-forward.

## Bootstrap cụm kind sạch cho staging rehearsal

Tạo cụm kind với tên bắt đầu bằng ecommerce-rehearsal- và kubeconfig riêng.
Chuẩn bị tool Istio theo hướng dẫn deploy/mesh/local.py bootstrap, manifest
cài đặt Argo CD đã ghim version, Secret SSH chỉ đọc repo GitOps và Secret
stripe-sandbox-local từ Stripe sandbox. Giữ hai file Secret ngoài Git.

1. Chạy bootstrap-kind.py base với --kubeconfig, --context, --mesh-tools,
   --argo-install, --gitops-secret và --stripe-secret. Bước này render
   cấu hình từ source, kiểm tra probe của Traefik với quyền Istio và kiểm tra
   JDBC của sáu ứng dụng khớp nguồn connector. Sau đó nó cài mesh, dữ liệu,
   ConfigMap, Secret, Service và Argo CD.
2. Dispatch CD Staging Rehearsal với ci_run_id và prepare_only=true để
   tạo PR chứa bundle từ release-manifest đã xác minh. Merge PR GitOps đã
   duyệt, rồi chạy bootstrap-kind.py release
   với cùng kubeconfig và context. Argo triển khai image digest đã duyệt.
   Job kafka-connect-init nạp các connector từ ConfigMap, kể cả Inventory,
   Order và Payment trên postgres-ops. Sau khi Job hoàn tất, script đọc
   nguồn CDC đang chạy và yêu cầu connector cùng mọi task đều RUNNING.
3. Port-forward API gateway tới loopback và chạy seed-kind.py với cùng kubeconfig, context và --gateway. Script tạo fixture buyer/admin, địa chỉ và SKU rồi lưu vào Secret của cụm. Sau đó cấu hình các
   endpoint rehearsal. Chạy kind_preflight.py với cùng kubeconfig và
   context ngay trước khi dispatch chế độ verify-only.

Dùng release-manifest từ cùng source đã render ConfigMap của bundle. Trên
Windows, đặt `core.autocrlf=false` trước khi checkout source cho bootstrap để
Kustomize tính cùng hash ConfigMap với runner Linux. Các
image private cần quyền pull hoặc phải được nạp sẵn theo digest. Init
container thông báo dùng image của chính Notification từ release-manifest.

## Chạy workflow staging-only

**CD Staging Rehearsal** dùng cụm kind đã bootstrap stack local. Workflow phải
có trên nhánh mặc định của repo ứng dụng. Nhánh main của repo GitOps diễn tập
là nguồn của Argo Application riêng trong `kind-staging-application.yaml`.
Áp Application này bằng kubeconfig của **kind-ecommerce-cd-verification**.
Cấp cho Argo một credential chỉ đọc repo GitOps và cấp cho workflow API token
chỉ có quyền đọc Application `ecommerce-kind-staging` trong project cùng tên.

Trước khi chạy, bootstrap data, mesh, Service, ConfigMap và Secret cho stack
local từ đúng source commit của CI. Tạo fixture buyer/admin riêng, địa chỉ của
buyer và SKU có giá cùng tồn kho. Đảm bảo Payment và công cụ kiểm tra dùng
cùng Stripe sandbox và signing secret. Chuẩn bị HTTPS cho storefront/gateway
và webhook, cùng đường truy cập HTTPS từ runner tới API Argo đọc trạng thái.
Dùng hostname staging riêng với tài khoản và dữ liệu diễn tập. Gỡ endpoint
tạm khi kết thúc. Namespace `edge` và `ecommerce` trên kind chứa các deployment
một replica, nên khi thay image có thể có gián đoạn ngắn.

Trong GitHub Actions environment `staging` của repo ứng dụng, giữ
`GITOPS_APP_ID` và `GITOPS_APP_PRIVATE_KEY` của App đã cài riêng vào GitOps
rehearsal. Thêm các biến và secrets dưới đây.

| Loại | Tên |
| --- | --- |
| Variable | `REHEARSAL_ARGO_URL`, `REHEARSAL_STOREFRONT_URL`, `REHEARSAL_ADDRESS_ID`, `REHEARSAL_SKU_ID` |
| Secret | `REHEARSAL_ARGOCD_AUTH_TOKEN`, `REHEARSAL_STRIPE_SECRET_KEY`, `REHEARSAL_STRIPE_WEBHOOK_SECRET`, `REHEARSAL_BUYER_EMAIL`, `REHEARSAL_BUYER_PASSWORD`, `REHEARSAL_ADMIN_EMAIL`, `REHEARSAL_ADMIN_PASSWORD` |

1. Chạy CI thủ công trên main để publish release-manifest đầy đủ.
2. Chạy **CD Staging Rehearsal** trên main, nhập run ID của CI thành công.
3. Review và merge PR trong GitOps diễn tập khi workflow đang đợi. PR chỉ
   cập nhật `rehearsal/kind-staging`. Argo sẽ rollout Deployment bằng digest
   từ CI. Stack local đã bootstrap cung cấp các dependency và migration
   của chế độ local.
4. Kiểm tra artifact `staging-rehearsal-proof`. Artifact xuất hiện sau khi
   revision GitOps, digest và replica sẵn sàng được xác minh trước và sau khi
   bài checkout, hủy đơn, thanh toán, replay webhook và refund sandbox đạt.

Để xác minh lại revision đã merge, chạy **CD Staging Rehearsal** trên main
với CI run ID ban đầu và số PR GitOps trong input gitops_pr. Workflow dùng quyền
đọc GitOps, kiểm tra SHA merge đang ở đầu nhánh main của repo rehearsal,
đối chiếu digest trong bundle với release-manifest, rồi chạy Stripe sandbox khi
Argo và các Deployment đã sẵn sàng.

Workflow production chỉ chấp nhận `staging-proof` từ **CD Staging** theo
luồng phát hành chuẩn. **CD Staging Rehearsal** dùng entry point riêng và không
mở PR production. `CD_ENABLED` có thể để tắt trong diễn tập.
