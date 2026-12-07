# Baseline Kafka giai đoạn 1, bước 1

Ngày 03/12/2026, giờ Việt Nam. Nền mã nguồn `e795b26f169ffb272086b29f07cc81fdc304d77f`, nhánh worktree `codex/kafka-baseline`.

## Phạm vi xác nhận

| Môi trường | Nguồn bằng chứng |
|---|---|
| Compose cấu hình chuẩn | Broker cô lập khởi tạo bằng `docker-compose.yml`, `kafka-init` và topic manifest của repo. Đọc cấu hình hiệu lực qua Kafka Admin API. Chỉ bật phần broker và init. |
| Compose đo tải | Project `kafka-event-bench`, broker riêng dùng SCRAM/ACL, JVM Search và Inventory build từ worktree. Fixture có Elasticsearch, PostgreSQL và Kafka Connect thật. Dữ liệu và credential đều dành riêng cho fixture. |
| Kubernetes local | Manifest được dùng để kiểm kê cấu hình khai báo. Docker Desktop Kubernetes API trả connection refused tại thời điểm rà soát. |
| Staging và production | GitOps nhận endpoint broker từ cấu hình môi trường. Máy này không có context staging/production để đọc broker, assignment, lag hoặc cấu hình thực tế. |

## Kiểm kê topic và consumer group

Manifest có **37 topic** gồm **19 topic nghiệp vụ hoặc dự trữ**, **12 DLQ** và **6 heartbeat Debezium**. Cả 37 khai báo một partition. KafkaInit tạo replication factor 1, bỏ qua topic đã tồn tại khi chạy lại. Tên dưới đây là mặc định đã đối chiếu với code cấu hình và ACL. Mỗi service trong bảng có một replica khai báo ở Kubernetes local. Assignment runtime phụ thuộc trạng thái group, số partition và số instance hoạt động.

Snapshot cấu hình Compose xác nhận **37/37 topic** hiện diện, mỗi topic có một partition, một replica và một replica trong ISR. Broker tắt auto-create. Hai topic Inventory có `retention.ms=604800000` (**7 ngày**, nguồn `DEFAULT_CONFIG`), trong khi runbook Inventory yêu cầu 30 ngày. Broker cấu hình dùng `CreateTime`. Snapshot có 0 group vì fixture này chỉ khởi động broker và topic init. [Snapshot broker Compose](kafka-baseline-2026-12-03/compose-broker.json) · [Runbook Inventory](../inventory/operations.md)

| Topic | Nguồn / đường phát | Consumer group mặc định |
|---|---|---|
| `t.product.events` | Product outbox / Debezium | `search-indexer`, `promotion-product-tombstone-consumer` |
| `t.category.events`, `t.catalog.control.events` | Product outbox / Debezium | `search-indexer` |
| `t.promotion.markdown.events` | Promotion outbox / Debezium | `product-markdown-consumer` |
| `t.inventory.stock.events.v1` | Inventory projector, sequencer / Debezium | `search-indexer` |
| `t.inventory.order.events.v1` | Inventory sequencer / Debezium | `order-inventory-ship-consumer`, `order-inventory-return-consumer` |
| `t.payment.webhooks.raw` | Payment webhook ingress, Kafka trực tiếp | `payment-webhook-processor`, phụ thuộc cấu hình webhook |
| `t.payment.events.v2` | Payment outbox / Debezium | `order-payment-consumer` |
| `t.order.events` | Order outbox / Debezium | `order-outbox-receipt-observer`, `review-order-sync`, `cart-order-consumer` |
| `t.review.events` | Review outbox / Debezium | `review-rating-aggregator`, `search-indexer`, `notification-review-transactional` |
| `t.auth.events` | Auth, Kafka trực tiếp | `user-service`, `review-privacy-sync`, `cart-auth-consumer`, `notification-user-lifecycle` |
| `t.auth.notification.events` | Auth, Kafka trực tiếp | `notification-auth-critical` |
| `t.user.events` | User, Kafka trực tiếp sau transaction | `notification-preferences` |
| `t.cart.events` | Cart Redis Streams relay | `notification-cart-bulk` |
| `t.notification.critical.v1`, `t.notification.bulk.v1` | Lane có topic và consumer cấu hình sẵn, chưa thấy publisher ứng dụng trong ACL local | `notification-critical`, `notification-bulk` |
| `t.notification.transactional.v1` | Order outbox / Debezium | `notification-transactional`, `order-outbox-receipt-observer` |
| `t.notification.outcomes.v1` | Notification outbox poller trong Compose và Kubernetes local | `user-service` |
| `t.delivery.order.events.v1` | Topic dự trữ | Cấu hình listener và ACL hiện tại của Order chưa có subscription tới topic này |

