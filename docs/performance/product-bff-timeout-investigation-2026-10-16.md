# Điều tra Product → PDP BFF timeout — 16/10/2026

**Kết luận: chưa chứng minh được một nguyên nhân gốc duy nhất cho timeout tự phát khi đang dùng liên tục. Không đóng F17-08/REV12.** Đã đọc code, đối chiếu log lịch sử và chạy phép đo mới bằng image thực tế. Không tái hiện Product timeout trong các lượt đo mới; không coi kết quả này là lỗi lịch sử đã được sửa.

Điều tra theo phản hồi người dùng: lỗi xuất hiện cả khi dùng liên tục/có tải, không chỉ sau khởi động hoặc idle. Phiên runtime mới khoảng **23:34–23:52 ngày 16/10/2026, UTC+7**. Timestamp trong evidence là UTC.

## 1. Những điều có bằng chứng

| Nhận định | Mức kết luận |
|---|---|
| Product có thể tiếp tục làm việc sau khi BFF hết budget | Xác nhận bằng code và test. Header hiện dùng để WARN/counter, không cưỡng chế dừng công việc. Đây là cơ chế khuếch đại khi quá tải, chưa chứng minh là tác nhân khởi phát các lỗi lịch sử. |
| Hikari chờ 20 giây gây các timeout tự phát đã ghi nhận | Chưa chứng minh. Cấu hình là trần chờ lấy connection, không phải latency thực tế của mỗi request. |
| Pool có thể trở thành phần chi phối tail latency khi concurrency cao | Xác nhận trong phép đo mới: một request 191,6 ms dành 145,9 ms chờ connection; nhưng request vẫn thành công trước 400 ms. |
| Timeout ghi là dependency Product nghĩa là SQL/Product server chạy chậm tương ứng | Không đủ cơ sở. Timer BFF bao trùm toàn bộ lời gọi; log timeout không có breakdown server cùng request ở các lần lỗi lịch sử. |
| Một đợt timeout có thể kéo theo nhiều lần trang unavailable | Xác nhận cơ chế circuit breaker: khi mở thì không gọi Product và trả unavailable; không đồng nghĩa mọi lần unavailable đều là một query Product chậm mới. |
| Healthcheck Kafka/ZooKeeper tạo tải CPU định kỳ đáng kể | Xác nhận cấu hình, script trong image và mẫu đo thời gian CPU. Chưa có A/B chứng minh chúng gây chính các request timeout lịch sử. |
| Thiếu RAM/GC là nguyên nhân duy nhất | Chưa chứng minh. Có áp lực bộ nhớ host; không có GC/JFR đồng thời với từng lỗi tự phát cũ. |

## 2. Triệu chứng lịch sử cần giải thích

[Báo cáo PDP 15/10](../frontend/e2e-pdp-test-report-2026-10-15.md) phân biệt timeout tự phát với các thử nghiệm cố ý pause Product. Bốn log tự phát đã trích lại vào [confirmed-spontaneous-timeouts.json](./product-bff-timeout-evidence-2026-10-16/confirmed-spontaneous-timeouts.json):

| UTC ngày 15/10 | Budget | BFF ghi nhận | Request ID |
|---|---:|---:|---|
| 16:40:02 | 400 ms | 475 ms | `7eea9122-7d41-4d06-b320-cb412f8c664d` |
| 16:41:14 | 400 ms | 900 ms | `2a0aa9cc-19c8-499e-8645-591b1595890a` |
| 16:41:15 | 400 ms | 412 ms | `601a37b4-2de9-428e-99ca-2fd650edc123` |
| 16:56:14 | 400 ms | 437 ms | Xem JSON, trace `9a3c3767e59fbe42fda9f2054cdaf564` |

Trường hợp **900 ms trên budget 400 ms** cho thấy ngoài việc call chưa hoàn tất đúng hạn, việc áp dụng/quan sát timeout phía BFF cũng trễ. Cần kiểm cả phần subscribe đồng bộ, scheduler/JVM của BFF và quá trình HTTP; không thể gán toàn bộ 900 ms cho PostgreSQL. Không có breakdown để xác định phần trễ đó là CPU scheduling, GC, I/O hay công việc đồng bộ trước khi timer được lên lịch.

