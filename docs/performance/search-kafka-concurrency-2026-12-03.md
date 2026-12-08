# Kiểm chứng concurrency của Search Kafka ngày 03/12/2026

## Cấu hình và phạm vi

- Nhánh `codex/search-kafka-concurrency` từ `origin/main` tại `e795b26f`. Hai factory của Search và Product lấy giá trị từ `spring.kafka.listener.concurrency`. Bài đo Search dùng cùng JAR Search và Inventory cho cả hai mức concurrency.
- Fixture Docker Desktop dùng một broker Confluent Kafka 7.6.0, Elasticsearch 8.11.0 với ICU, PostgreSQL 16 và Debezium 3.0.0.Final. Kafka, PostgreSQL và Connect có giới hạn 2 CPU. Elasticsearch có 4 CPU. Một JVM Search và một JVM Inventory chạy trên host với `ActiveProcessorCount=4` và heap tối đa 768 MiB cho mỗi service.
- Chỉ topic catalog của phép đo có ba partition. Stock và các topic Search còn lại trong fixture có một partition. Giữ `max.poll.records=500` trên mỗi consumer, nguyên dữ liệu, tài nguyên và cấu hình publisher của Inventory. Kafka CLI xác nhận một consumer giữ cả ba partition ở mức 1. Ba consumer mỗi bên giữ một partition ở mức 3.
- Mỗi lượt làm nóng bằng 400 SKU đã hiển thị, sau đó phát 25.000 catalog event cho 25.000 SKU đã seed tồn kho, với khóa Kafka theo product ID. Producer đợi ACK của đủ 25.000 record. Giữ cùng tập key qua các lượt, mỗi lượt dùng topic và group riêng. Chạy bốn lượt theo thứ tự 1, 3, 3, 1 với mức phát 2.500 event/giây trong 10 giây, rồi theo dõi đến giây 180.
- Lag là log end trừ offset đã commit, lấy theo từng partition. Tuổi quan sát commit và hiển thị là cận trên theo nhịp lấy mẫu. Phép thử dùng cả số card có SKU còn hàng trong Elasticsearch lẫn `total_products` từ `/api/v2/search/products?q=loadcluster` với bộ lọc tồn kho mặc định. Hai số có thể chênh trong một mẫu vì các truy vấn chạy nối tiếp. SQL đo số readiness đang hiệu lực, số tác vụ Inventory chưa hoàn tất và số bản ghi availability đã vào bảng `published_event`.

## Retry theo partition

`ReadinessRedeliveryIT` dùng Kafka và Elasticsearch thật, với Inventory HTTP stub trả lỗi riêng cho SKU ở P0. Test xác minh broker gán ba partition cho ba consumer khác nhau. P1 và P2 commit trong khi P0 đã retry và offset vẫn đứng trước record lỗi. Sau khi restart listener, P0 nhận lại revision 7, rồi xử lý revision 8. Bản phát lại revision 7 kế tiếp được commit theo xử lý idempotent. Bản ghi Search vẫn ở revision 8 và SKU xuất hiện với tồn kho đúng sau event availability.

`ConsumerRedeliveryIT` xác minh chế độ 1 consumer và hồi quy đường retry availability. `MarkdownConsumerIntegrationTest` xác nhận factory Markdown Product khởi tạo listener với concurrency 3 trong Spring context và kiểm tra các hành vi projection, stale revision và duplicate. Search qua 277 test unit và 3 test tích hợp mục tiêu. Product qua 10 test tích hợp mục tiêu.

## Kết quả benchmark

Bốn lượt đều có đủ 25.000 Kafka ACK ở 2.497–2.500 event/giây thực đo. Phân bố tải theo P0/P1/P2 giống nhau ở cả bốn lượt: 8.394 / 8.227 / 8.379. [Số liệu theo từng mẫu và SHA-256 của hai JAR](./search-kafka-concurrency-2026-12-03.json)