Tổng cộng **22 group ứng dụng khai báo**. Inventory verifier đọc hai topic Inventory bằng assignment thủ công và lưu checkpoint vào PostgreSQL. Theo dõi riêng checkpoint và watermark của verifier. Consumer group của Kafka Connect thuộc hạ tầng, kiểm tra qua Connect REST cùng các task của từng connector.

[Topic manifest](../../infra/kafka/topics.txt) · [ACL](../../infra/kafka/acls.txt) · [KafkaInit](../../infra/kafka/KafkaInit.java) · [Order listeners](../../java/services/order-service/src/main/java/com/ecommerce/order/messaging/KafkaListeners.java) · [Inventory verifier](../../java/services/inventory-service/src/main/java/com/ecommerce/inventory/verification/OutboxVerifier.java)

## Bốn mốc đo và cách diễn giải

| Mốc | Mẫu đo trong fixture | Cách đối chiếu khi có môi trường chạy |
|---|---|---|
| **Source commit** | Commit của row `stock_movement`, rồi commit của row `published_event`, lấy từ `pg_xact_commit_timestamp(xmin)` trên các row fixture đã đối soát. Ghép bằng command ID và event ID. | Ghi tuổi bản ghi outbox/dirty và số mục tồn. Với Auth/User ghi mốc transaction nguồn, với Cart ghi mốc thêm Redis Streams entry. |
| **Broker nhận record / producer ACK** | Transport lấy ACK từ callback của producer. Inventory lấy `LogAppendTime` trên riêng topic stock của fixture và thời điểm tap thấy record. CDC chưa có ACK callback tương quan theo event trong phép đo này. | Đo ACK p95/p99, lỗi và retry ở producer. Với CDC, đối chiếu tuổi outbox, connector/task state, WAL held và WAL unconfirmed. Giữ timestamp producer và timestamp broker thành các trường riêng. |
| **Consumer commit** | Lấy offset đã commit của `search-indexer` mỗi giây. Event tại offset `n` được quan sát đã commit khi committed offset lớn hơn `n`. Báo thời điểm quan sát đầu tiên, một cận trên theo nhịp lấy mẫu. | Đọc offset commit và log end theo topic/partition, cùng số member và assignment. Theo dõi tuổi event chưa commit lâu nhất ở SLO cần thiết, dùng timestamp nguồn có hợp đồng hoặc broker append nếu được cấu hình. |
| **Kết quả nghiệp vụ** | Search realtime Elasticsearch GET kiểm tra đúng event ID, revision và availability. Đối soát trạng thái cuối của các SKU đã thay đổi. | Catalog đo card/query thực sự thấy SKU đúng. Order kiểm tra fact áp dụng vào inbox/state hoặc workflow liên quan. Notification theo dõi delivery/outcome theo từng channel. Cart kiểm tra thao tác cleanup/purge theo revision. |

Hai lần quan sát commit offset và projection có chu kỳ lấy mẫu khác nhau. Projection có thể được quan sát trước commit offset. Khi đo qua nhiều host, kiểm tra lệch đồng hồ trước khi trừ timestamp. Sample thiếu offset hoặc timestamp được giữ là thiếu. Kafka lag thấp, bằng chứng outbox xuất hiện trên Kafka và kết quả nghiệp vụ là ba tín hiệu riêng.

### Số liệu cần giữ

