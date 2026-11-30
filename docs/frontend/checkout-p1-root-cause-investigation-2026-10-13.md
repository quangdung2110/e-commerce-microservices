# Điều tra hai lỗi P1 Checkout — 13/10/2026

Cập nhật sau điều tra: đã [bổ sung warm-up và đo lại lượt đầu/idle 15 phút](./checkout-warmup-retest-2026-10-13.md),
giữ nguyên timeout. Báo cáo này giữ bằng chứng và mức kết luận của lượt điều tra gốc.

Phạm vi: `CHECKOUT_UNAVAILABLE` của Preview và `VOUCHER_OPTIONS_UNAVAILABLE` trong [lượt Cart E2E](./e2e-cart-test-report-2026-10-13.md). Điều tra bằng log gốc, counters runtime, Redis latency histogram, source và Java Flight Recorder (JFR) trên JVM chẩn đoán chạy **đúng JAR hiện có**. Không sửa source nghiệp vụ hoặc tăng timeout.

## Kết luận

1. **Voucher: nguyên nhân trực tiếp đã xác nhận là Promotion trả kết quả sau giới hạn chờ của Checkout.** Checkout chờ `promotion_options` tối đa 1.000 ms, timeout ở 1.017 ms. Promotion không trả lỗi nghiệp vụ hay từ chối quyền: counter server ghi nhận lời gọi thành công HTTP 200. Đối chiếu counter với sáu probe sau đó cho thấy lượt cũ tốn khoảng **ít nhất 2,2 giây** ở phía server. DNS/TCP của Checkout chỉ khoảng 3,8 ms. Profile tái hiện chi phí lớn ở đường Discovery lần đầu: Hibernate dựng query interpretation/SQL AST, khởi tạo Redis pipeline và nạp các lớp DTO/Redis. Startup hiện không chạy đường read này. **Cold path của Promotion chưa được chuẩn bị trong startup, trong khi caller chỉ có ngân sách 1 giây**, là nguyên nhân có bằng chứng mạnh nhất; chưa có profile tại thời điểm lỗi gốc để chia chính xác 2,2+ giây cho từng bước.
2. **Preview: xác nhận timeout nằm ở vòng đời gọi Redis phía Checkout, không có bằng chứng Lua chạy chậm 200 ms.** Tất cả EVALSHA kể từ khi Redis khởi động nằm trong bucket ≤8,454 ms; không eviction, rejected connection hoặc lỗi command. Lượt lỗi là Preview nghiệp vụ đầu tiên sau startup, dù SCRIPT LOAD và warm-up HTTP/gRPC đã xong hơn 15 phút trước đó. JFR của JVM mới xác nhận readiness/SCRIPT LOAD chưa khởi tạo đường `DefaultReactiveScriptExecutor`/EVALSHA/converters; các lớp này mới nạp khi Preview đầu chạy. **Khoảng trống warm-up ở đường thực thi/đọc kết quả Lua đã xác nhận.** Tuy nhiên probe không tái hiện lại HTTP 503, nên chưa đủ bằng chứng khẳng định chính xác việc nạp lớp, GC, lịch chạy thread hay network scheduling nào khiến lượt gốc vượt 200 ms. Đây vẫn là phần nguyên nhân sâu cần xác nhận thêm, không được trình bày thành “Redis server bị quá tải”.

Hai lỗi cùng thuộc nhóm request đầu phải trả chi phí khởi tạo chưa được startup bao phủ; mức chứng minh khác nhau. Voucher đã chứng minh provider chậm hơn caller budget. Preview mới chứng minh vị trí timeout, loại trừ Lua execution dài và xác nhận cold-path gap; không có JFR/packet timeline của lỗi gốc để quy toàn bộ độ trễ cho một thành phần.

## 1. Voucher options: lời gọi bị client hủy trước khi server hoàn thành

Request gốc:

