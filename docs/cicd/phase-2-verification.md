# Kiểm chứng CI/CD đợt 2

Ngày kiểm chứng: 23/10/2026 (Asia/Bangkok). Thực hiện trên working tree local bằng
Docker Desktop Linux containers và Python 3.12. Đây là kiểm chứng bộ bootstrap;
chưa chạy triển khai GitHub/Argo/cluster thật. Số liệu gọn nằm trong
[evidence/phase-2-local.json](evidence/phase-2-local.json).

## Kết quả

| Kiểm tra | Kết quả |
|---|---|
| Unit/integration logic CD | **20 test đạt**: config, snapshot đầy đủ, immutable candidate, proof expiry/binding, stale PR, promotion, rollback, exact Argo state và guard E2E |
| Regression tooling CI | **12 test đạt**, thêm lựa chọn image migration/checker và full snapshot |
| Provider contract verifier hiện có | **19 test đạt**; chế độ cũ được giữ, CD bật strict/redaction |
| Shell changed-services | **7 tình huống đạt**, gồm Java/Go, contracts, CI và ALL |
| Export bootstrap | Tạo repo rỗng hợp lệ, validator export chạy độc lập; không tạo release với digest giả |
| Kustomize và kubeconform | **249 resource hợp lệ, 0 lỗi/skip** cho hai bundle cùng namespace/AppProject/Application; gate đọc cả candidate và environment pointer kiểm tra **371 resource hợp lệ** (có bản sao staging) |
| Workflow và shell | actionlint/ShellCheck đạt cho workflow source, template GitOps, scanner và migration runner |
| Image checker | Build và chạy `--help` bằng UID 10001, root filesystem chỉ đọc, drop ALL, `/tmp` tạm: đạt |
| SQL trên database rỗng | **9/9 service**, mỗi service migrate hai lần, history có dữ liệu; chạy non-root, read-only, 512 MiB/1 CPU |
| Nâng engine migration | **9/9 service**: tạo history bằng Flyway 10.10.0 / migrate 4.18.3, chuyển sang Flyway 13.10.0 / migrate 4.20.1 rồi chạy lại: đạt |
| Trivy checker cuối | **0 HIGH, 0 CRITICAL, 0 secret** |
| Trivy migration cuối | **27 HIGH, 0 CRITICAL, 0 secret; gate thất bại đúng thiết kế** |

9 migration owner: Auth, User, Notification, Product, Review, Promotion, Inventory, Order,
Payment. Tổng 18 lượt runner cho bài database rỗng và 27 lượt cho bài nâng engine.
Kiểm tra này dùng PostgreSQL 16, mạng Docker tạm không có cổng host; container, volume
PostgreSQL tạm và network của bài test đã được dọn. Stack phát triển sẵn có không được sửa.

Các ca CD âm kiểm tra thiếu hạ tầng/readiness, secret `latest`, cluster trùng, CIDR toàn
Internet, replica không nguyên, image thiếu/sai source/tag, candidate bị sửa, proof hết hạn,
sai workflow run, đổi profile/staging/production sau kiểm thử, PR production không từ App,
PR stale, rollback thiếu compatibility và chained rollback. Observer từ chối thiếu workload,
image lệch digest, thiếu ready replica, hook cũ hoặc operation khác GitOps revision.

E2E local dùng mock để kiểm tra điều phối cancel/pay/refund và payload webhook ký HMAC
được replay nguyên byte hai lần. Guard từ chối production, namespace sai, HTTP origin và
Stripe live key. **Chưa kiểm thử một giao dịch sandbox thực trên stack đích.**

## Gate còn chặn

Image migration dù đã dùng engine mới vẫn có 27 HIGH trong OS, thư viện Java và binary Go.
Đây là finding theo DB Trivy tại thời điểm chạy; không có miễn trừ hoặc bỏ qua unfixed.
Phải khắc phục bằng base/dependency/binary phù hợp, kiểm thử lại migration rồi scan lại
trước khi phát hành. Việc nâng engine trong đợt này không thay dependency của các ứng dụng.

Các finding dependency/image của [đợt 1](verification.md) cũng vẫn cần xử lý;
đợt này không tuyên bố toàn bộ CI xanh. Security scan vẫn trả exit code 1 và chặn publisher.

`readiness` mặc định false: production Payment cipher, transport security, quota gateway
dùng chung trên nhiều replica, và backup/restore drill. Không đánh dấu hoàn tất chỉ vì
render/unit test đạt. Chưa có target cluster nên chưa xác minh TLS thực tế, ESO/provider,
Workload Identity, CNI, Argo sync waves, ingress forwarding, rollout, RBAC/ruleset,
provenance/SBOM tải từ GHCR, production promotion hoặc bài rollback runtime.

## Tái hiện

```powershell
python -m pip install -r deploy/checks/requirements.txt
python -m unittest discover -s scripts/ci/tests -p 'test_*.py' -v
python -m unittest discover -s scripts/cd/tests -p 'test_*.py' -v
python -m unittest discover -s contracts/tools/tests -p 'test_verify_providers.py' -v

docker build -t ci-phase2/migrations:local -f deploy/migrations/Dockerfile .
docker build -t ci-phase2/checks:local -f deploy/checks/Dockerfile .
python scripts/cd/test_migrations.py --image ci-phase2/migrations:local --output ci-artifacts/migration-tests.json
python scripts/cd/tests/render_fixture.py ci-artifacts/schema-fixture
```

Fixture cuối chỉ chứa domain/CA/digest tổng hợp cho test schema, không được apply vào cluster.
Muốn kiểm thử upgrade, giữ image runner cũ rồi thêm `--previous-image <old-runner>`.
Trước khi chuyển một database có sẵn sang CD migration, cần diễn tập trên bản sao dữ liệu
thật, giữ đúng schema/search_path/history và kiểm tra quyền của runtime role riêng.

Raw report local ở `.tmp/ci-phase2/` (được gitignore): `migration-tests-final.json`,
`migration-upgrade-tests.json`, `cd-tests-final.txt`, `scans/checks-final.json`,
`scans/migrations-final.json`. Image local là artifact thử nghiệm, không phải release
được GitHub attest. Các lệnh scan CI thực tế dùng archive của chính image sẽ publish.

Cold Java vulnerability DB download từng vượt timeout scanner mặc định; image/SBOM scan
đã tăng timeout lên 15 phút. Không chạy nhiều scan cùng cache volume local; lỗi lock/timeout
phải xử lý và chạy lại, không được chuyển thành kết quả pass.