- **Kafka**: p99 ACK, tỉ lệ retry/error, log start/end và committed offset theo partition, số consumer được gán partition, tốc độ tăng lag và tuổi event tồn. `kafka_consumergroup_lag` là tín hiệu lag theo số record. Consumer client lag của Search đo theo vị trí fetch.
- **CDC**: `cdc_connector_running`, trạng thái từng task, `outbox:wal_retained_bytes:max`, `outbox:wal_unconfirmed_bytes:max`, tuổi outbox nguồn và tuổi event chưa quan sát trên Kafka. Fixture Inventory ghi count/age của dirty queue, count/age outbox chưa sequence, slot active và cả hai chỉ số WAL.
- **Ứng dụng**: Inventory đọc `inventory_outbox_oldest_unverified_seconds` và tuổi availability pending. Search lấy indexing status, retry/readiness counters và thời gian thấy revision đúng. Với Payment/Order, Notification và Cart, dùng các mốc nghiệp vụ trong bảng trên khi chạy fixture của từng luồng.

[Alert và recording rules](../../infra/observability/rules.yml) · [Search Kafka client metrics](../../java/services/search-service/src/main/java/com/ecommerce/search/config/KafkaConsumerConfig.java) · [Inventory reconciliation metrics](../../java/services/inventory-service/src/main/java/com/ecommerce/inventory/worker/Reconciliation.java)

Các truy vấn tách được hàng đợi trước Kafka, ở group Kafka và trong verifier khi có Prometheus:

```promql
max by (consumergroup, topic, partition) (kafka_consumergroup_lag)
outbox:wal_unconfirmed_bytes:max
cdc_connector_running
inventory_availability_oldest_pending_seconds
inventory_outbox_oldest_unsequenced_seconds
inventory_outbox_oldest_unverified_seconds
```

Lưu các chuỗi cùng cửa sổ thời gian với tốc độ hành động nguồn và kết quả nghiệp vụ. Khi triage lag, đọc từng partition trước khi tổng hợp toàn group.

## Lặp lại phép đo

Chạy từ worktree mới với Docker Engine, Node 24 và các image liệt kê trong [harness Kafka](../../loadtest/kafka-bench/README.md). Dùng tên lượt mới, một load driver mỗi lần và dữ liệu do harness seed. Cấp phát như harness: Kafka 2 CPU/1 GiB, Search 2 CPU/1 GiB, Inventory 2 CPU/1 GiB, Elasticsearch 4 CPU/2 GiB, PostgreSQL 3 CPU/2 GiB, Connect 1 CPU/1 GiB.

```powershell
$env:KAFKA_BENCH_STAGE_TRACE='1'
node loadtest/kafka-bench/bench.mjs init
node loadtest/kafka-bench/pipeline.mjs build
node loadtest/kafka-bench/bench.mjs compile
node loadtest/kafka-bench/bench.mjs boot

node loadtest/kafka-bench/bench.mjs run name=phase1-transport-1000-a mode=transport rate=1000 warmup=15 seconds=60 bytes=1024 groups=1
node loadtest/kafka-bench/bench.mjs run name=phase1-transport-1000-b mode=transport rate=1000 warmup=15 seconds=60 bytes=1024 groups=1

node loadtest/kafka-bench/pipeline.mjs search 10000
node loadtest/kafka-bench/bench.mjs run name=phase1-search-stock-1000 mode=search rate=1000 warmup=15 seconds=60 skuCount=10000

node loadtest/kafka-bench/pipeline.mjs inventory
node loadtest/kafka-bench/inventory.mjs name=phase1-inventory-100-a rate=100 warmup=20 seconds=60
node loadtest/kafka-bench/inventory.mjs name=phase1-inventory-100-b rate=100 warmup=20 seconds=60
node loadtest/kafka-bench/inventory.mjs name=phase1-inventory-25 rate=25 warmup=20 seconds=60

docker compose -p kafka-event-bench -f loadtest/kafka-bench/.generated/compose.json stop inventory connect postgres
node loadtest/kafka-bench/bench.mjs run name=phase1-search-stock-400 mode=search rate=400 warmup=15 seconds=60 skuCount=10000
```

Transport dùng payload 1 KiB, một partition, một group, `acks=all`, idempotence, không nén và `linger.ms=0`. Hai lượt Inventory luân phiên tăng/giảm tồn tại cùng cỡ fixture, dùng key theo SKU và event ID mới. Lệnh dừng và dọn riêng stack fixture nằm trong README của harness. Lượt đo này build hai JAR bằng Maven offline trên máy Windows, rồi kiểm tra hash JAR và manifest source trước khi khởi động fixture.

