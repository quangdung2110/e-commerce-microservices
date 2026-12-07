# Bước 6. Inventory stock adjustment và export sequencer

## Thay đổi

Export sequencer gán sequence, chèn `published_event` và cập nhật `outbox_event` trong một câu SQL
cho mỗi lô. Trước đó Java gọi PostgreSQL ba lần cho mỗi event để lấy sequence, chèn và cập nhật.
Câu SQL khóa tối đa một lô theo `outbox_id`, cấp sequence theo thứ tự đó, rồi chèn theo sequence.
`RETURNING` chuyển đúng các event đã chèn sang bước cập nhật nguồn trong cùng giao dịch.
Sequencer vẫn giữ một lease và kiểm tra fencing token dưới khóa trong giao dịch. [PostgreSQL 16](https://www.postgresql.org/docs/16/queries-with.html#QUERIES-WITH-MODIFYING)

Phép đo ban đầu ở 125 lệnh/giây cho thấy p99 từ commit lệnh đến projector commit là 25,14 giây,
trong khi từ projector commit đến sequencer commit là 348 ms. Vì vậy có thêm biến thể thứ hai.
Projector gom kiểm tra hàng còn bán được, đọc trạng thái trước đó và ghi trạng thái sau đánh giá
trong một câu SQL. Advisory lock theo SKU, quy tắc warehouse và điều kiện phát availability
theo readiness vẫn được áp dụng. Số revision chỉ tăng khi giá trị tồn kho đổi.

Các ca tích hợp mới kiểm tra giới hạn lô và thứ tự, rollback cả lô khi insert lỗi, token cũ sau khi
lease đổi chủ và quy tắc revision khi projector cập nhật thời điểm đánh giá. Các ca hiện có về
availability export và readiness cũng nằm trong bộ kiểm tra.

## Phương pháp

- Nhánh `codex/inventory-readiness-queue` tại `e795b26f`. Binary baseline là Inventory từ bước 5.
  Biến thể sequencer chỉ thêm câu SQL theo lô. Biến thể kết hợp thêm câu SQL đánh giá availability.
  Dùng cùng binary Search từ bước 4, một partition stock, một projector worker và một readiness
  worker cho bài stock adjustment.
- Driver phát lệnh mở vòng lặp lên endpoint điều chỉnh tồn kho trong mạng Docker riêng. Tập
  40.000 SKU luân phiên tồn 0 và 1. Driver ghi lệnh được lên lịch, đã gửi, bị bỏ lịch,
  kết quả HTTP và lệnh hoàn thành trong cửa sổ steady. Mỗi lượt cho phép tối đa 1.024 HTTP request
  đang xử lý. Mức đặt là tải đầu vào của driver.
- Hai cấu hình đi qua cùng các mức tải. Cửa sổ thăm dò là 120 giây ở 125 lệnh/giây, 40 giây ở
  500 lệnh/giây và 20 giây ở 1.200 và 1.500 lệnh/giây. Có warm-up và cửa sổ xả riêng.
- Baseline và biến thể sequencer dùng cùng fixture khởi tạo sạch. Hai binary tối ưu còn được
  so ở 125 lệnh/giây sau lượt làm nóng riêng ở 25 lệnh/giây. Biến thể kết hợp dùng DB đã được làm
  nóng từ lượt trước, còn Inventory restart khi đổi binary. Lượt 15 phút và burst trần 4.096
  request đang chờ được báo riêng.
- Các mốc trace dùng PostgreSQL commit timestamp cho stock movement, outbox của projector và
  `published_event`, Kafka `LogAppendTime`, offset commit quan sát được và Elasticsearch realtime
  GET theo đúng event ID. Fixture lưu XID tạo outbox trong một cột riêng để truy lại commit ban đầu.
  Số đo Elasticsearch là cận trên theo nhịp lấy mẫu.
- Đối soát lệnh được chấp nhận với stock movement. So ID event PostgreSQL với Kafka, rồi đối chiếu
  trạng thái tồn, revision và ID event cuối ở Search. Dùng `pg_stat_statements` để đếm số lần gọi
  các nhóm SQL của sequencer.

Ngưỡng của bài local ở 125 lệnh/giây là p95 2 giây và p99 5 giây đến Elasticsearch, giữ đủ tải,
xả backlog và đối soát đúng. Các mức tải cao dùng để tìm giới hạn của cấu hình fixture.

## Bậc tải đối chiếu baseline và sequencer

| Tải đặt, lệnh/s | Binary | Gửi thực, lệnh/s | API hoàn thành/s | Kafka tap, event/s | p99 đến Elasticsearch (giây) | Xả sau khi ngừng phát (giây) |
|---:|---|---:|---:|---:|---:|---:|
| 125 | Baseline | 125,0 | 125,0 | 152,7 | 26,40 | 0,8 |
| 125 | Sequencer | 125,0 | 125,0 | 153,6 | 30,88 | 0,6 |
| 500 | Baseline | 499,7 | 499,5 | 84,9 | 85,11 | 85,9 |
| 500 | Sequencer | 493,0 | 492,8 | 30,3 | 101,67 | 102,5 |
| 1.200 | Baseline | 635,8 | 585,4 | 13,8 | 73,59 | 73,7 |
| 1.200 | Sequencer | 523,6 | 472,5 | 8,6 | 62,99 | 63,9 |
| 1.500 | Baseline | 639,9 | 589,2 | 11,7 | 69,23 | 69,4 |
| 1.500 | Sequencer | 592,4 | 542,0 | 12,1 | 70,93 | 71,3 |

Ba cột tốc độ dùng cùng cửa sổ steady. Kafka tap có thể quan sát cả event của warm-up trong cửa sổ
này. Ở 1.200 và 1.500, driver đụng trần 1.024 request đang chờ, vì vậy cột gửi thực thấp hơn tải đặt.
Tám lượt đều đối soát đúng sau khi xả. Các mức quá tải có cửa sổ ngắn hơn và số lệnh được chấp nhận
khác nhau, nên p99 giữa các mức chỉ mô tả từng lượt.

Ở lượt 125 đầu, baseline thực hiện 55.719 lượt gọi SQL cho 18.573 event. Biến thể sequencer thực hiện
670 câu SQL theo lô cho 18.620 event. P99 riêng từ projector commit đến sequencer commit giảm từ
348 xuống 219 ms. P99 từ commit lệnh đến projector vẫn ở 25,14–30,37 giây trong hai lượt đầu.
Đây là lý do thử thêm tối ưu cho projector.

## Đối chiếu 125 lệnh/giây sau khi làm nóng

| Binary, cửa sổ 120 giây | API hoàn thành/s | p95 / p99 đến Elasticsearch | p99 commit lệnh đến projector | Gate |
|---|---:|---:|---:|---|
| Sequencer | 124,99 | 704 / 764 ms | 211 ms | Đạt |
| Sequencer + projector | 124,99 | 773 / 1.155 ms | 464 ms | Đạt |

Cả hai lượt đã làm nóng đều qua gate và đối soát đủ. Thay đổi projector giảm lượt truy cập
PostgreSQL cho mỗi lần tính lại, nhưng lượt đối chiếu này chưa cho thấy cải thiện p99 đầu cuối.
Các lượt đầu sau khởi động và các lượt đã làm nóng có điều kiện khác nhau. Chênh lệch giữa chúng
bao gồm hiệu ứng làm nóng và backlog có từ trước cửa sổ steady.

## Lượt 125 lệnh/giây trong 15 phút

Biến thể kết hợp ghi nhận **124,999 lệnh hoàn thành/giây** và **125,024 event Kafka tap/giây**
trong 900 giây đo. Không bỏ lịch trong cửa sổ steady và không có lỗi HTTP. Lượt làm nóng bỏ
11 lịch. Cả **119.989** lệnh được chấp nhận trong lượt, gồm warm-up, khớp stock movement và
ID event bên PostgreSQL/Kafka. Trạng thái tồn và projection cuối cũng khớp. Xả sau khi ngừng phát
trong khoảng 0,8 giây.

| Chặng | p95 | p99 |
|---|---:|---:|
| Commit lệnh đến projector commit | 2.605 ms | 6.721 ms |
| Projector commit đến sequencer commit | 207 ms | 222 ms |
| Sequencer commit đến Kafka append | 337 ms | 384 ms |
| Kafka append đến Elasticsearch realtime | 236 ms | 275 ms |
| Gửi lệnh đến Elasticsearch realtime | 3.104 ms | 7.285 ms |

Phép đo liên kết đủ 18.750 mẫu đến các mốc trên. Có lúc 1.181 lệnh đã được chấp nhận còn chờ Kafka
tap, trong khi committed lag của Search tại thời điểm đó bằng 0. Trong mẫu gần nhất, dirty queue
có 1.002 SKU và tuổi mục cũ nhất 8,64 giây, còn hàng đợi chưa đánh sequence bằng 0. Gate về
độ trễ và xu hướng backlog trượt. Số đo định vị được đợt trễ ở trước projector commit. Các mẫu
chưa đủ để xác định nguyên nhân chính xác của lần tăng hàng đợi.

## Tải cao trên biến thể kết hợp

| Tải đặt, lệnh/s | Cửa sổ steady | Trần in-flight | Gửi thực, lệnh/s | API hoàn thành/s | Kafka tap, event/s | p99 đến Elasticsearch |
|---:|---:|---:|---:|---:|---:|---:|
| 1.500 | 20 giây | 1.024 | 582,5 | 531,3 | 10,0 | 80,76 giây |
| 1.200 | 8 giây | 4.096 | 788,1 | 311,9 | 6,5 | 40,44 giây |

Tại bậc 1.500, driver bỏ 17.794 lịch do trần in-flight trong cửa sổ steady. Burst 1.200 có một
khoảng lấy mẫu một giây gửi thực khoảng **1.187 lệnh**, nhưng trung bình cả cửa sổ là 788,1 lệnh/s.
Burst này bỏ 3.181 lịch do driver trễ và không chạm trần in-flight. Cả hai lượt đối soát đúng các
lệnh được chấp nhận sau khi xả. Kết quả ghi nhận quá tải và chưa xác nhận khả năng phục vụ bền vững
ở mức trên 1.000 lệnh/giây.

## Kiểm tra lại burst catalog và Reserve

Bản kết hợp chạy lại phương pháp bước 5 với một readiness worker, ba consumer Search, 25.000
catalog event phát ở 2.499 event/giây thực đo và 25 Reserve request/giây trong 60 giây. Cả
1.500 request Reserve trả HTTP 200. P95/p99 đo từ driver là **168 / 481 ms**, đạt ngưỡng 200/500 ms
trong lượt này. Ở giây 180, **12.784 SKU** còn hàng đã hiển thị và **12.100** task availability
còn chờ. Kết quả này là một lượt kiểm tra lại. Gate riêng của lượt stock adjustment 15 phút vẫn trượt.

## Kiểm thử và dữ liệu chạy lại

`mvn verify` cho bản kết hợp chạy 110 test, 109 đạt và một test Kafka verifier opt-in được bỏ qua.
Fixture tích hợp dùng Kafka và Debezium thật để đối soát stock event trong các lượt tải.

[JSON tổng hợp, gate, kết quả đối soát và SHA-256 của JAR](./inventory-stock-sequencer-2026-12-03.json).
Giữ log và dữ liệu theo từng mẫu trong `.tools/inventory-stock-step6/results/` của worktree.
Mỗi thư mục lượt có `timeline.jsonl`, `resources.jsonl`, `stage-trace.json`, `sequencer-sql.json`
và `reconciliation.json`. Fixture chạy Java 21, Kafka Confluent 7.5.0, PostgreSQL 16,
Debezium 3.0.0.Final và Elasticsearch 8.11.0 có ICU, với SCRAM/ACL và một broker.
Giới hạn CPU lần lượt là Inventory 2, Search 2, PostgreSQL 3, Kafka 2, Connect 1,
Elasticsearch 4 và driver 3.

`run-candidate.ps1` và `run-final-probes.ps1` trong thư mục fixture lưu lệnh dựng lại các lượt
sau baseline. Các binary đã đóng băng ở `artifacts/`. Dùng tên lượt mới khi tái lập để giữ
nguyên dữ liệu thô. Ca đo bắt đầu tối 03/12 và kết thúc ngày 04/12 theo UTC+7.