- Thời gian: **10:53:45 UTC+7**; request `e979450a-8c31-4748-9fef-a3000bded07e`, trace `6891de3c59b8762325a61b9cd3fb976c`.
- `DependencyGuard`: `dependency=promotion_options`, `outcome=timeout`, `budget_ms=1000`, `duration_ms=1017`.
- Public route trả `503 VOUCHER_OPTIONS_UNAVAILABLE`, tổng 1.134 ms. Không có `contract_violation`, `bulkhead_full`, `circuit_open` hay upstream 401/403 trong log của request này.
- Giới hạn toàn route voucher options là 1.500 ms; giới hạn dependency thực tế là 1.000 ms. Request chưa cạn route deadline hoặc bị feature flag tắt: nó đã gọi dependency và kết thúc ở timeout.

[Log gốc và warm-up](./checkout-p1-investigation-evidence-2026-10-13/original-incident.json).

Đối chiếu metrics runtime:

| Tín hiệu | Số đo / ý nghĩa |
|---|---|
| Promotion `http_server_requests` cho options | 7 request, tất cả HTTP 200, tổng **3.396,512 ms**. Sáu request là probe mới có timestamp/request ID; lời gọi trước đó là lời gọi options trong E2E. |
| Sáu probe trực tiếp mới | Tổng client end-to-end **1.176 ms**; từng lượt: 979, 41, 35, 44, 44, 33 ms. Thời gian client có cả khởi tạo Node fetch/network/decode, nên không được gọi toàn bộ 979 ms là server time. |
| Phần còn lại của tổng server | Khoảng **≥2.220,512 ms** thuộc lời gọi trước đó, dùng tổng client của probe làm mức trừ bảo thủ. Đây là suy ra từ counters, không phải một span server riêng theo request ID. Sai số ở ranh giới gửi/đọc response không làm thay đổi kết luận “vượt 1 giây”. |
| DNS của Checkout → Promotion | Một resolve, tổng **2,719 ms**. |
| TCP của Checkout → Promotion | Một connect, tổng **1,078 ms**. |
| Thời gian gửi body | **2,424 ms**; không phải upload body lớn. |

Kết luận: tại server có một kết quả HTTP 200 hoàn tất muộn; client đã hết ngân sách và báo 503. Không có căn cứ coi đây là voucher sai dữ liệu, lỗi auth hay DNS/connect chậm. [Metrics](./checkout-p1-investigation-evidence-2026-10-13/live-metrics.txt), [phép đối chiếu](./checkout-p1-investigation-evidence-2026-10-13/counter-cross-check.json), [probe](./checkout-p1-investigation-evidence-2026-10-13/warm-baseline.jsonl).

Profile độc lập trên Promotion mới, cùng JAR và JVM options với service thật; chỉ tắt workers/Kafka consumer ở **JVM chẩn đoán**, port 8086, không thay PID 1:

- Đọc health trước để tách chi phí khởi tạo Node HTTP/Tomcat endpoint chung. Options đầu **426 ms**, năm lượt sau **24–27 ms**.
- Trong cửa sổ options đầu có **576 class loads**, **0 ms GC pause**.
- Stack xác nhận Hibernate dựng `ConcreteSqmSelectQueryPlan.buildCacheableSqmInterpretation` → `StandardSqmTranslator` → `BaseSqmToSqlAstConverter`.
- Redis cache path mới khởi tạo `DefaultStringRedisConnection` qua `SnapshotCache.currentVersion`/`PromotionSnapshotService.findAll`; JFR có hai lần connect Redis khoảng **14,577 ms** và **6,529 ms**.
- Code Discovery chạy wallet scan, public scan, snapshot batch và eligibility/rule evaluation trước khi dựng DTO. Startup JPA validate/Flyway/health không chạy đầy đủ chuỗi này. `ClientTransports.probePath()` chỉ có Cart và User; Product có probe riêng, **Promotion không có representative read probe**.

