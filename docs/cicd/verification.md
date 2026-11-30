# Kiểm chứng CI/CD đợt 1

Kiểm tra trên working tree hiện tại, bắt đầu 2026-10-22 và kết thúc 2026-10-23 (Asia/Bangkok).
Repository đang có nhiều thay đổi nghiệp vụ từ trước; kết quả dưới đây không đại diện một release đã phát hành.

## Kết quả đã đạt

| Kiểm tra | Kết quả |
|---|---|
| Python test cho planner, required gate, report và release manifest | 11/11 pass |
| Script test chọn service cũ | 7 trường hợp pass |
| Actionlint 1.7.7 cho toàn bộ workflow | Pass |
| ShellCheck cho scanner và entry point chọn service | Pass |
| Frontend generated API check | 12 contract pass; đã sinh lại type Search bị lệch |
| Frontend ESLint | 0 error; 2 warning có sẵn trong script seed Search |
| Frontend TypeScript | Pass, kiểm tra không ghi incremental output |
| Frontend Vitest | 53 file, 441 test pass |
| Frontend Docker build với Node 24 | Pass, tag local `ci-phase1/frontend:local` |
| Smoke container standalone | HTTP 200 tại `/help/about`; đã dừng container smoke |
| Module Go observability | `go test -race -count=1 ./...` pass trong Linux container |
| Go formatting | Pass sau khi gofmt 6 file hiện có ở Notification/User; chỉ thay định dạng |
| Kubernetes generator drift | Pass |
| Mesh generator drift | 12 file sinh khớp |
| Mesh unit tests | 29/29 pass |
| Render Kustomize | Cả `infra`, `services`, `observability` pass |

File bootstrap `frontend/client-ip-server.cjs` có hai lệnh `require` cần thiết cho CommonJS.
ESLint được cấu hình ngoại lệ đúng file đó; các file TypeScript/ESM khác vẫn giữ rule hiện hành.
Lệnh sinh type chỉ viết file thay đổi; `gen:api:check` không sửa working tree.

## Security gate đang chặn phát hành

Trivy 0.76.1 đã sinh SBOM CycloneDX và quét Docker archive của image frontend cuối:

- **16 HIGH, 3 CRITICAL**, exit code **1** đúng policy.
- Không có secret finding trong image này.
- Những package xuất hiện trong báo cáo gồm `next`, `sharp`, `undici`, `tar`,
  `brace-expansion`, `http-cache-semantics`, `ip-address`.

Các số trên là finding của scanner tại thời điểm kiểm tra, có thể gồm nhiều advisory cho cùng package;
không được hiểu là số package hoặc số lỗ hổng độc lập của toàn hệ thống. Vulnerability database thay đổi theo thời gian.

Secret scan trên snapshot sạch gồm 3.550 file không có finding. Snapshot lấy file trong repository
và các file CI mới, không chứa `.env` local.

Dependency source theo policy cuối cùng, gồm cả dependency dev, phát hiện **175 HIGH và 16 CRITICAL**,
exit code **1**. Lượt quét hoàn tất lúc 00:08:51 ngày 2026-10-23 (Asia/Bangkok).
Số finding này có thể lặp giữa các module/lockfile, không phải tổng CVE duy nhất của hệ thống.
Secret scan đã hoàn tất trước đó với 0 finding. Luồng source cuối không còn lỗi resolver Maven 429.

Không thêm ignore/waiver để làm CI xanh. Dependency và base image có finding phải được cập nhật,
kiểm thử và quét lại trước khi có thể phát hành qua gate mới.

Lần thử resolver POM online gặp Maven Central HTTP 429. Cấu hình cuối dùng offline dependency
identification cho source, vẫn cập nhật vulnerability DB, vẫn quét secret trong POM và bắt buộc
quét dependency Java từ JAR trong image. Database cache đã chuyển sang Docker volume Linux,
tránh lỗi filesystem khi dùng bind mount cache của Windows.

Raw report và SBOM local nằm trong `.tmp/ci-phase1/source/ci-artifacts/`, không commit để tránh
đưa nội dung security nhạy cảm vào tài liệu. Workflow GitHub upload chúng thành artifact theo retention.

## Chưa được xác nhận bởi lượt kiểm tra local

- Chưa chạy toàn bộ 9 suite Java và 5 suite Go/integration trên GitHub-hosted runner.
- Chưa build/scan toàn bộ 17 image; local đã kiểm chứng image frontend và module Go chung.
- Chưa thực thi upload/download artifact giữa các job trên GitHub, push GHCR, OIDC,
  ký/xác minh attestation hoặc thay đổi ruleset main.
- Chưa triển khai staging/production; đây là phạm vi đợt 2.

Các mục trên được cấu hình trong workflow nhưng phải xác nhận bằng lượt chạy thật trên GitHub.
Làm theo [hướng dẫn kích hoạt](./phase-1.md#kích-hoạt-trên-github), xử lý security finding,
sau đó kiểm tra artifact `release-manifest` của một lượt chạy main thành công.
