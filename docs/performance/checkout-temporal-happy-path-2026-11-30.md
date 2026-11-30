# Benchmark giảm lượt Temporal trên happy path Checkout

Phép thử ở 120 CCU xác nhận `markPaymentReady` đi qua Local Activity khi bật cờ. Kết quả giữa hai lượt đối chứng dao động mạnh, nên chưa chứng minh được mức tăng thông lượng ổn định. Phép thử kế tiếp xác nhận gói Local Activity và reserve song song giảm số task trong history. Hai cờ tối ưu và cờ thử nghiệm `markPaymentReady` đều mặc định tắt.

## A/B riêng cho `markPaymentReady`

Chạy `journey`, voucher cho một nửa số lượt, 30 giây ramp, 60 giây settle và 180 giây steady. A và B dùng cùng Order JAR (`388c9a4657d1e957e…`). A dùng activity task thông thường, B bật `ORDER_TEMPORAL_LOCAL_PAYMENT_READY`. Thứ tự `A1 → B1 → B2 → A2` cho phép quan sát độ dao động của đối chứng. History mẫu của cả bốn lượt xác nhận đúng biến thể.

| Lượt | Số client thấy PAID trong steady | PAID/s | p95 Ready | p99 Ready | p99 Preview | CPU Temporal/PAID |
|---|---:|---:|---:|---:|---:|---:|
| A1 | 290 | 1,61 | 64,89 s | 77,26 s | 9,67 s | 550 ms |
| B1 | 460 | 2,56 | 6,39 s | 9,30 s | 76 ms | 319 ms |
| B2 | 486 | 2,70 | 3,59 s | 5,85 s | 64 ms | 306 ms |
| A2 | 477 | 2,65 | 4,50 s | 6,82 s | 50 ms | 326 ms |

p99 Ready tự giảm từ 77,26 xuống 6,82 giây giữa A1 và A2. Preview, vốn chạy trước bước được thay đổi, cũng nhanh hơn đáng kể ở các lượt sau. Phép so B2 với A2 quan sát p99 Ready giảm 14,2% và thông lượng tăng 1,9%. Kết quả này chưa đủ để quy cho Local Activity. Hai lượt nhắm 1.000 CCU sau đó đều kích hoạt ngưỡng dừng do tỷ lệ lỗi, với 147/219 và 412/479 phiên thấy PAID trên toàn lượt. Cả hai có 0 phiên bắt đầu trong cửa sổ steady và chưa xác nhận được biến thể từ mẫu history của chiến dịch đó.

## Bản tối ưu nhẹ

`ORDER_TEMPORAL_LOCAL_CHECKOUT_ACTIVITIES` dùng Local Activity cho các bước cập nhật cục bộ đã chọn. `ORDER_TEMPORAL_PARALLEL_RESERVE` cho chạy các reserve độc lập đồng thời có giới hạn và giữ đường xử lý bù khi thất bại. Biến thể được lưu trong input của workflow để các replay dùng cùng lựa chọn với lần chạy ban đầu. [Workflow](../../java/services/order-service/src/main/java/com/ecommerce/order/workflow/CheckoutWorkflowImpl.java) · [Workflow input](../../java/services/order-service/src/main/java/com/ecommerce/order/workflow/WorkflowInput.java)

Hai smoke `wire-smoke-a` và `wire-smoke-b` dùng cùng artifact và bật `respond-async` cùng long poll ở cả hai lượt. A tắt toàn bộ cờ tối ưu. B bật `LOCAL_CHECKOUT_ACTIVITIES` và `PARALLEL_RESERVE`, với `LOCAL_PAYMENT_READY` vẫn tắt vì biến thể gộp đã bao gồm bước đó. Mỗi lượt có 16/16 phiên thấy PAID. Ba history có voucher mỗi lượt cho kết quả sau.

| Chỉ số trên mỗi history mẫu | A | B |
|---|---:|---:|
| Activity task thông thường | 9 | 6 |
| Local Activity | 0 | 3 |
| Workflow task | 11 | 6 |

Smoke kiểm tra đường chạy thực tế và xác nhận giảm số task ở các history mẫu. Kích thước mẫu chỉ phù hợp để kiểm tra hành vi. Phiên benchmark chưa có cặp steady lặp lại để đo riêng mức tăng thông lượng của gói tối ưu nhẹ. Integration tests kiểm tra cả replay của đường cũ và đường mới, reserve song song, lỗi reserve và bù trừ. Telemetry được bật có chủ đích trong các lượt chẩn đoán sau. [Kiểm thử tối ưu](../../java/services/order-service/src/test/java/com/ecommerce/order/integration/CheckoutOptimizationsIT.java) · [Kiểm thử metrics](../../java/services/order-service/src/test/java/com/ecommerce/order/config/TemporalMetricsTest.java)

## Dữ liệu gốc

- Kết quả A/B 120 CCU nằm tại `.tools/checkout-payment-ready-ab-compat-20261129/results/payment-ready-ab.json`. Hai pilot 1.000 CCU dùng `results/ready-1000-{a,b}/` dưới `.tools/checkout-payment-ready-1000ccu-20261129/`.
- Cờ smoke ở `.tools/checkout-async-verify-20261130/.generated/wire-variants.json`. Số task lấy từ `results/wire-smoke-{a,b}/sampled-history-shapes.json` trong cùng thư mục. Các artifact này được lưu cục bộ trong `.tools/`.