Log còn giữ trong container BFF có **90 `product/timeout`, 1.564 `product/circuit_open`, 29 `inventory/timeout`, 13 `review/timeout`**. Các log này **có cả load test và fault injection**, không dùng chúng làm tỷ lệ lỗi tự phát của người dùng. Trong 90 timeout Product: median 443 ms, p95 1.124 ms, max 1.450 ms; 30 mẫu >500 ms và 14 mẫu >800 ms. Không có access-log denominator để tính error rate. Chi tiết trong [analysis.json](./product-bff-timeout-evidence-2026-10-16/analysis.json).

Lần D của [load-test.md](./load-test.md) ghi Kafka/ZooKeeper dùng khoảng 350% CPU, Product vượt budget và PDP p99 5,5 s. Không có số Hikari acquire/pending hoặc JFR đồng thời để quy nguyên nhân cho pool 20 giây.

## 3. Phương pháp đo mới

Khi bắt đầu chỉ `api-gateway` đang chạy. Product, BFF và các container khác đã dừng, nhiều container cùng exit 255 lúc `2026-10-16T05:35:37Z`. `OOMKilled=false` ở các container được inspect; không suy ra nguyên nhân việc cả stack dừng.

- Dùng **đúng image ID của container Product/BFF hiện có**, không build lại source, không tăng timeout hoặc pool. Product chọn profile `prod`: pool **20**, không phải 10. Image ID và cấu hình xem [images-and-config.json](./product-bff-timeout-evidence-2026-10-16/images-and-config.json).
- Tạo hai container chẩn đoán riêng, cùng mạng Compose, bind cổng host vào `127.0.0.1`. Product chẩn đoán tắt Flyway và dùng PostgreSQL connection option `default_transaction_read_only=on`.
- Khởi động PostgreSQL, Kafka, ZooKeeper hiện có. Lượt bổ sung khởi động Redis, Elasticsearch, Inventory, Review, Search hiện có để gần môi trường storefront hơn. Không khởi động Order/Payment/Checkout hoặc tạo giao dịch mua hàng.
- Ba slug thực: `dien-thoai-terra-x1`, `qa-pdp6-20261015`, `qa-pdp6-price-20261015`; 1–3 SKU được trả, 0–31 media. Mỗi lượt gửi luân phiên ba slug; chỉ GET catalog/PDP.
- Node HTTP keep-alive trên host, mô hình **closed loop**, 1/4/16/32/64 request đồng thời; mỗi phase 12–20 giây. RPS là số hoàn tất chia thời gian phase gồm phần chờ drain/sampler, không phải arrival rate cố định.
- Bước đầu BFF tắt optional Inventory/Review để cô lập core. Bước cuối bật lại **đúng cấu hình Inventory/Review của BFF gốc**, gọi hai service thật.
- JFR ở Product và BFF; scrape Hikari/GC/CPU; lấy counter bộ nhớ Windows. Ở lượt profiling, Java instrumentation tạm đo request, lấy connection, mở transaction, các lần `PgPreparedStatement.executeQuery`, business method, assembler và serialization. Chỉ gắn vào container chẩn đoán, không sửa source service.
- Phép đo JDBC bao gồm round trip/protocol/materialization của lời gọi JDBC; **không phải riêng execution time trong PostgreSQL**. CPU trên servlet thread không bao gồm CPU backend PostgreSQL. Các timer lồng nhau không cộng trực tiếp với nhau.

Có chi phí profiler và warm-up/JIT giữa các lượt; không dùng chênh lệch RPS giữa hai JVM vừa restart để khẳng định một tối ưu nhanh hơn. Thông số profile và code chẩn đoán lưu trong `.tools/product-bff-rca-20261016/` của workspace này. Không đưa raw JFR/environment đầy đủ vào evidence chia sẻ.

## 4. Kết quả

### Core Product/BFF, Inventory và Review tắt

**232.832 request, tất cả 200**, không timeout Product trong baseline. Các phase tiêu biểu:

