# Inventory readiness: phân rã độ trễ và so sánh 1 với 2 worker

## Thay đổi

Inventory ghi thời điểm claim và token riêng cho từng lần sở hữu task. Việc cập nhật availability,
ghi outbox và hoàn tất task cùng commit trong một giao dịch. Nếu lease hết hạn hoặc được thay, worker
cũ rollback giao dịch. Task còn mở có thể được claim lại.

Hai worker dùng chung một lô, mỗi worker xử lý từng SKU trong giao dịch riêng. Advisory lock theo
SKU tiếp tục tuần tự hóa ghi availability cho cùng SKU. Chọn mức song song bằng
`INVENTORY_WORKERS_READINESS_PARALLELISM=1|2`. Cấu hình trong nhánh mặc định 1.

Số task mở và tuổi task cũ nhất được lấy cùng mẫu backlog. Các timer tách vị trí chờ trước claim,
chờ trong lô sau claim, thời gian câu truy vấn claim và thời gian giao dịch xuất availability. Counter
ghi số hoàn tất, lỗi và lease đã cũ. [Vận hành Inventory](../inventory/operations.md#readiness-publication-queue)

## Pilot chẩn đoán

Pilot dùng Inventory trước thay đổi và Search 3 consumer của bước 4. Tại giây 55 đủ 25.000 đăng ký
readiness, còn 23.747 task mở. Trong 1.275 task đã xong vào thời điểm truy vấn cuối, p95 đợi claim
khoảng 48,7 giây và p95 từ claim đến hoàn tất khoảng 6,1 giây. Pilot suy ra mốc claim từ
`claimed_until` và TTL cố định 30 giây vì bản cũ chưa lưu timestamp claim. Task hoàn tất chưa phải
toàn bộ quần thể đang chờ.

Nhịp nghỉ hiện tại là 500 ms sau mỗi lô. Bài thử A/B giữ cố định nhịp này và batch 200, đồng thời
tăng công suất xử lý trong lô bằng cách đổi riêng số worker.

## Thiết kế A/B

- Cùng một JAR Inventory có instrumentation và fencing. Search dùng một replica, concurrency 3 và JAR
  đã dùng ở bước 4. Catalog fixture có 3 partition và stock topic có 1 partition. Mỗi lượt có group,
  topic riêng và 400 SKU làm nóng. Cùng 25.000 catalog event, khóa theo product ID, mục tiêu
  2.500 event/giây trong 10 giây và phân bố key như bước 4.
- Cùng tải Reserve từ client Order giả lập trên nhóm SKU riêng, 25 request/giây trong 60 giây.
  Đối chiếu p95/p99 với ngưỡng Reserve 200/500 ms. Theo dõi phản hồi lỗi, Hikari pending và mẫu
  backend PostgreSQL đang chờ lock.
- Đo backlog, tuổi task mở, số task hoàn tất, outbox chưa đánh sequence, Kafka stock và số SKU đang
  còn hàng từ API Search mặc định. Join event ID từ receipt Kafka với `published_event` ở PostgreSQL.
  Fixture bật PostgreSQL commit timestamp và Kafka `LogAppendTime` trên stock topic. Đọc định kỳ
  Elasticsearch realtime theo mẫu SKU để đối chiếu chính xác event ID. Số đo Kafka đến Elasticsearch
  là cận trên theo nhịp lấy mẫu. Tổng từ Search API phản ánh cả bước tạo product card.
- Dùng broker, Connect, PostgreSQL và Elasticsearch cô lập. Giới hạn CPU của fixture và kích thước
  heap giữ theo bước 4. Kết quả áp dụng cho workload local này.

## Kiểm thử hồi quy

`ReadinessPublisherIT` kiểm tra hai SKU thực sự được xử lý đồng thời, task được claim lại sau khi
lease hết hạn, worker cũ rollback khi token đã đổi, cùng lease được xử lý lại chỉ phát một fact,
và task của SKU đã thu hồi readiness hoàn tất mà không phát. Đăng ký revision mới phát được
snapshot hiện tại. Maven verify ghi nhận 105 test đạt và 1 test verifier Kafka được bỏ qua theo
điều kiện biến môi trường.

## Kết quả A/B

Mỗi lượt nhận đủ 25.000 Kafka ACK với tải thực đo 2.487–2.493 event/giây. Cả bốn lượt phân
bố cùng 8.394 / 8.227 / 8.379 record qua P0 / P1 / P2, commit đủ catalog sau 23–30 giây,
ghi đủ 25.000 readiness và trả HTTP 200 cho cả 1.500 Reserve request.

| Lượt | Worker | Task hoàn tất ở giây 180 | Task còn mở | SKU còn hàng trên Search | Reserve p95 / p99 (ms) |
|---|---:|---:|---:|---:|---:|
| 1 | 1 | 7.210 | 17.790 | 7.000 | 506 / 917 |
| 2 | 2 | 12.950 | 12.050 | 12.673 | 549 / 1.018 |
| 3 | 2 | 10.257 | 14.743 | 9.964 | 677 / 1.155 |
| 4 | 1 | 6.765 | 18.235 | 6.600 | 480 / 838 |

| Chặng, p95 qua từng lượt | 1 worker | 2 worker |
|---|---:|---:|
| Tạo task đến claim | 161,4–162,0 s | 154,2–155,2 s |
| Claim đến task hoàn tất | 3,5–4,0 s | 1,8–2,1 s |
| Task hoàn tất đến sequencer commit | 4,6–5,2 s | 3,0–3,4 s |
| Sequencer commit đến Kafka append | 348–517 ms | 410–422 ms |
| Kafka append đến Search realtime, cận trên theo nhịp lấy mẫu | 1,08 s | 1,06–1,18 s |

Thời gian từ tạo đến claim và từ claim đến hoàn tất tính trên task đã xong tại lần truy vấn cuối,
với 6.795–13.000 mẫu mỗi lượt. Do còn nhiều task mở, các p95 này chưa bao phủ toàn bộ 25.000 task.
Đối chiếu Kafka đến Elasticsearch dùng 43–72 SKU có event ID khớp mỗi lượt. Hikari pending và số
backend PostgreSQL chờ lock đều bằng 0 tại các mốc lấy mẫu. Các mẫu này chưa đủ để xác định nguyên
nhân của Reserve tail latency. Histogram phía Inventory cũng xác nhận Reserve vượt ngưỡng ở bốn lượt.
[Số liệu thô và SHA-256 của JAR](./inventory-readiness-queue-2026-12-03.json)

Lượt đối chứng Reserve chạy riêng ở 25 request/giây trong 60 giây, với cùng binary và 1 worker.
Cả 1.500 request trả HTTP 200, p95 **127 ms** và p99 **342 ms**, đều trong ngưỡng. Chênh lệch
xuất hiện khi chạy cùng burst catalog trong fixture này.

## Kết luận

Hai worker xử lý được nhiều task hơn ở cả hai lượt và đưa thêm SKU còn hàng lên Search trong cùng
cửa sổ 180 giây. Mốc 95% SKU chưa đạt trong cửa sổ quan sát ở cả hai cấu hình. Chờ claim chiếm phần
lớn độ trễ. Reserve vượt ngưỡng p95 200 ms và p99 500 ms trong toàn bộ phép đo hỗn hợp. Vì vậy cấu
hình mặc định giữ 1 worker và mức 2 dùng cho các lượt thử có kiểm soát.

## Tái lập

Fixture và log nằm trong `.tools/inventory-readiness-queue/` của worktree local. `high_load.py`
điều phối A/B, `mixed_reserve.py` phát Reserve, còn `visibility_probe.py` liên kết event ID với
mốc Kafka và Elasticsearch. Chạy trên fixture của bước 5 với JAR `inventory-step5.jar` và
`search-step4.jar`. Đặt `JAVA_HOME` tới JDK 21 và dùng Python có `kafka-python`, `requests`,
`pg8000` và `aiohttp`.

```powershell
docker compose -p inventory-readiness-step5 -f .tools/inventory-readiness-queue/compose.yaml up -d
$env:STEP5_INVENTORY_JAR = 'inventory-step5.jar'
python .tools/inventory-readiness-queue/high_load.py --prefix phase5 --rate 2500 --observe 180 --reserve-rate 25 --order 1 2 2 1
```

Chạy `visibility_probe.py` đồng thời với A/B từ một terminal khác để lấy latency theo event ID.
Lưu các tệp kết quả `phase5-*` sang thư mục khác trước khi lặp lại cùng tên. Driver chỉ chạy các
lượt chưa có kết quả. Maven verify chạy riêng để không tranh tài nguyên với bài đo.
