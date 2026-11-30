# Sửa ba lỗi frontend Inventory — 15/10/2026

Phạm vi: F15-02 (P2), F15-03 và F15-04 (P3) trong [báo cáo E2E luồng 15](./e2e-inventory-test-report-2026-10-14.md). Không sửa backend; F15-01 (BFF startup) và F15-05 (Product timeout) vẫn cần xử lý riêng.

**Ba lỗi đã sửa trong source; kiểm chứng tự động đạt. Bản sửa chưa được deploy/retest trên browser.** INV10/INV11 chuyển từ “Có lỗi” sang “Đạt một phần”, không ghi “Đạt sau sửa” E2E khi thiếu bằng chứng browser mới. INV02/INV07 giữ kết quả nghiệp vụ đạt từ 14/10 và ghi rõ phần UI mới chờ retest.

## Thay đổi

| Lỗi | Hành vi sau sửa |
|---|---|
| F15-02 | Hook `useInventoryCommand` giữ bản chụp body và command ID từ lần gửi đầu. Khi lỗi mạng/kết quả chưa rõ hoặc lỗi có thể thử lại, form khóa dữ liệu, giữ nguyên command/correlation/causation và cho thử lại đúng lệnh. Có mã lệnh và liên kết tra cứu mở tab mới để không làm mất form đang phục hồi. Thành công hoặc lỗi terminal mới giải phóng intent. |
| F15-03 | Chỉ hiện “Thử lại đúng lệnh” khi thực sự phục hồi intent chưa rõ. Terminal 409 cho tạo intent mới bằng nút nghiệp vụ thông thường. Riêng `WAREHOUSE_CONFLICT` khóa lưu và có nút “Tải bản kho mới nhất”; tải lại toàn bộ dữ liệu/revision và yêu cầu nhập audit mới trước khi lưu. |
| F15-04 | Command REJECTED dùng badge đỏ “Đã từ chối”, hiển thị mã lỗi, HTTP của lệnh gốc và nguyên nhân tiếng Việt. Command ACCEPTED vẫn dùng badge thành công; receipt cũ thiếu trường tùy chọn có thông báo dự phòng. |

Áp dụng bảo vệ intent cho tạo/sửa kho, nhập hàng, điều chỉnh tồn và đảo movement. Hook dùng chung ngoài Inventory không bị sửa trong lượt này. State phục hồi nằm trong trang hiện tại; không tuyên bố phục hồi tự động sau đóng/reload trang.

## Kiểm chứng tự động

- **12/12 regression mới đạt**: receipt và adjustment mất response, thử sửa form bằng programmatic event, giữ nguyên body/key, terminal 409 tạo key mới, Retry-After; kho stale revision tải dữ liệu mới; rejected/accepted/missing optional fields. Mock chỉ tại API boundary; dùng component và React Query thật.
- **362/362 test frontend toàn bộ đạt**, không fail/skip/pending, chạy giới hạn hai worker để phù hợp bộ nhớ local.
- TypeScript `tsc --noEmit` và ESLint các file thay đổi đạt.
- Production build webpack trong thư mục staging độc lập. SHA-256 xác nhận chín file sửa/test khớp source workspace.

Lệnh kiểm chứng: `vitest run src/components/admin/inventory/__tests__/inventory-command-recovery.test.tsx`, `vitest run --maxWorkers=2 --no-file-parallelism`, `tsc --noEmit`, ESLint chín file sửa/test và `next build --webpack` với `API_UPSTREAM=http://api-gateway:80`. Build Docker-target exit 0, biên dịch 3,2 phút, TypeScript 14,2 giây. Không cài thêm dependency.

Bằng chứng: [regression mới](./e2e-inventory-fix-evidence-2026-10-15/reproductions.json), [toàn bộ frontend](./e2e-inventory-fix-evidence-2026-10-15/frontend-regressions-final.json), [hash source](./e2e-inventory-fix-evidence-2026-10-15/source-hashes.json), [build](./e2e-inventory-fix-evidence-2026-10-15/build-docker-target.log).

## Giới hạn và môi trường

Component test mô phỏng Axios network error không thay thế bằng chứng mất response sau commit qua transport browser thật. Các fault DB/backpressure và discard response bằng API của lượt 14/10 vẫn là bằng chứng bổ sung, không được đổi tên thành browser E2E.

Lần chạy suite không giới hạn worker bị thiếu bộ nhớ; chỉ dùng kết quả `frontend-regressions-final.json` làm kết luận 362/362. Build Turbopack staging không chấp nhận junction ngoài root, chuyển sang webpack. Không thay đổi cấu hình ứng dụng để né lỗi công cụ.

Trong lúc kiểm chứng, nhiều container local đã dừng với exit 255; chưa đủ bằng chứng quy nguyên nhân cho frontend. Đã khởi động lại dependency trước rồi các service; backend cần cho Inventory/Auth/BFF đã healthy. Ba phương án thử môi trường bị bộ duyệt tự động từ chối: stop/run container, mở preview cổng 3001, và thay `.next` bằng bản staging kèm backup khi frontend đã dừng. Công cụ chỉ trả `blocked by policy`, không có lý do chi tiết. Không chạy lại các lệnh bị từ chối hoặc thay đường thực thi để triển khai cùng hành động.

Lệnh thay artifact bị chặn trước khi thực thi: `.next` gốc chưa bị di chuyển/thay thế. Đã start lại chính container `frontend-step4` với artifact cũ; `/login` trả 200. Bản build mới giữ ở `.tools/inventory-frontend-fix-20261015/.next`. Không coi frontend cũ đang chạy là bản sửa đã deploy.

Runtime 15/10 chỉ đọc warehouse revision 17, stock on_hand/available=2 và command REJECTED cũ để chuẩn bị retest. Không có mutation kho/tồn, không cần reversal cleanup. Xem [runtime JSONL](./e2e-inventory-fix-evidence-2026-10-15/runtime.jsonl); không chứa access token/password.
