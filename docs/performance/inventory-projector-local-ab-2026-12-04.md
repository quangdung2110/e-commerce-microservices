# Inventory projector — đối chứng local 1 và 8 SKU mỗi commit

Phép đối chứng ngày 04/12/2026 chạy trên nhánh codex/inventory-readiness-queue, cùng bản Inventory JAR SHA-256 611edeb2669ba16939166be86f925a7821156dcaabb39d0411f430ab5d99cf60. Hai cấu hình đo local dùng cùng Search JAR, một projector worker, Hikari tối đa 24 kết nối, cùng image, giới hạn tài nguyên và cách khởi tạo 40.000 SKU Inventory. Mỗi lượt có bộ dữ liệu và volume Docker mới. Tham số ứng dụng duy nhất đổi là số SKU tối đa trong một giao dịch projector, lần lượt 1 và 8. Khi ít việc, worker xử lý số SKU hiện có.

PostgreSQL dùng fsync, synchronous_commit và full_page_writes bật, fdatasync, wal_compression tắt và commit_delay bằng 0 ở cả hai lượt. Hai lượt đo kho giữ nhịp đặt 125 lệnh/giây trong 900 giây, sau 60 giây warm-up. Bài Reserve riêng dùng tải đặt 25 lệnh/giây trong khi producer phát 25.000 event catalog ở tải đặt 2.500 event/giây. Các bài Reserve dùng cùng hai cấu hình projector và một fixture mixed mới cho mỗi lượt.

Bài này chỉ chạy trên lưu trữ hiện có. C: và D: là hai phân vùng của cùng một SSD NVMe. Hai ô cần WAL trên lưu trữ vật lý độc lập được hoãn theo lựa chọn đo local trước. Hai lượt local chạy nối tiếp nên mức độ tranh chấp I/O của Windows có thể khác nhau giữa các lượt.

## Kiểm tra nhịp đo

Trong lượt sơ bộ chạy driver trong Docker, 899 giây theo đồng hồ đơn điệu của driver tương ứng 979,38 giây thực. Throughput chấp nhận theo thời gian thực là khoảng 113,93 lệnh/giây. Thử dùng giờ UTC ngay trong container gặp các bước nhảy khoảng 2,6 giây. Lượt sơ bộ và lượt làm nóng bị ảnh hưởng được loại khỏi đối chứng chính. Dữ liệu cũ của đợt đo sáng cùng ngày có tỉ lệ hai đồng hồ xấp xỉ 1.

Driver đối chứng chạy trực tiếp trên Windows qua các cổng loopback của fixture. Kiểm tra 10 giây cho tỉ lệ thời gian UTC trên đồng hồ đơn điệu native bằng 1,000028. Cả hai lượt chính dùng cùng driver này. Tệp ID do JVM Windows ghi dùng CRLF. Bộ đối soát chấp nhận cả LF và CRLF, rồi băm tập ID đã sắp xếp. Chạy kiểm tra lại trên lượt làm nóng đầu xác nhận khớp đủ 1.125 ID.

Độ trễ và nhịp phát đầu cuối được đo trên driver Windows. Các mốc từng chặng có dữ liệu từ đồng hồ trong VM, nên báo cáo dùng lượt chờ WAL và số transaction ID để đối chiếu nguyên nhân. Ngưỡng Inventory là p95 không quá 2 giây và p99 không quá 5 giây đến Elasticsearch realtime GET, cùng điều kiện đủ tải và không có lỗi HTTP. Ngưỡng Reserve là p95 không quá 200 ms và p99 không quá 500 ms.

## Inventory → Search

