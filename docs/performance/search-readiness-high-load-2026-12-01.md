# Benchmark Search readiness ở tải 1.000 đến 10.000 event mỗi giây

Ngày đo 01/12/2026, múi giờ Asia/Bangkok.

## Kết quả chính

Ở mức 10.000 event/giây, Kafka nhận đủ **100.000 event mỗi lượt**. Sau 25 giây, bản đăng ký theo lô commit **19.493 event** theo trung vị, gấp **15,4 lần** bản gọi từng SKU. Bản tối ưu còn **80.507 record** chưa commit và **18.880 tác vụ phát tồn kho** chưa hoàn tất. Kết quả này đo khả năng nhận tải dồn và xử lý backlog của stack local. Thông lượng đưa SKU có hàng lên kết quả Search cần được đọc riêng ở khâu phát và áp dụng availability.

## Cấu hình và phương pháp

- So sánh hai bản đều đã sửa P1. Bản trước tối ưu gọi HTTP PUT cho từng SKU. Bản sau tối ưu gom tối đa 200 SKU trong một POST. Worktree là nhánh `codex/search-readiness-retry` trên nền `f2bd32c0`. [SHA-256 của bốn JAR và số liệu theo lượt](./search-readiness-high-load-2026-12-01.json)
- Dùng Kafka Confluent 7.6.0, Elasticsearch 8.11.0 với ICU, PostgreSQL 16 và Debezium 3.0.0.Final trên Docker Desktop cô lập. Máy đo có 16 luồng CPU và khoảng 15,2 GiB RAM. Elasticsearch được cấp 4 CPU. Kafka, PostgreSQL và Kafka Connect được cấp 2 CPU mỗi container. Search và Inventory mỗi service chạy một JVM Java 21 trên host, đặt `ActiveProcessorCount=4` và heap tối đa 768 MiB. Kafka dùng một broker và replication factor bằng 1. Catalog topic có ba partition và một consumer Search xử lý cả ba. `max.poll.records=500`.
- Java producer phát trực tiếp sự kiện catalog lên Kafka ở bốn mức 1.000, 2.500, 5.000, 10.000 event/giây. Mỗi lượt phát 10 giây rồi theo dõi đến khoảng giây thứ 25. Mỗi event tạo một Product với một SKU ACTIVE mới. PostgreSQL được seed sẵn bốn đơn vị khả dụng cho mỗi SKU. Tổng cộng có **740.000 event được broker xác nhận** trong 16 lượt đo. Product HTTP và đường nhận kho nằm ngoài phép đo.
- Mỗi mức tải có hai lượt cho mỗi bản, đổi thứ tự chạy giữa hai vòng. Trước mỗi lượt, Search đã trả đủ 400 SKU làm nóng. K6 phát 20 request/giây truy vấn tập 400 SKU đó để đo ảnh hưởng của indexing lên API đọc. Hai lượt lặp cuối dùng lại cùng Compose sau khi khởi động lại stack fixture. Các lần chuẩn bị bị timeout được chạy lại trước khi bơm dữ liệu đo.
- Kafka lag được tính theo log end offset trừ offset đã commit, sau khi loại các event làm nóng. Các số trong bảng là trung vị giữa hai lượt, trừ dải Kafka ACK và các cột đếm request k6. Mũi tên biểu thị **trước tối ưu → sau tối ưu**.

## Tiến độ xử lý catalog

| Tải đặt (event/giây) | Kafka ACK thực đo (event/giây) | Commit catalog/giây trong lúc bơm | Đã commit tại ~25 giây | Kafka lag tại ~25 giây |
|---:|---:|---:|---:|---:|
| 1.000 | 996,9–1.000,2 | 11,4 → 285,6 | 864,5 → 6.130 | 9.135,5 → 3.870 |
| 2.500 | 2.497,1–2.500,9 | 26,0 → 614,4 | 618 → 17.293,5 | 24.382 → 7.706,5 |
| 5.000 | 4.990,9–4.998,7 | 42,5 → 835,9 | 1.425 → 19.597 | 48.575 → 30.403 |
| 10.000 | 9.988,5–9.999,8 | 29,2 → 733,4 | 1.268,5 → 19.493 | 98.731,5 → 80.507 |

