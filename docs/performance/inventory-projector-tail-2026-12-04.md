# Inventory → Search — giảm độ trễ commit của availability projector

Đo ngày 04/12/2026 trên nhánh `codex/inventory-readiness-queue`. Phép đo dùng môi trường Docker cục bộ và các SKU thử nghiệm.

## Phép đo

Mỗi lượt làm nóng ở 25 rồi 125 lệnh điều chỉnh tồn/giây. Lượt chính chạy 125 lệnh/giây, gồm 60 giây làm nóng và 900 giây steady. Driver luân phiên tồn 0 và 1 trên 40.000 SKU đã đăng ký ở Search. Hai lượt dùng một projector worker, giới hạn 2 CPU cho Inventory, 3 CPU cho PostgreSQL, Hikari tối đa 24 kết nối, cùng broker, CDC, Search và Elasticsearch. PostgreSQL chạy với `fsync=on`, `synchronous_commit=on`, `full_page_writes=on` và `wal_sync_method=fdatasync`.

Ngưỡng local là p95 ≤ 2 giây và p99 ≤ 5 giây từ lúc gửi lệnh đến lúc Elasticsearch realtime GET quan sát đúng bản cập nhật. Driver kiểm tra tải thực đạt, lỗi HTTP, backlog đầu và cuối cửa sổ, drain và số lượng event. Sau drain, phép đối soát so tập event ID giữa PostgreSQL và Kafka tap, tồn kho và trạng thái projection cuối của 40.000 SKU. Realtime GET đo khả năng đọc version mới qua API đó. Khả năng nhìn thấy bản cập nhật qua truy vấn Search còn phụ thuộc kỳ refresh của Elasticsearch.

PostgreSQL, Hikari, timer của projector và CPU cgroup được lấy mẫu khoảng mỗi giây. JFR ghi các lần projector chờ JDBC và connection pool, cùng GC và safepoint. PostgreSQL dùng commit timestamp để tách từng chặng. Lượt khởi chạy đầu dừng trước cửa sổ đo vì bộ thu đọc một JSON PostgreSQL nhiều dòng như từng bản ghi riêng. Bộ thu đã dùng JSON một dòng và chạy trong tiến trình riêng trước khi thu lại toàn bộ.

## Điểm nghẽn

Lượt 15 phút có đo chi tiết ghi p95/p99 đến Elasticsearch **9,447/13,197 giây**. Có 56 HTTP 503 và 346 lịch phát bị bỏ trong cửa sổ steady. Đối soát đạt cho toàn bộ 119.590 lệnh được chấp nhận tính cả warm-up, với 0 sai lệch tồn kho hoặc projection. p99 từ commit lệnh đến commit projector là **11,811 giây**. Ba chặng sau lần lượt là **228 ms**, **371 ms** và **268 ms** ở p99. Lượt bước 6 trước đó cũng có p99 lớn nhất ở cùng chặng. [Bài đo bước 6 ngày 03/12](./inventory-stock-sequencer-2026-12-03.md)