## Kết quả baseline local

| Lượt | Tốc độ nguồn / Kafka trong cửa sổ đo | p99 ACK | p99 kết quả | Gate |
|---|---:|---:|---:|---|
| Transport 1.000 A | 1.000 / 1.000 record/s | 60 ms | 62 ms tới tap | Đạt |
| Transport 1.000 B | 1.000 / 1.000 record/s | 6 ms | 7 ms tới tap | Đạt |
| Kafka → Search stock 1.000 | 1.000 đặt / 999,80 ACK/s | 99 ms | 5.514 ms tới Elasticsearch | Trượt workload, latency và backlog |
| Kafka → Search stock 400 | 400 / 400 ACK/s | 208 ms | 1.434 ms tới Elasticsearch | Đạt gate latency Elasticsearch, trượt ACK và backlog |
| Inventory → Kafka → Search 100 A | 100,00 lệnh API hoàn thành/s / 120,15 event tap/s | — | 10.504 ms từ phát lệnh tới Elasticsearch | Trượt accounting và latency |
| Inventory → Kafka → Search 100 B | 99,82 lệnh API hoàn thành/s / 93,98 event tap/s | — | 7.094 ms từ phát lệnh tới Elasticsearch | Trượt thông lượng Kafka tap, latency và backlog trước Kafka |
| Inventory → Kafka → Search 25 | 24,98 lệnh API hoàn thành/s / 24,27 event tap/s | — | 3.739 ms từ phát lệnh tới Elasticsearch | Đạt gate latency, trượt thông lượng Kafka tap |

Hai lượt transport đều đối soát 75.000 record/lượt, gồm warm-up. Lag đọc lớn nhất được lấy mẫu là 31 và 1 record. Lượt Search trực tiếp đối soát đúng trạng thái cuối của 10.000 SKU với 74.788 record đã phát. Có 212 lịch phát bị bỏ, trong đó 12 lịch ở cửa sổ đo. Lag commit lớn nhất là 5.645 record. p95 hoàn thành là 4.940 ms, cao hơn gate 1.000 ms của fixture.

Ở 400 event/s, cửa sổ đo đạt đủ tải theo lịch. 29.914 record đã phát đều được ACK và đối soát đúng trạng thái cuối của 10.000 SKU. p95 Elasticsearch là 567 ms. Lag commit đạt đỉnh 470 record, trung bình đầu/cuối cửa sổ lần lượt khoảng 29 và 75 record. ACK p99 của lượt này cao hơn lượt 1.000 event/s. Hai lượt đơn lẻ chưa đủ để xác định nguồn biến động của ACK hoặc quan hệ giữa độ trễ ACK và mức tải.

Ở Inventory 100 A, warm-up có 276 lịch bỏ và 61 phản hồi HTTP 503, còn cửa sổ đo hoàn thành đủ 6.000 lệnh. Kafka tap đếm cả event warm-up được xả trong cửa sổ đo. Lượt 100 B có 7 lịch bỏ ở warm-up và không có HTTP lỗi. Hai lượt đối soát đúng event ID từ DB đến Kafka và revision cuối ở Elasticsearch cho lần lượt 7.663 và 7.993 lệnh được chấp nhận. Mẫu queue dirty lớn nhất tương ứng là 1.233 và 308 SKU, với tuổi mục cũ nhất 11,20 và 6,52 giây. Lag commit của Search đạt đỉnh 44 và 39 record. Fixture ghi nhận HTTP 503 ở đường Inventory API, với nguyên nhân chi tiết của lỗi warm-up chưa được xác định.

Ở Inventory 25, cả 1.998 lệnh được chấp nhận đều có event và kết quả đích khớp. Hai lịch bỏ đều thuộc warm-up. p95 là 1.748 ms và p99 là 3.739 ms, trong ngưỡng 2.000/5.000 ms của harness. Trong 60 giây đo, Kafka tap đạt 24,27 event/s, thấp hơn ngưỡng 24,75 event/s. Có một điểm lấy mẫu tài nguyên bị lỗi, còn timeline của gate vẫn đủ. Sau drain, API Search với bộ lọc còn hàng trả về đúng `inv-00000`. [Mẫu truy vấn](kafka-baseline-2026-12-03/storefront-smoke.json)