| Lượt | Consumer nhận catalog | Commit/giây trong lúc phát | Lag giây 10 → 25 (record) | Commit hết catalog (giây) | SKU còn hàng trên Search giây 25 → 180 | Tác vụ availability chờ giây 25 → 180 |
|---|---:|---:|---:|---:|---:|---:|
| 1 | 1 | 385 | 21.150 → 11.625 | 40 | 728 → 10.795 | 12.305 → 14.075 |
| 2 | 3 | 1.888 | 6.105 → 0 | 13 | 200 → 10.573 | 24.132 → 14.205 |
| 3 | 3 | 1.672 | 8.271 → 0 | 17 | 198 → 11.111 | 24.044 → 13.566 |
| 4 | 1 | 1.044 | 14.552 → 0 | 23 | 125 → 12.175 | 23.430 → 12.519 |

| Lượt | Elasticsearch bulk p95 / p99 (ms) | Request đăng ký readiness | Readiness HTTP p99 (ms) | PostgreSQL CPU trung bình |
|---|---:|---:|---:|---:|
| 1 | 485 / 817 | 155 | 146 | 28,3% |
| 2 | 281 / 466 | 172 | 168 | 29,0% |
| 3 | 177 / 284 | 167 | 472 | 35,7% |
| 4 | 134 / 155 | 152 | 190 | 29,3% |

Latency Elasticsearch là thời gian HTTP của các lệnh `_bulk` thành công mà Search gửi qua proxy, gồm cả catalog và stock. Số liệu readiness tính cả PUT từng SKU và POST theo batch. Bốn lượt ghi nhận 0 phản hồi HTTP 500 từ hai đường đăng ký này. Đây là số đo của một fixture local với hai lần lặp mỗi cấu hình.

## Kết luận

- Ba consumer xả hết backlog catalog sau **13–17 giây** ở cả hai lượt, so với **23–40 giây** khi một consumer giữ cả ba partition. Kết quả cho thấy tăng concurrency có hiệu lực với topic catalog nhiều partition. Lợi ích phụ thuộc assignment thực tế của broker.
- Đến giây 180, cả bốn lượt đã ghi đủ 25.000 readiness. Search mới hiển thị **10.573–12.175 SKU còn hàng** và Inventory còn **12.519–14.205 tác vụ phát availability**. Hai lượt 3 consumer đều đưa khoảng 24.000 tác vụ vào trạng thái chờ ở giây 25. Trong fixture này, thời gian chờ sau khi đăng ký readiness chi phối phần còn lại của độ trễ hiển thị.
- Bước 5 sẽ đo tốc độ claim và hoàn tất task, độ trễ từ task đến Kafka stock, và từ Kafka stock đến Search. Cần đối chiếu thêm độ trễ readiness khi tăng concurrency. P99 giữa các lượt dao động, với một lượt 3 consumer lên 472 ms. Phép thử hiện tại bao phủ workload catalog riêng trên Docker Desktop. Việc chọn partition và cấu hình rollout thuộc các bước sau.

## Tái lập

Chạy bộ kiểm tra Search mục tiêu từ root worktree bằng Maven và Docker Engine:

```powershell
mvn -f java/services/search-service/pom.xml "-Dit.test=ConsumerRedeliveryIT,ReadinessRedeliveryIT" verify
```

Bản fixture local nằm ở `.tools/search-kafka-concurrency/`. `compose.yaml` dựng broker, Elasticsearch, PostgreSQL và Connect riêng. `high_load.py` dùng `run.py` và `CatalogLoadProducer.java` để phát tải, xác nhận assignment và ghi kết quả từng lượt. Cần các JAR Search và Inventory build từ worktree, `JAVA_HOME` trỏ tới Java 21, Python với `requests`, `kafka-python`, `pg8000` và `aiohttp`. Dùng prefix mới khi chạy thêm lượt. Nhật ký từng lượt và output xác nhận assignment nằm cùng thư mục.

```powershell
docker build -t ecommerce-elasticsearch:8.11.0-icu -f loadtest/search-bench/Dockerfile.es loadtest/search-bench
docker compose -p search-concurrency-ab -f .tools/search-kafka-concurrency/compose.yaml up -d
& .tools/search-kafka-concurrency/venv/Scripts/python.exe -u .tools/search-kafka-concurrency/high_load.py --prefix phase4-retest --rate 2500 --order 1 3 3 1
```