- **10:11:51.712 (UTC+7).** Dirty queue có 15 SKU với mục cũ nhất 0,166 giây khi đã có 6 phiên PostgreSQL chờ ở `COMMIT`. Từ lần lấy mẫu kế tiếp, cả 24 phiên commit của ứng dụng nhiều lần cùng chờ. Một phiên chờ `IO/WALSync` và các phiên khác chờ `LWLock/WALWrite`. Đây là các tín hiệu chờ trên đường ghi WAL xuống đĩa. [PostgreSQL 16 wait events](https://www.postgresql.org/docs/16/monitoring-stats.html#WAIT-EVENT-TABLE)
- Dirty queue đạt **1.604 SKU**, mục cũ nhất **15,76 giây**. Hikari có lúc dùng đủ 24 kết nối và đo được 160 yêu cầu đợi kết nối. PostgreSQL ghi nhận I/O pressure tới **840,5 ms** trong một khoảng lấy mẫu xấp xỉ một giây của đợt này.
- JFR ghi nhận lần chờ phản hồi PostgreSQL `COMMIT` dài nhất của projector là **2,28 giây** và lần đợi Hikari dài nhất là **1,21 giây**. Lần dừng GC dài nhất cả cửa sổ là **258 ms**. Các mẫu PostgreSQL trong cửa sổ steady ghi 0 phiên chờ loại `Lock` cho khóa giao dịch, dòng hoặc advisory lock. CPU Inventory tăng trong lúc xử lý dồn sau đợt chờ.
- Hai lượt `pg_test_fsync` tại cùng volume cho thời gian một lần ghi 8 KiB trung bình **1.137–1.219 µs** với `fdatasync` và **1.161–1.322 µs** với `open_datasync`. Kết quả trên volume này ủng hộ giữ phương thức hiện tại. [PostgreSQL 16 WAL configuration](https://www.postgresql.org/docs/16/wal-configuration.html)

Các mốc định vị phần nghẽn quan sát được tại commit WAL của PostgreSQL. Trong đợt nghẽn, các giao dịch giữ kết nối Hikari lâu hơn, projector claim và xử lý chậm lại, rồi dirty queue tăng trước khi sự kiện được tạo. Ghi nhận này chưa xác định tác nhân vật lý cụ thể trên ổ đĩa Docker Desktop.

## Thay đổi được thử

Projector gom tối đa 8 SKU đã claim thành một giao dịch. Mỗi SKU vẫn lấy advisory lock riêng theo thứ tự SKU. Các bước tính availability và ghi outbox đi trước bước hoàn tất dirty mark, để giới hạn thời gian giữ khóa hàng dirty dùng chung với đường ghi lệnh. Chỉ khi mọi token còn hợp lệ thì cả nhóm mới commit. Khi có token cũ hoặc SQL của một SKU chờ lock quá 50 ms, projector rollback cả nhóm và xử lý từng lease bằng đường cũ. Trạng thái, revision, outbox và kết quả xử lý dirty mark vẫn được commit cùng nhau.

Kiểm thử tích hợp kiểm tra hai event chung một transaction ID, dirty mark đến sau claim vẫn có thể được claim lại, và một token cũ trong nhóm không ghi được event hoặc sửa lease mới. SKU hợp lệ ở cùng nhóm vẫn hoàn tất sau lần xử lý riêng.


## Đối chiếu ba lượt 15 phút ở 125 lệnh/giây

| Chỉ số | Baseline, WAL chung đĩa ảo | Batch 8, WAL chung đĩa ảo | Batch 8, WAL riêng và tinh chỉnh |
|---|---:|---:|---:|
| Lệnh được chấp nhận/giây, steady | 124,551 | 124,908 | 124,272 |
| p95 từ gửi lệnh đến Elasticsearch realtime | 9,447 s | 2,510 s | 4,658 s |
| p99 từ gửi lệnh đến Elasticsearch realtime | 13,197 s | 6,462 s | 7,331 s |
| p99 từ commit lệnh đến commit projector | 11,811 s | 5,190 s | 6,058 s |
| Giao dịch projector tạo event / số event | 119.590 / 119.590 | 37.307 / 119.905 | 59.688 / 119.336 |
| Số dirty SKU cao nhất | 1.604 | 1.125 | 973 |
| HTTP 503 cả lượt | 56 | 82 | 131 |
| Lịch phát bị bỏ trong cửa sổ steady | 346 | 0 | 523 |
| Đối soát sau drain | Đạt | Đạt | Đạt |
| Gate 15 phút | Trượt | Trượt | Trượt |


Transaction ID được ghi nhận tại thời điểm tạo outbox ở fixture. Batch 8 giảm **68,9% số giao dịch projector trên một event**. p95 giảm **73,4%** và p99 giảm **51,0%** qua hai lượt, nhưng WAL vẫn có các đợt chờ. Cả 82 HTTP 503 và hai mốc độ trễ vẫn làm lượt Batch 8 trượt gate. Đỉnh I/O pressure của PostgreSQL ở lượt Batch 8 lên khoảng 949 ms trong một khoảng lấy mẫu xấp xỉ một giây. Đây là căn cứ cho thử nghiệm tách WAL sang đĩa ảo bền vững riêng.


## Thử nghiệm lưu trữ WAL

Bản sao fixture giữ nguyên dữ liệu và replication slot. PostgreSQL đọc dữ liệu từ thiết bị ext4 /dev/sdd của Docker Desktop và ghi WAL sang thiết bị ext4 /dev/sdf của Ubuntu WSL. Hai thiết bị ảo dùng chung một SSD vật lý. Lần gắn ban đầu báo tmpfs khi Ubuntu đã dừng. Lượt đó bị hủy trước khi phát tải. Thiết bị ext4 được xác nhận bên trong container trước khi chạy lại. [Docker Desktop và hệ thống tệp WSL](https://docs.docker.com/desktop/features/wsl/best-practices/)

Chỉ đổi vị trí WAL vẫn tái hiện sự cố. Lúc **11:04:26.766 (UTC+7)**, dirty queue có 3 SKU khi 24 phiên commit chờ WAL. Dirty queue sau đó đạt 517 SKU, mục cũ nhất 8,91 giây. Driver đã ghi 283 lỗi trong những giây đầu quanh ranh giới warm-up và steady. Lượt này dừng sớm vì không còn khả năng qua gate. Dữ liệu của lượt dừng sớm dùng cho chẩn đoán.

Ở lượt tiếp theo, cùng bản Batch 8 và volume WAL ext4 riêng, PostgreSQL thử LZ4 cho ảnh toàn trang trong WAL và group commit với commit_delay = 600 µs, commit_siblings = 1. Hai phép đo fdatasync trên đường ghi ban đầu cho trung bình xấp xỉ 1,2 ms mỗi lần đồng bộ một lần ghi 8 KiB. PostgreSQL khuyến nghị dùng một nửa thời gian trung bình đó làm trị số khởi đầu khi thử commit_delay. Lượt mới cũng bật track_wal_io_timing để đo thời gian ghi và đồng bộ WAL. [PostgreSQL 16 WAL configuration](https://www.postgresql.org/docs/16/wal-configuration.html)


Trong lượt có LZ4 và group commit, bộ đếm ghi và đọc của Windows cho thấy chờ I/O ở tầng ổ vật lý trùng thời điểm PostgreSQL chờ WAL.

| Mẫu Windows, UTC+7 | Độ trễ ghi trung bình | Độ trễ đọc trung bình | Yêu cầu I/O đang xếp hàng |
|---|---:|---:|---:|
| 11:14:03.028 | 0,69 ms | 0,81 ms | 3 |
| 11:14:05.055 | 54,37 ms | 46,92 ms | 4 |
| 11:14:13.156 | 0,63 ms | 0,67 ms | 0 |
| 11:17:32.154 | 375,47 ms | 373,93 ms | 25 |

PostgreSQL lại có cùng nhóm wait event WALSync/WALWrite khi dirty queue tăng. Hai phân vùng Windows và hai thiết bị ext4 của fixture dùng chung một SSD NVMe. Các bộ đếm I/O theo tiến trình của Windows cũng gồm I/O ngoài đĩa, nên các mẫu này chưa định danh được tiến trình hoặc tác nhân vật lý tạo ra đợt trễ.


Lượt tinh chỉnh dùng khoảng 1,186 GB WAL trong 899 giây lấy mẫu so với 1,267 GB của lượt Batch 8 trên WAL chung đĩa ảo, giảm khoảng 6,4%. Cùng lúc, số lượt đồng bộ WAL là 197.530 so với 178.572, tăng khoảng 10,6%. Đây là so sánh giữa các lượt nối tiếp trên cùng fixture đã tích lũy thêm dữ liệu, nên chưa tách riêng hiệu ứng của LZ4, group commit và kích thước dữ liệu. Cấu hình tinh chỉnh chưa qua ngưỡng và không được áp dụng vào cấu hình triển khai. Batch 8 tiếp tục là chế độ opt-in để kiểm chứng lại trên hạ tầng lưu trữ phù hợp.

Cả ba lượt đủ 15 phút đối soát đúng tồn kho và projection của 40.000 SKU, với tập ID sự kiện PostgreSQL trùng Kafka tap. Kiểm thử Maven ghi nhận 111 đạt, một kiểm thử Kafka tích hợp cần bật riêng đã được bỏ qua.


## Kiểm tra Reserve có tải catalog đồng thời

Bài mixed chạy 1.500 yêu cầu Reserve ở 25 lệnh/giây trong khi producer phát 25.000 event catalog. Producer đạt khoảng 2.498 event/giây trong burst. PostgreSQL dùng cùng cấu hình WAL ext4 riêng, LZ4 và group commit đã đo ở lượt cuối. Có **1.500 HTTP 200**. Độ trễ Reserve là **p95 273,28 ms** và **p99 865,20 ms**, trượt cả hai ngưỡng 200/500 ms. Lượt bước 6 trước có p95/p99 167,69/481,28 ms. So sánh này gồm biến động I/O giữa hai lượt đo local. [Bài đo bước 6 ngày 03/12](./inventory-stock-sequencer-2026-12-03.md)

## Trạng thái bước 6

Bước 6 còn mở. Bản gom commit đã giảm số giao dịch projector trên mỗi event và qua kiểm thử tính đúng đắn. Cả ba lượt 15 phút đều vượt ngưỡng độ trễ, đồng thời bài mixed trên cấu hình tinh chỉnh trượt ngưỡng Reserve. Máy chạy benchmark chỉ có một thiết bị lưu trữ vật lý và môi trường hiện tại chỉ có Kubernetes context Docker Desktop. Phép xác nhận còn thiếu là benchmark 125 lệnh/giây và mixed Reserve trên một thiết bị WAL bền vững vật lý độc lập hoặc staging có storage tương đương và đo được độ trễ I/O. Quyết định chuyển bước 7 phụ thuộc vào hai kết quả đó.

Tệp tổng hợp gồm ngưỡng đo, kết quả đối soát, dấu vết từng chặng và SHA-256 của JAR. Dữ liệu thô của các lượt stock nằm trong .tools/projector-tail-step6 trên cùng worktree. [JSON kiểm chứng](./inventory-projector-tail-2026-12-04.json)