| Chỉ số | 1 SKU mỗi commit | Tối đa 8 SKU mỗi commit |
|---|---:|---:|
| Nhịp thử theo driver Windows, lệnh/giây | 124,59 | 124,96 |
| Lệnh được chấp nhận/giây trong cửa sổ steady | 124,40 | 124,66 |
| p50 đến Elasticsearch realtime | 0,652 s | 0,634 s |
| p95 đến Elasticsearch realtime | 6,220 s | 4,543 s |
| p99 đến Elasticsearch realtime | 8,504 s | 6,501 s |
| HTTP 503 cả lượt | 168 | 290 |
| Lịch phát bị bỏ trong cửa sổ steady | 368 | 38 |
| Giao dịch projector / event đã đối soát | 119.450 / 119.450 | 19.555 / 119.631 |
| Số lần đồng bộ WAL, theo pg_stat_wal | 207.868 | 125.884 |
| Dung lượng WAL phát sinh | 1.164 MB | 1.161 MB |
| Đỉnh dirty SKU | 1.120 | 914 |
| Đối soát ID, tồn kho và projection sau drain | Đạt | Đạt |
| Gate 15 phút | Trượt | Trượt |

Gom commit giảm **83,7% số giao dịch projector trên mỗi event** và **39,4% số lần PostgreSQL đồng bộ WAL** trong hai cửa sổ lấy mẫu gần như cùng độ dài. Tổng byte WAL chỉ giảm khoảng 0,3%. Phép đo xác nhận thay đổi thiết kế giảm số lần đồng bộ, trong khi lượng dữ liệu WAL phát sinh tương đương. p95 và p99 đầu cuối giảm lần lượt **27,0% và 23,6%** giữa hai lượt.

Hai lượt đều khớp tập event ID PostgreSQL và Kafka, khớp tồn kho và projection của 40.000 SKU, rồi xả hết dirty queue và outbox chưa cấp sequence. HTTP 503 và lịch driver bị bỏ được ghi riêng với số lệnh đã chấp nhận. Lượt 8 SKU trượt thêm kiểm tra xu hướng backlog.

Ở cấu hình 8 SKU, mẫu gần **20:12:48 UTC+7** vẫn có 24 phiên commit chờ WAL khi hàng dirty mới có 41 SKU. Có **69 mẫu** với ít nhất 12 phiên commit chờ WAL, so với **41 mẫu** ở lượt 1 SKU. Bộ đếm ổ đĩa Windows có độ trễ ghi trung bình theo mẫu một giây cao hơn 10 ms trong 98 mẫu của lượt 8 SKU và 59 mẫu của lượt 1 SKU. Đây là hai cửa sổ I/O khác nhau, nên chênh lệch độ trễ đầu cuối và HTTP 503 giữa hai lượt chưa thể quy toàn bộ cho cấu hình gom commit.

## Reserve có tải catalog đồng thời

| Chỉ số | 1 SKU mỗi commit | Tối đa 8 SKU mỗi commit |
|---|---:|---:|
| HTTP 200 | 1.500 / 1.500 | 1.500 / 1.500 |
| p95 Reserve | 66,96 ms | 76,19 ms |
| p99 Reserve | 101,46 ms | 268,71 ms |
| Gate Reserve 200/500 ms | Đạt | Đạt |

Mỗi lượt phát đủ 25.000 event catalog và ghi nhận đã xả tải. Lượt 8 SKU còn nằm trong ngưỡng Reserve, với độ trễ đuôi cao hơn trong cặp đo này.

## Trạng thái bước 6

Đã hoàn tất hai ô trên lưu trữ local. Gom commit giảm rõ rệt áp lực đồng bộ WAL. Các đợt chờ WAL vẫn xuất hiện ở cả hai cấu hình và cả hai trượt ngưỡng Inventory → Search. Batch 8 tiếp tục là cấu hình opt-in. Bước 6 còn mở và chưa chuyển bước 7.

Hai ô trên lưu trữ độc lập được hoãn. Cần chính cùng bản Inventory, dữ liệu khởi tạo, tải và cấu hình độ bền để tách tác động của I/O khỏi tác động của gom commit. Dữ liệu thô nằm trong .tools/projector-factorial-local và .tools/projector-factorial-mixed. [JSON kiểm chứng đối chứng local](./inventory-projector-local-ab-2026-12-04.json)

