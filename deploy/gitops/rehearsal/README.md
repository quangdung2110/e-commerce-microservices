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
