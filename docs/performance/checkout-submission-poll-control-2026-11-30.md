# Benchmark giãn polling Checkout khi Order đang chuẩn bị

Ở 600 CCU, giãn polling giảm **78,7% lượt bị bulkhead `order_wait` từ chối trên mỗi submission được chấp nhận**. Mức giảm chưa đạt ngưỡng 80%. p99 hiển thị Ready gần như giữ nguyên và cả hai lượt vẫn trượt SLO Ready. Cấu hình `CHECKOUT_SUBMISSION_POLL_CONTROL_ENABLED` mặc định tắt.

## A/B tại 600 CCU

Hai lượt `poll-a-600` và `poll-b-600` dùng cùng JAR, Checkout và Temporal mỗi dịch vụ 2 vCPU, workload `journey`, voucher cho nửa số phiên và long poll bật. Checkout JAR có SHA-256 `e93bbb9b7e6722d3…`, Order JAR `3aeddd988730626c…`. Gateway giữ quota riêng GET submission ở 1.000 request/s và burst 1.500 trong cả hai lượt. Ramp 120 giây, settle 30 giây, steady 45 giây. A dùng polling cũ. B bật receipt và khoảng cách probe theo token ở Checkout cùng `adaptivePoll=true` ở generator để tôn trọng `Retry-After`. Kết quả đo gộp cả hai thay đổi.

| Chỉ số | A | B |
|---|---:|---:|
| Submission được chấp nhận, toàn lượt | 1.412 | 1.469 |
| `order_wait` bị từ chối, toàn lượt | 10.671 | 2.362 |
| `order_wait` bị từ chối / submission được chấp nhận | 7,56 | 1,61 |
| p99 DB Ready → client thấy Ready, toàn lượt | 39,21 s | 38,39 s |
| p99 client Ready, cohort steady | 75,45 s | 72,74 s |
| Client thấy PAID trong cửa sổ steady | 374 | 401 |
| Client-visible PAID/s trong cửa sổ steady | 8,31 | 8,91 |
| Client thấy PAID / PAID trong DB, toàn lượt | 1.412 / 1.412 | 1.469 / 1.469 |
| HTTP 429 / 503 trên GET submission | 0 / 0 | 0 / 0 |
| Đối soát / chưa giải quyết | Đạt / 0 | Đạt / 0 |

Các lượt bị bulkhead từ chối là số đếm nội bộ tại Checkout và có thể xảy ra dù client vẫn nhận `202`. Checkout lưu receipt khi Order xác nhận, dùng Lua giới hạn probe đồng thời trên cùng token và trả thông tin chờ khi đang quá tải. Trong lần thử này, thông lượng steady tăng 7,2% trên một cặp đo. Độ trễ quan sát Ready giảm 0,82 giây ở p99, vì vậy chưa đủ cơ sở kết luận tính năng cải thiện thông lượng ổn định hoặc đạt SLO p99 Ready 15 giây. [Lua probe](../../java/services/checkout-service/src/main/resources/lua/submission_probe.lua) · [Kiểm thử Checkout](../../java/services/checkout-service/src/test/java/com/ecommerce/checkout/SubmitApiTest.java)

## Lượt nhắm 1.000 CCU

| Lượt | Temporal | CCU đỉnh | Client thấy PAID / phiên | PAID trong DB | Kết quả đối soát |
|---|---:|---:|---:|---:|---|
| A, polling cũ | 2 vCPU | 399 | 349/418 | 349 | Đạt, 0 chưa giải quyết |
| B, giãn polling | 2 vCPU | 440 | 439/459 | 439 | Đạt, 0 chưa giải quyết |
| C, giãn polling | 4 vCPU | 1.000 | 1.424/1.564 | 1.563 | Trượt, 1 chưa giải quyết |

A và B dừng khi đang lên tải, với 0 phiên bắt đầu trong steady. C giữ ít nhất 95% CCU mục tiêu trong cửa sổ đo, nhưng vẫn chạm ngưỡng dừng lỗi. Tại C có 333 client-visible PAID trong 60 giây steady (5,55/s) và p99 Ready 103,52 giây trên 333 mẫu có Ready thuộc cohort steady. C thay cả ngân sách CPU Temporal so với A, nên 1.000 CCU ở đây là kết quả chẩn đoán của cấu hình tải, chưa đạt tiêu chí chấp nhận.

## Dữ liệu gốc

- `.tools/checkout-poll-control-20261130/.generated/poll-control-matched-600.json` chứa cặp 600 CCU, delta counter của Checkout, hash và phân rã latency.
- `.tools/checkout-poll-control-20261130/.generated/poll-control-results.json` chứa ba lượt nhắm 1.000 CCU. `results/<run>/journey-summary.json` chứa cửa sổ đo và verdict. Các artifact được lưu cục bộ trong `.tools/`.