| Đường gọi | Đồng thời | Request | RPS hoàn tất | p99 | Max |
|---|---:|---:|---:|---:|---:|
| Product trực tiếp | 1 | 3.020 | 149 | 17,9 ms | 49,5 ms |
| BFF core | 1 | 2.267 | 112 | 16,6 ms | 138,6 ms |
| Product trực tiếp | 16 | 36.653 | 1.798 | 19,7 ms | 78,2 ms |
| BFF core | 16 | 28.420 | 1.393 | 24,2 ms | 53,3 ms |
| Product trực tiếp | 64 | 40.105 | 1.924 | 87,5 ms | 173,7 ms |
| BFF core | 64 | 28.528 | 1.360 | 113,8 ms | 263,7 ms |

Ở 64 concurrency, pool bắt đầu có hàng chờ rõ: lấy connection trung bình khoảng **11–12 ms**, timer max trong cửa sổ khoảng **150 ms**, sampled pending tối đa **35–39**. **Không có Hikari acquisition timeout**. Vì vậy pool hữu hạn là một nút xếp hàng thực, nhưng cấu hình 20 giây không phải thời gian chờ thực tế trong lượt đo này.

GC pause lớn nhất trong các phase baseline: Product khoảng **16,2 ms**, BFF khoảng **18,6 ms**. Không có pause baseline đủ dài để giải thích timeout lịch sử 900 ms; không dùng kết quả hiện tại để loại trừ GC ở một lần lỗi cũ không có recording.

### BFF đầy đủ với Inventory và Review thật

**32.068 request BFF, tất cả 200**, không có `dependency call failed` trong log BFF của lượt này. Cộng cả probe Product trực tiếp là **138.681 request**.

| Đồng thời | Request BFF | RPS hoàn tất | p99 toàn BFF | Max toàn BFF |
|---|---:|---:|---:|---:|
| 1 | 890 | 58 | 31,4 ms | 324,8 ms |
| 4 | 2.474 | 162 | 56,5 ms | 96,3 ms |
| 16 | 6.117 | 396 | 109,1 ms | 248,0 ms |
| 32 | 10.381 | 670 | 117,3 ms | 225,2 ms |
| 64 | 12.206 | 786 | 187,5 ms | 343,5 ms |

Ở phase BFF đầy đủ, concurrency 64: server Product p99 **76,9 ms**, max **152,9 ms**; acquire p99 **43,2 ms**; tổng thời gian JDBC p99 **47,3 ms**; servlet-thread CPU p99 **6,6 ms**. Các percentile này thuộc các phân bố khác nhau, không cộng thành một request giả định.

Request Product chậm nhất trong toàn recording instrumented là một **probe Product trực tiếp** ở concurrency 64:

```text
request_id: rca-normal-public-stack-product-64-9100
HTTP server:      191,564 ms
lấy connection:  145,852 ms
JDBC tổng:        14,978 ms / 8 truy vấn
CPU servlet:      3,822 ms
status:           200
```

Đây là bằng chứng **hàng chờ connection có thể chi phối tail**. Nó không chứng minh các request tự phát cũ cũng bị chờ connection.

Ở luồng đầy đủ, GC pause max quan sát được khoảng **15,7 ms Product**, **41,4 ms BFF**. Chi tiết các phase, breakdown và request chậm trong [product-profiled-analysis.json](./product-bff-timeout-evidence-2026-10-16/product-profiled-analysis.json), [bff-profiled-analysis.json](./product-bff-timeout-evidence-2026-10-16/bff-profiled-analysis.json) và [summaries.jsonl](./product-bff-timeout-evidence-2026-10-16/summaries.jsonl).

## 5. Phát hiện qua code và môi trường

### 5.1 Mỗi buyer-read giữ một transaction qua nhiều lần đọc tuần tự

[ProductQueryService](../../java/services/product-service/src/main/java/com/platform/productservice/service/ProductQueryService.java) có `@Transactional(readOnly=true)`. Luồng đọc Product, SKU, gallery, thumbnail rồi [BuyerDetailAssembler](../../java/services/product-service/src/main/java/com/platform/productservice/service/support/BuyerDetailAssembler.java) đọc mapping category, attribute, options và category.

**Tám truy vấn mỗi request** trong các sản phẩm đã đo. Với khoảng 2.000 Product request/s, riêng các truy vấn này tương đương khoảng 16.000 JDBC query/s, chưa tính transaction control và các service khác. Category nhiều ancestor còn có thể thêm các lần đọc trong [CategoryTreeService.path](../../java/services/product-service/src/main/java/com/platform/productservice/service/support/CategoryTreeService.java).

