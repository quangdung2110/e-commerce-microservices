# Benchmark Checkout trả 202 và long poll có giới hạn

Checkout trả `202` sau khi Order đã ghi submission và workflow dispatch. Trong lần quét 350–1.000 CCU với Checkout 2 vCPU, p99 từ lúc chấp nhận đến checkpoint `PAYMENT_READY` chiếm phần lớn p99 Ready quan sát được. Nới quota Gateway đã loại bỏ 429 trên endpoint theo dõi trong lượt 1.000 CCU tiếp theo. Lượt đó vẫn trượt SLO và để lại 118 submission chưa hoàn tất đối soát.

## Đường đo và kiểm tra giao thức

Checkout gửi `Prefer: respond-async` cho Order. Driver yêu cầu chờ 4 giây trên Checkout submission và 8 giây trên endpoint Order của buyer. Checkout dùng bulkhead `order_wait` riêng để giữ đường đọc tức thời và có ngân sách timeout riêng. Kiểm thử kiểm tra `202` sau commit, một dispatch cho cùng token, `PREPARING` khi hết thời gian chờ, `PAYMENT_READY` và `PAID` khi checkpoint thay đổi, cùng phạm vi truy cập của buyer. [Contract Checkout](../../contracts/http/checkout/v1/openapi.yaml) · [Contract Order nội bộ](../../contracts/http/order/internal/v1/openapi.yaml) · [Kiểm thử Order](../../java/services/order-service/src/test/java/com/ecommerce/order/integration/CheckoutFlowIT.java)

Các lượt quét dùng Docker Compose local, workload `journey`, voucher cho một nửa phiên, 60 giây ramp, 30 giây settle, 60 giây steady và deadline 180 giây mỗi phiên. Checkout chạy ở 2 vCPU, long poll bật. Đây là một lượt quét tải trên đường mới. Không có cặp đổi riêng `respond-async` hay long poll cho các số liệu dưới đây.

## Quét tải với Checkout 2 vCPU

| CCU đỉnh | Client thấy PAID / phiên toàn lượt | `submission_status` 429 toàn lượt | p99 Submit → Ready | p99 chấp nhận → Ready trong DB | p99 Ready trong DB → client thấy |
|---:|---:|---:|---:|---:|---:|
| 350 | 685/685 | 1.595 | 91,6 s | 91,5 s | 9,0 s |
| 500 | 894/894 | 14.472 | 93,6 s | 93,5 s | 5,3 s |
| 750 | 907/1.119 | 46.029 | 148,5 s | 147,3 s | 13,5 s |
| 1.000 | 779/1.210 | 56.430 | 137,1 s | 133,8 s | 1,2 s |

p99 lấy trên mẫu join được của cohort bắt đầu trong steady và có checkpoint tương ứng. Không cộng hoặc trừ các p99 riêng lẻ để suy ra p99 toàn tuyến. Lượt 750 và 1.000 kích hoạt ngưỡng dừng lỗi. Lượt 1.000 chỉ có 10 phiên bắt đầu trong steady và 57,8% thời gian cửa sổ đạt ít nhất 95% CCU mục tiêu. Con số p99 của lượt đó chỉ có giá trị chẩn đoán. Ở 350 CCU, p99 phản hồi `202` toàn lượt là 1,21 giây trên 685 mẫu. P99 Ready trong steady vẫn trên 90 giây.

## Chẩn đoán Gateway và Temporal

- Ở cùng mức 350 CCU và cùng JAR, nâng Temporal từ 1 lên 2 vCPU đi kèm tăng thông lượng steady từ 4,27 lên 6,97 PAID/s, giảm p99 Ready từ 39,62 xuống 20,44 giây và giảm cận trên bucket p99 `workflow_task_schedule_to_start` từ 45 xuống 15 giây. Lượt 2 vCPU cũng giảm 429 từ 1.128 xuống 0. Mỗi cấu hình chỉ chạy một lượt, nên độ lớn của chênh lệch cần được xác nhận lại.
- Lượt `gateway-status-limit-1000` giữ Checkout và Temporal ở 2 vCPU. Quota thử nghiệm của riêng GET submission tăng từ 50 lên 1.000 request/s với burst 1.500 và giữ xác thực buyer. Có 0 HTTP 429 ở endpoint này. Kết quả vẫn là 1,63 client-visible PAID/s trong steady, p99 Ready 141,63 giây và 1.030/1.473 phiên thấy PAID toàn lượt. Đối soát ghi nhận 1.355 PAID trong DB và 118 chưa giải quyết.
- Trong lượt Gateway, p99 từ nhận submission đến `PAYMENT_READY` trong DB đạt 158,33 giây trên toàn lượt. Cận trên bucket p99 workflow schedule-to-start là 180 giây. Worker có median 199 slot workflow còn trống và không có mẫu nào hết slot. Số liệu này hướng việc điều tra về thời gian giao task của Temporal và độ trễ trước checkpoint. Cấu hình Gateway của lượt đo là override cho stack benchmark.

## Dữ liệu gốc

- `.tools/checkout-async-verify-20261130/.generated/checkout-2vcpu-sweep.json` và `checkout-2vcpu-latency-analysis.json` chứa kết quả quét tải và join theo checkpoint.
- `.tools/checkout-temporal-restart-20261130/.generated/temporal-cpu-results.json` và `gateway-status-limit-results.json` chứa kết quả thay CPU và quota, số liệu worker và đối soát. Các artifact được lưu cục bộ trong `.tools/`.