Ở mức 2.500 event/giây, một lượt bản tối ưu commit hết 25.000 event, lượt còn lại có lag 15.413 tại mốc 25 giây. Ở mức 10.000 event/giây, số event commit tại mốc 25 giây của bản tối ưu nằm trong khoảng **17.613–21.373**. Cả hai bản đều tích lag trong 10 giây bơm ở cả bốn mức tải. Lượt xả hết backlog ở mức 2.500 event/giây đạt mốc đó sau khi producer đã ngừng.

## HTTP readiness và trạng thái tồn kho

| Tải đặt (event/giây) | HTTP đăng ký trong cửa sổ đo | Tác vụ publish đang chờ | Event đã được Inventory đánh sequence | Product card đã có SKU còn hàng |
|---:|---:|---:|---:|---:|
| 1.000 | 1.001 → 43 | 245 → 5.451 | 601,5 → 826,5 | 415 → 173,5 |
| 2.500 | 850 → 105 | 261,5 → 16.621 | 505,5 → 584 | 405,5 → 448 |
| 5.000 | 1.597 → 121,5 | 502 → 19.255 | 1.048,5 → 600 | 848,5 → 600 |
| 10.000 | 1.685,5 → 121 | 494,5 → 18.880 | 1.080,5 → 545,5 | 898,5 → 480,5 |

Cột HTTP đếm các lời gọi đăng ký quan sát được trong cửa sổ 25 giây. Ba cột trạng thái được lấy ngay sau mẫu offset cuối. `Product card đã có SKU còn hàng` đếm theo SKU thử nghiệm trong `product_cards`, với `is_in_stock=true`. Mỗi Product trong tập thử nghiệm có duy nhất một SKU.

Ở mức 10.000 event/giây, các request đăng ký giảm từ **1.685,5 xuống 121**, trong lúc số catalog event được commit tăng lên. Lô lớn nhất đo được có **200 SKU**. Khi Search commit offset catalog, Inventory đã ghi readiness và tác vụ phát tồn kho. Tới cuối cửa sổ, 18.880 tác vụ của bản tối ưu vẫn đang chờ. Số card có SKU còn hàng là **480,5**, so với **898,5** ở bản gọi từng SKU. Chênh lệch tại mốc này thể hiện độ trễ ở phần sau của pipeline. Các lượt đo kết thúc ở mốc 25 giây nên số card này là tiến độ quan sát được tại thời điểm đó. [Readiness publisher của Inventory](../../java/services/inventory-service/src/main/java/com/ecommerce/inventory/worker/ReadinessPublisher.java)

## Ảnh hưởng đến API đọc

| Tải đặt (event/giây) | p99 đọc API (ms) | Request quan sát được | Request lỗi | Lượt phát bị k6 bỏ |
|---:|---:|---:|---:|---:|
| 1.000 | 2.821,0 → 1.606,8 | 900 → 922 | 13 → 0 | 101 → 38 |
| 2.500 | 297,8 → 842,7 | 930 → 993 | 0 → 0 | 0 → 8 |
| 5.000 | 435,9 → 110,0 | 997 → 1.001 | 0 → 0 | 3 → 0 |
| 10.000 | 96,2 → 173,8 | 1.000 → 1.000 | 0 → 0 | 0 → 0 |

K6 ghi nhận **13 lỗi trên 7.743 request đã quan sát**, cùng **150 lượt phát bị bỏ**. p99 được tính cho request quan sát được, theo trung vị của p99 từng lượt. Độ trễ đọc thay đổi theo từng mức tải và lượt đo. Các số này phản ánh truy vấn làm nóng chạy đồng thời với indexing trên Elasticsearch dùng chung.

## Dữ liệu kiểm tra

[JSON benchmark](./search-readiness-high-load-2026-12-01.json) lưu mỗi lượt đo, mốc offset và lag theo partition, phân vị xử lý batch của consumer, số request readiness, trạng thái publication và số liệu k6. Bốn JAR đã đóng băng, mã Java producer và fixture đo nằm trong `.tools/search-readiness-high-load-20261201/` trên workspace local.