Connection giữ trong transaction trong cả phần xử lý Java của business method. Khi CPU/DB chậm, thời gian giữ connection tăng, rồi các request sau chờ pool lâu hơn. Khi caller hết budget nhưng Product vẫn chạy, lượng việc thừa có thể làm vòng phản hồi này nặng hơn. Đây là cơ chế hợp lý và phần queue đã đo được; chưa có trace failure để khẳng định đó là chuỗi nhân quả của F17-08.

### 5.2 BFF chỉ biết toàn bộ dependency call không xong, chưa biết Product chậm ở đâu

[DependencyGuard](../../java/services/product-detail-bff/src/main/java/com/ecommerce/pdp/resilience/DependencyGuard.java) áp `Mono.timeout` quanh request. Lời gọi bao gồm pool/kết nối HTTP, server, nhận body, decode và validation trong [ProductClient](../../java/services/product-detail-bff/src/main/java/com/ecommerce/pdp/client/ProductClient.java). Scheduler và công việc đồng bộ của chính BFF cũng ảnh hưởng thời điểm quan sát lỗi.

Circuit breaker hiện mở 10 giây khi đạt điều kiện lỗi/slow-call; trong thời gian đó `circuit_open` không gọi Product. Vì vậy cần tách `timeout`, `circuit_open`, `bulkhead_rejected`, thay vì coi mọi `503 PRODUCT_DETAIL_UNAVAILABLE` là lỗi SQL mới.

### 5.3 Healthcheck hạ tầng liên tục trả chi phí khởi tạo JVM

[Compose](../../docker-compose.yml) cấu hình:

- Kafka: `kafka-topics --bootstrap-server localhost:9092 --list`, interval **10 s**.
- ZooKeeper: `cub zk-ready 127.0.0.1:2181 5`, interval **10 s**.

Script trong image xác nhận `kafka-topics` exec `kafka-run-class kafka.admin.TopicCommand`; `cub.py` cũng chạy Java `io.confluent.admin.utils.cli.ZookeeperReadyCommand`.

Mẫu chạy thủ công đúng các lệnh healthcheck trên runtime đang có tải:

| Probe | Wall time | user CPU + system CPU |
|---|---:|---:|
| Kafka | 3,258 s | 4,696 + 0,534 = **5,230 CPU-s** |
| ZooKeeper | 2,308 s | 2,437 + 0,414 = **2,851 CPU-s** |

Nguồn: [Kafka](./product-bff-timeout-evidence-2026-10-16/kafka-health-cost.txt), [ZooKeeper](./product-bff-timeout-evidence-2026-10-16/zookeeper-health-cost.txt). CPU-s có thể lớn hơn wall time vì nhiều thread dùng nhiều core. Đây là một mẫu ở điều kiện đo, không phải thời gian cố định mọi lần probe; interval còn cộng thời gian thực thi nên không diễn giải là chính xác 6 vòng/phút.

Đây là **nguồn tranh chấp tài nguyên định kỳ được xác minh**, ngay cả khi broker không xử lý traffic đáng kể. Nó phù hợp với việc Docker stats có spike Kafka/ZooKeeper; không đủ để kết luận các spike đó gây một timeout Product cụ thể khi không có timeline cùng request. Chưa chạy A/B thay healthcheck để đo tác động lên error rate.

### 5.4 Máy local có áp lực bộ nhớ nhưng chưa có chứng minh nhân quả cho timeout

Windows có khoảng 15,25 GiB RAM khả dụng vật lý. Trong sampling baseline có lúc chỉ còn **91 MiB AvailableMBytes**, các phase public-stack có mức thấp nhất **370–416 MiB**. Có thời điểm `PagesInput/sec` lên hàng chục nghìn; snapshot process có `vmmemWSL` khoảng 5,0 GiB private working set và Memory Compression khoảng 2,3 GiB.

Counter đọc trang có thể gồm file-backed/memory-mapped pages, **không đồng nhất toàn bộ với đọc pagefile**. Linux memory PSI ở các snapshot đã lấy không báo stall. Đây là bằng chứng cần quản lý headroom host/WSL, không phải chứng minh paging làm BFF pause ở các request lỗi lịch sử.

