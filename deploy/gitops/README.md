# GitOps bootstrap

Hướng dẫn triển khai, cấu hình hạ tầng và vận hành nằm trong [docs/cicd/phase-2.md](../../docs/cicd/phase-2.md).

`environments.example.json` chỉ khai báo đầu vào; các giá trị chưa biết để `null`/rỗng.
Không có domain, cluster hoặc credential giả được dùng để triển khai. Sao chép thành
`environments.json`, điền thông số thật rồi chạy công cụ bootstrap theo tài liệu.

`catalog.json` là catalog production được review riêng. Các manifest trong `deploy/k8s`
vẫn phục vụ môi trường local; không dùng trực tiếp để tạo production.


## CD Staging theo service

`CD Staging` dùng release manifest đầy đủ đã được CI xác thực. Khi đã có baseline, CD
đối chiếu mã nguồn với release staging gần nhất và dùng quy tắc chọn service của CI.
Digest từ baseline tiếp tục được dùng cho service ngoài phạm vi thay đổi. PR đổi
`environments/staging-services/services/<service>/` và lưu metadata release trong
`staging-releases/`. Thư mục `shared/` và `checks/` chỉ đổi khi cấu hình hay image của
chúng đổi. Việc chỉ nâng runner migration làm Application tương ứng sync mà không
sửa Pod template.

Dùng `delivery.py bootstrap` để tạo manifest Argo. Cài bootstrap staging riêng và
đồng bộ Application mesh trước khi bật CD. Nếu staging đã có Application
`ecommerce-staging`, cần bàn giao quyền quản lý tài nguyên hiện có, giữ tài nguyên
đang chạy và bỏ Application cũ theo chế độ non-cascading trước khi dùng layout mới.
Giữ bundle cũ để lưu vết. `FailOnSharedResource` chặn hai Application cùng quản lý
một tài nguyên. Với cụm mới, xác nhận các tài nguyên dùng chung và chính sách mạng
đã sẵn sàng khi dựng baseline.

Token đọc Argo cần thấy tất cả Application staging. Thêm
`ARGOCD_STAGING_CHECKS_TOKEN` vào GitHub Environment `staging` từ role
`release-checks` của AppProject staging. Role này chỉ có quyền đọc và sync
Application `ecommerce-staging-checks`. Workflow đợi các service sẵn sàng tại
commit GitOps đã merge, rồi mới sync Application checks để chạy smoke,
contract và sandbox E2E.

Artifact `staging-rollout-proof` xác nhận release theo service trên staging.
Quy trình promotion hiện tại vẫn yêu cầu proof của full snapshot và không dùng
artifact này. Pipeline staging theo service không tạo bundle production.
