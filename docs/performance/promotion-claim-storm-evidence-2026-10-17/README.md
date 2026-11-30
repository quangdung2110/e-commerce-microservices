# Evidence: mô phỏng flash sale Promotion (17/10/2026)

Các dòng `SIM|...` trích nguyên văn từ output Maven của `ClaimStormSimulationTest` (xem
[báo cáo](../promotion-claim-storm-2026-10-17.md)). Không chỉnh sửa số.

| File | Nội dung |
|---|---|
| `before-fix-scenarios.txt` | Kịch bản A (5 vòng), B, C trước khi sửa `LuaScripts` (script nạp từ file) |
| `before-fix-stages-run1.txt` | Kịch bản D trước khi sửa, lần 1 (4 tầng) |
| `before-fix-stages-run2-with-inline-script.txt` | Kịch bản D trước khi sửa, lần 2, thêm mẫu đối chứng script nạp từ chuỗi |
| `after-fix-all.txt` | Kịch bản A, B, C, D sau khi sửa |
| `after-fix-full-suite-summary.txt` | Dòng tổng kết `mvn test` toàn bộ promotion-service sau khi sửa (96 test, 7 skip) |

Thứ tự dòng trong file là thứ tự các test JUnit chạy (không cố định), không phải thứ tự kịch bản A–D.