Product giới hạn heap 1 GiB; BFF image dùng `MaxRAMPercentage=75`, container không có memory limit. JVM BFF thấy heap max khoảng **11,16 GiB**; heap committed ở một snapshot baseline chỉ khoảng **208 MiB**. **Heap max không phải bộ nhớ thực đang tiêu thụ**, nên không dùng riêng con số 11 GiB để kết luận OOM hoặc GC.

### 5.5 Cold initialization đã được chứng minh và sửa từ trước

[Điều tra 11/10](../frontend/cart-toast-fix-product-latency-investigation-2026-10-11.md) đã tái hiện class-loading/ORM/transport lần đầu: GetSku server 509,4 ms; buyer HTTP 384,2 ms. [Bản sửa warm-up/readiness](../frontend/product-cold-start-fix-report-2026-10-11.md) đưa chi phí này vào startup và giữ nguyên budget.

Không dùng nguyên nhân đã sửa này để giải thích mặc định mọi timeout khi đang dùng liên tục. Warm-up một sample vẫn chưa bảo đảm mọi shape dữ liệu, mọi code branch hoặc idle dài đều có cùng latency; cần trace đúng lần lỗi.

## 6. Việc nên làm tiếp theo, theo thứ tự

1. **Thu breakdown đồng thời ở đúng lần tự phát**, cùng request ID ở BFF và Product. BFF cần thời điểm dispatch/connect/first-byte/body-decode, thời điểm timer dự kiến/thực chạy; Product cần received/transaction-begin/acquire/JDBC/assemble/serialize. JFR hoặc tracing phải bao phủ cả hai JVM. Thiếu bằng chứng này là rào cản để chốt root cause, không phải thiếu thêm một benchmark cùng điều kiện đã pass.
2. **Giảm nguồn tải nền đã xác minh và đo A/B**: healthcheck Kafka/ZooKeeper đang trả chi phí JVM startup liên tục. Chọn readiness probe có ý nghĩa và nhẹ hơn, hoặc điều chỉnh tần suất phù hợp; không đổi thành TCP-open rồi coi đó là broker-ready nếu không đáp ứng semantics cần thiết.
3. **Đặt ngân sách RAM/CPU cho cả stack local**, gồm headroom cho Windows/WSL; đánh giá heap/limit từng JVM bằng live set thực. Không cấp 75% tổng VM cho từng service hoặc cộng các heap max như thể chúng được cấp riêng.
4. **Bảo vệ buyer-read bằng deadline/admission và SQL timeout** theo ADR riêng. Đây là việc giảm làm thừa/hạn chế đổ vỡ khi quá tải; không gọi nó là bản sửa root cause lịch sử nếu chưa có trace và kiểm chứng. Giảm Hikari timeout 20 s xuống 500 ms riêng lẻ vẫn không bảo đảm kết thúc trước BFF 400 ms.
5. **Tối ưu số round trip/connection hold khi số đo chỉ ra cần thiết**. Giữ nguyên tính đúng của category/attribute hiện hành. Không tự tăng pool hoặc thêm cache/retry để che timeout trước khi đo contention DB và khả năng tài nguyên.

## 7. Giới hạn và trạng thái cuối

- Catalog nhỏ, ba slug, các phase ngắn, bộ sinh tải cùng máy; đây không phải chứng nhận production capacity hay soak test/idle test.
- Chưa chạy toàn bộ stack 28+ container và workload ghi/Temporal/Stripe cùng lúc. Không có full-stack failure recording mới. Không suy ra các service hiện chưa chạy không thể gây tranh chấp tài nguyên khi chạy thật.
- Phép đo đọc mới đều thành công không phủ nhận các log lỗi tự phát đã lưu. **Root cause của các lỗi đó vẫn mở.**
- Không sửa code ứng dụng, timeout, pool hoặc contract. Java instrumentation chỉ có ở container chẩn đoán đã xóa. Không chạy test suite ghi/truncate trên database thật.
- Đã dừng lại các container được khởi động cho điều tra và xóa hai container chẩn đoán; cuối phiên chỉ `api-gateway` chạy, đúng trạng thái đầu. Xem [final-containers.txt](./product-bff-timeout-evidence-2026-10-16/final-containers.txt).
