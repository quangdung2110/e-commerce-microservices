# Kiểm chứng CI/CD đợt 3

Ngày kiểm chứng: 23/10/2026 (Asia/Bangkok), trên working tree local với Docker Desktop
Linux containers và Python 3.12. Phạm vi là bootstrap canary, SLO, performance và recovery;
chưa có cluster, domain hoặc Prometheus đích. Evidence gọn nằm trong
[evidence/phase-3-local.json](evidence/phase-3-local.json); cách cấu hình nằm trong
[hướng dẫn đợt 3](phase-3.md).

## Kết quả

| Kiểm tra | Kết quả |
|---|---|
| Regression CI/CD | **12 test CI + 20 test CD đạt**; frozen candidate, proof, promotion và rollback hiện có tiếp tục được kiểm tra |
| Operations | **12 test đạt**: controller mặc định, BFF canary, selector bất biến, validator chống sửa analysis, observer, SLO thiếu dữ liệu/breach, policy tải và backup hỏng |
| Schema Kubernetes/CRD | **383 resource hợp lệ, 0 invalid/error/skip** khi đọc candidate, staging pointer và bootstrap; có bản sao staging, không phải 383 workload |
| PromQL thực | `promtool` đạt cho 6 rule (1 recording rule, 5 alert), 3 nhóm tình huống: khỏe, burn availability và mất telemetry; thêm 8 query SLO trên dữ liệu trống |
| Workflow | actionlint/ShellCheck đạt cho workflow source và template GitOps |
| Export controller | Tải manifest Argo Rollouts v1.10.1 từ release chính thức, xác minh SHA256 và thay image bằng digest đã pin; không apply |
| k6 thực trên HTTP fixture | HTTP 200 đạt, 21 request, 0 lỗi/drop, p95 **2.307 ms**; HTTP 503 thất bại đúng thiết kế, exit **99**, error rate 100% |
| PostgreSQL fixture | Backup/restore thật đạt, fingerprint và FK đúng, mất marker sau backup như dự kiến, restore bằng role không phải superuser; RPO **1.726 s**, RTO **2.453 s** |

Bài k6 dùng tải 2 request/s trong 10 giây trên HTTP fixture riêng, để kiểm tra runner và
nhánh fail. Không dùng kết quả này làm baseline staging. Bài recovery chỉ có vài dòng dữ
liệu PostgreSQL 16, archive 3.945 byte; thời gian đo không đại diện cho dung lượng production.
Container/network fixture do bài test tạo đã được dọn; stack phát triển có sẵn không bị sửa.

Các ca âm bao gồm canary trên worker, secret version mutable, production chưa có policy
staging tương ứng, analysis bị sửa để luôn đạt, Rollout pause/abort/stable revision cũ,
NaN/Infinity ở giá trị hoặc timestamp, scrape cũ, coverage 30 ngày thiếu, histogram lệch,
ít request, API partial result, baseline quá hạn, tải vượt giới hạn, dropped iteration,
check sai và p95 regression. Thiếu dữ liệu không được chuyển thành pass.

## Chưa nghiệm thu trên hạ tầng thật

Chưa kiểm chứng cài controller/CRD, RBAC/ESO, scrape qua NetworkPolicy, phân bố request
stable/canary, tự abort khi lỗi, chuyển Deployment sang Rollout lần đầu hoặc rollback runtime.
Chưa có baseline staging, lịch sử SLO 30 ngày hay Alertmanager/on-call đích. Chưa kiểm thử
restore dữ liệu thật, PITR, offsite/encryption/key, Temporal, Kafka hoặc object storage.

`OPERATIONS_ENABLED`, `operations.enabled`, canary và SLO enforcement mặc định chưa bật.
Các readiness của đợt 2 tiếp tục false; fixture recovery không đặt
`backup_restore_drill_passed=true`. Cần diễn tập staging rồi nghiệm thu phạm vi thực trước
khi bật production theo [runbook](phase-3.md).

Đợt này không sửa dependency ứng dụng hoặc scan lại toàn bộ image. Finding **27 HIGH**
của migration image là kết quả lịch sử ở [đợt 2](phase-2-verification.md), vẫn là việc cần
khắc phục và scan lại. Gate HIGH/CRITICAL, Payment cipher, transport security, quota dùng
chung và readiness không bị nới lỏng. Kết quả local này không có nghĩa toàn bộ CI đã xanh.

## Tái hiện

```powershell
python -m pip install -r deploy/checks/requirements.txt
python -m unittest discover -s scripts/ci/tests -p 'test_*.py' -v
python -m unittest discover -s scripts/cd/tests -p 'test_*.py' -v
python -m unittest discover -s scripts/ops/tests -p 'test_*.py' -v
python scripts/ops/tests/verify_runtime.py --output ci-artifacts/operations/performance-fixtures.json
python scripts/ops/recovery.py --policy deploy/operations/policy.example.json --output ci-artifacts/operations/recovery-fixture.json
python scripts/cd/tests/render_fixture.py ci-artifacts/phase3-schema --operations
python scripts/ops/bootstrap.py --output ci-artifacts/rollouts-bootstrap
```

Hai lệnh export yêu cầu output directory mới. Fixture schema dùng CA/domain/digest tổng
hợp và không được apply. Các lệnh `kubeconform`, `promtool` và actionlint cùng image digest
nằm trong tooling job của [CI](../../.github/workflows/ci.yml), dùng cùng lệnh trên runner
Linux. Không dùng `-ignore-missing-schemas` hoặc biến lỗi query thành kết quả đạt.

Raw report local được gitignore tại `.tmp/ci-phase3/performance-runtime.json`, `recovery.json`;
manifest controller tại `.tmp/ci-phase3/controller-bootstrap/`. Evidence được commit trong
docs chỉ chứa số đo fixture, trạng thái kiểm tra và giới hạn phạm vi; không chứa token,
database dump hoặc response body nghiệp vụ.