### Phân rã độ trễ Inventory theo cùng event

| Đo p99, mili giây | 100 A | 100 B | 25 |
|---|---:|---:|---:|
| Commit lệnh nguồn → commit outbox đã sequence | 10.164 | 6.674 | 3.281 |
| Commit outbox → broker append | 390 | 410 | 574 |
| Broker append → tap thấy event | 61 | 44 | 5 |
| Broker append → quan sát thấy consumer đã commit offset | 1.062 | 1.221 | 1.261 |
| Broker append → quan sát thấy kết quả Elasticsearch | 260 | 417 | 604 |
| Commit lệnh nguồn → quan sát thấy kết quả Elasticsearch | 10.468 | 7.084 | 3.730 |

Có đủ timestamp cho cả **3.900 mẫu**. Mỗi lượt 100 lệnh/s có 1.200 mẫu và lượt 25 lệnh/s có 1.500 mẫu. Các percentile được tính theo từng cặp mốc trên cùng event. Kết quả định vị phần lớn độ trễ đuôi ở khoảng **từ commit lệnh tới commit outbox** của Inventory. Commit offset được lấy mẫu một lần mỗi giây, vì vậy kết quả cột này có độ trễ quan sát. Trạng thái connector và task được kiểm tra trong lúc chạy. CDC producer ACK theo event vẫn thiếu phép đo riêng. Trường `oldestSampledPendingAgeMs` trong số liệu JSON ước lượng cận dưới tuổi record tồn cũ nhất từ các event có timestamp đã lấy mẫu. Các thời điểm có lag mà thiếu event khớp được thể hiện qua số mẫu bao phủ.

[Số liệu, gate, cấu hình và mẫu event](kafka-baseline-2026-12-03/benchmark-summary.json)

Các lượt đo tải là pilot 60 giây ở một broker, replication factor 1. Fixture Inventory đi thẳng tới API nội bộ, có readiness được seed và chạy projector mặc định một worker. Inventory verifier để ở mặc định của harness là tắt, trong khi Compose chính bật verifier. Fixture dùng một connector Debezium, chưa có mesh, tải hỗn hợp hay đồng thời nhiều connector. Gate trong bảng là ngưỡng của harness và kết quả chỉ áp dụng cho workload đã ghi. Payment, Order, Promotion, Notification, Auth, Cart, User và Review hiện có kiểm kê đường Kafka, chưa có số đo latency nghiệp vụ hoặc assignment chạy thực tế trong đợt này.

Sau lượt Inventory 25, `search-indexer` ở trạng thái Stable, có **5 member và 5 partition được gán**, mỗi topic đóng góp một partition. Stock topic có offset commit **92.442**, bằng log end ở snapshot. Bốn topic Search còn lại chưa có offset commit trong fixture này. Connector Inventory và task 0 đều báo RUNNING. [Snapshot fixture đo tải](kafka-baseline-2026-12-03/load-broker.json)

### Chụp metadata từ broker đang chạy

`scripts/ops/KafkaBaselineSnapshot.java` dùng Kafka Admin API ở chế độ đọc. Chạy với classpath Kafka và Jackson, bằng JDK tương thích và một file Kafka client properties đã được cấp quyền đọc metadata/config/group. Ví dụ với classpath đã có sẵn:

```powershell
java -cp $kafkaClientClasspath scripts/ops/KafkaBaselineSnapshot.java staging $kafkaClientProperties
```

Snapshot ghi cấu hình hiệu lực và nguồn cấu hình, partition/leader/replica/ISR, số member, assignment, offset commit và lag. Credential và payload không được xuất. Dùng nhãn môi trường thật, kiểm tra kết quả trả về của toàn bộ lệnh và lưu timestamp cùng snapshot. `NO_COMMIT` hoặc offset ngoài khoảng log được báo riêng. Một snapshot đọc nhiều API kế tiếp, nên offset vượt log end vừa lấy mẫu được đánh dấu để đọc lại.