Profile này chứng minh first-use overhead của đúng đường read, nhưng không tái hiện 2,2+ giây của incident. JAR/host file cache, scheduling và workers của lượt chẩn đoán khác lượt gốc; không lấy 426 ms thay cho thời gian incident.

[Cold probe](./checkout-p1-investigation-evidence-2026-10-13/cold-promotion.jsonl), [JFR summary](./checkout-p1-investigation-evidence-2026-10-13/promotion-first-request-profile.txt), [log JVM chẩn đoán](./checkout-p1-investigation-evidence-2026-10-13/diag-promotion.log).

Dữ liệu hiện có chỉ **6 campaign, 9 promotion, QA không có wallet**, probe trả một option. SELECT public discovery hiện chạy **0,226 ms** (planning 1,068 ms). Hikari có 4 idle connections, không pending và không connection timeout. Các số này không chứng minh database chưa từng chậm ở incident; chúng không ủng hộ giả thuyết “hàng trăm voucher/N+1 hoặc pool cạn” ở fixture đang dùng. [Query plan và counts](./checkout-p1-investigation-evidence-2026-10-13/promotion-data-and-query-plan.txt), [pool](./checkout-p1-investigation-evidence-2026-10-13/promotion-db-pool.txt).

## 2. Preview: timeout Redis không đồng nghĩa Lua server chậm

Request gốc **10:52:01 UTC+7**, request `90cc33ac-546b-4893-a362-21a8d955e204`, trace `4b0dbb7c3ee8511357c18f7d1ffb834c`:

- `RedisUnavailableException: redis peek_preview failed`, cause `TimeoutException: ... within 200ms in 'next'`.
- Timer được đặt ở `SessionStore.run()` quanh publisher Redis, gồm thực thi phía client và nhận/đọc kết quả, không chỉ thời gian Lua trên Redis server. Lỗi generic `CHECKOUT_UNAVAILABLE` là mapping fail-closed, không phải bằng chứng node Redis mất kết nối.
- Toàn request **4.852 ms**. Counter `peek_preview` của tám lượt (gồm lượt lỗi và các probe) chỉ có tổng **376,442 ms**. Vì vậy ít nhất khoảng **4.475,558 ms** của lượt lỗi nằm ngoài vùng timer `peek_preview`; không được gán toàn bộ 4,85 giây cho Redis.
- Retry cùng request **200** trong 1.313 ms, sau đó Submit/Order/payment thành công.

Redis server:

- Histogram tất cả **19 EVALSHA** từ khi instance khởi động: mọi command nằm trong bucket **≤8,454 ms**. Histogram không tính thời gian chờ network hoặc scheduling ngoài execution của command.
- Trước probe chẩn đoán, slowlog 10 ms chỉ có `HELLO` 11,541 ms ở startup; không có Lua ≥10 ms. SCRIPT LOAD đã hoàn thành ở startup; không có NOSCRIPT/command error trong counters.
- `evicted_keys=0`, `rejected_connections=0`, `failed_calls=0`. Không có OOM hoặc CPU quota throttling trong cgroup của Checkout/Promotion. Điều này không loại trừ toàn bộ contention của host hay pause JVM ở thời điểm cũ.

[Redis histogram](./checkout-p1-investigation-evidence-2026-10-13/redis-lua-histogram.txt), [commandstats](./checkout-p1-investigation-evidence-2026-10-13/redis-commandstats.txt), [stats](./checkout-p1-investigation-evidence-2026-10-13/redis-stats.txt), phép đối chiếu trên.

Khoảng trống startup đã xác nhận trong code/runtime:

- Checkout start **10:36:38**, HTTP/gRPC warm-up hoàn tất **10:36:39**; Lua scripts được nạp. Preview nghiệp vụ đầu chỉ đến **10:51:56**.
- `CheckoutConfig.loadScripts()` chỉ gọi SCRIPT LOAD; readiness kiểm SCRIPT EXISTS. Chúng chưa chạy `redis.execute(...).next()` với return type MULTI như `peek_preview`.
- Trên JVM Checkout mới, readiness **200** trước probe. Preview đầu với giỏ QA rỗng trả đúng `422 CART_EMPTY` trong **218 ms**; năm lượt sau **13–16 ms**. Không tạo quote, giữ stock hoặc Order trong probe này.
- Timer `peek_preview` đầu **47,735 ms**; tổng sáu lượt **55,695 ms**, tức năm lượt sau trung bình khoảng **1,592 ms**.
- JFR trong request đầu ghi **347 class loads**, **0 ms GC pause**. `ReturnType` nạp 9,351 ms từ `DefaultReactiveScriptExecutor`; `LettuceConverters` nạp 5,305 ms từ `LettuceReactiveScriptingCommands.evalSha`. Đây là đường chưa được SCRIPT LOAD/readiness làm nóng.

[Cold Checkout](./checkout-p1-investigation-evidence-2026-10-13/cold-checkout.jsonl), [timer riêng](./checkout-p1-investigation-evidence-2026-10-13/diag-checkout-redis-metrics.txt), [JFR summary](./checkout-p1-investigation-evidence-2026-10-13/checkout-first-request-profile.txt).

Probe không vượt timer 200 ms nên **chưa tái hiện HTTP 503**. Nguyên nhân client-first-use có bằng chứng, nhưng không thể xác nhận chính xác loại delay của 200 ms ở incident đã qua khi không có JFR/packet timeline lúc đó. Các event ngủ ~100 ms của `lettuce-timer` trong JFR là tick bình thường của HashedWheelTimer, không phải bằng chứng Redis mất 100 ms mỗi request.

## Hướng xử lý phù hợp với bằng chứng

1. Chuẩn bị **đường Lua read và decode thực tế** trước readiness bằng probe read-only trên namespace không có dữ liệu khách hàng; có startup budget riêng và chờ hoàn thành. SCRIPT LOAD/EXISTS không thay thế việc này. Đo thêm từ lúc subscribe → command dispatched → server execution → result decoded để lần lỗi kế tiếp xác định đúng đoạn chậm.
2. Với Promotion, chuẩn bị query interpretation, DTO/JSON codec và Redis batch/cache connection bằng read-only startup path có dữ liệu kỹ thuật an toàn; không save/claim/reserve voucher, không warm-up các financial/write command. Bổ sung timing theo request ID tại server cho parse/wallet scan/public scan/cache/evaluation/serialize để kiểm nguyên nhân 2,2+ giây trực tiếp.
3. Sau đó đo cold/warm/idle dưới tải đại diện và p95/p99, rồi mới đánh giá lại budget 200/1.000 ms. Không tăng timeout hoặc thêm retry mù để che failure. Public Preview replay/cùng key vẫn cần giữ; voucher options thất bại không được invalidate quote hoặc đổi discount đã xác nhận.

Đây là đề xuất sau điều tra, **chưa phải fix đã áp dụng**. Chưa có kết quả production hay load test để chứng nhận timeout mới.

## Trạng thái cuối và evidence

Hai JVM chẩn đoán đã dừng theo đúng PID riêng, PID 1 và port phục vụ chính không bị restart. Các service có healthcheck đều healthy. Giỏ QA không bị thay đổi; probe Cart rỗng chỉ đọc, không tạo quote/Order/payment. JFR tắt các event ghi environment/system properties; report không ghi credential, token hay payload nhạy cảm. Giữ raw JFR và các summary trong [evidence](./checkout-p1-investigation-evidence-2026-10-13/).

Source đối chiếu: `SessionStore.run/ready/loadScripts`, `CheckoutConfig`, `ClientTransports.probePath`, `DependencyGuard.call`, `VoucherOptionsService`, `DiscoveryService`, `PromotionSnapshotService`, `PromotionRepository` và cấu hình `application.yml` của hai service. JAR checksum và JVM/process/resource state được lưu riêng để truy vết runtime thật.
