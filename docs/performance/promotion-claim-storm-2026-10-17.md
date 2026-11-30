# Mô phỏng flash sale Promotion: 1000 người tranh 100 suất — 17/10/2026

**Kết luận:** logic claim đúng tuyệt đối trong mọi lần chạy (đúng 100 suất, không ai nhận hai lần). Mô phỏng lộ ra một lỗi hiệu năng ở cách nạp script Lua: bước Lua claim mất 12,7–14,9 giây cho 1000 request đồng thời. Sau khi sửa còn 0,12 giây; toàn bộ 1000 request xong trong 1,6–2,8 giây (trước đó 12,5–14,4 giây). Đây là đo trên một máy phát triển, không phải SLO.

Ngày lập báo cáo: 17/10/2026. Số liệu thô: [promotion-claim-storm-evidence-2026-10-17/](./promotion-claim-storm-evidence-2026-10-17/).

## 1. Cách mô phỏng

| Thành phần | Chi tiết |
|---|---|
| Test | [`ClaimStormSimulationTest`](../../java/services/promotion-service/src/test/java/com/platform/promotionservice/integration/ClaimStormSimulationTest.java), chỉ chạy khi `PROMOTION_CLAIM_STORM=true` |
| Hạ tầng | PostgreSQL 16 và Redis 7.2 thật qua Testcontainers, chạy từ container Maven (`docs/promotion/development.md`) |
| Máy | Docker trên Windows, 16 CPU, khoảng 16 GB RAM |
| Tầng được gọi | Thẳng `ClaimService`; **bỏ qua HTTP/Gateway** |
| Tải | Mỗi request một thread, tất cả được thả cùng lúc bằng một latch: 1000 request đồng thời (khắt khe hơn Tomcat 200 thread) |
| Cấu hình thật | Hikari `maximum-pool-size: 16`, Redis `timeout: 2s`, voucher `LIMITED_CLAIM` với `total_claim_quantity = 100` |
| Biến cấu hình | `PROMOTION_STORM_USERS` / `QUOTA` / `ROUNDS` / `CRASHED`, mặc định 1000 / 100 / 5 / 30 |

Bốn kịch bản:

- **A:** 1000 user, mỗi user 1 request, lặp 5 vòng (mỗi vòng một promotion mới).
- **B:** mỗi user bấm đúp (2 request đồng thời), tổng 2000 request.
- **C:** 30 user giả lập API chết ngay sau `SPOP` (chỉ chạy Lua, không persist); sau đó chạy sweeper để cứu.
- **D:** đo riêng từng tầng (Redis GET, `SELECT 1`, preflight ví, Lua claim) dưới cùng cú nổ 1000 request, để định vị chỗ chậm. Không có khẳng định.

## 2. Tính đúng đắn

Kết quả giống nhau ở mọi lần chạy, trước và sau khi sửa.

| Kịch bản | Request | Tạo mới | Replay | `OUT_OF_STOCK` | `CLAIM_PENDING` | Lỗi lạ |
|---|---:|---:|---:|---:|---:|---:|
| A (5 vòng) | 1000 / vòng | 100 | 0 | 900 | 0 | 0 |
| B | 2000 | 100 | 100 | 1800 | 0 | 0 |
| C | 1000 | 70, cộng 30 pending được sweeper cứu đủ | 0 | 900 | 0 | 0 |

Sau mỗi lần chạy kịch bản A và B, test khẳng định các điều sau và đều đạt (kịch bản C có bộ khẳng định riêng ở cuối mục này):

- Có đúng 100 ví của 100 chủ khác nhau.
- Có đúng 100 claim `CLAIMED` (100 chủ khác nhau), không còn claim `AVAILABLE`.
- `claimed_quantity` bằng 100.
- Mỗi ví khớp claim cùng chủ và cùng `claimed_campaign_revision` lúc nhận.
- Pool, `pending_claims:data` và `pending_claims:index` trong Redis về 0; `claimed_users` có đúng 100 phần tử.
- 100 `claim_id` phát ra đều khác nhau.
- Tập user được báo thành công trùng đúng tập chủ ví.
- Chỉ có `OUT_OF_STOCK` làm lỗi từ chối, không có `ALREADY_CLAIMED` hay `FINAL_COMMAND_STATE_INCONSISTENT`.

Kịch bản C khẳng định: số pending còn lại sau cú nổ bằng số user "crash" đã bốc được suất (30); số ví trước sweep bằng số request tạo mới (70); sweeper persist đủ 30; sau sweep có đúng 100 ví của 100 chủ khác nhau, `claimed_quantity` bằng 100, không còn claim `AVAILABLE`, pool và pending Redis về 0, không có lỗi lạ.

## 3. Lỗi hiệu năng

### Triệu chứng

Lần chạy đầu: p50 khoảng 7 giây, khoảng 70 request/giây. Cùng lúc đó Redis GET cho 1000 request chỉ mất 0,3 giây, nên nghẽn không nằm ở Redis.

### Đo từng tầng (kịch bản D)

Thời gian xử lý hết cả 1000 request đồng thời, đơn vị giây:

| Tầng | Trước sửa (lần 1 / lần 2) | Sau sửa |
|---|---:|---:|
| Redis GET | 0,31 / 0,31 | 0,09 |
| `SELECT 1` (PostgreSQL) | 0,43 / 0,55 | 0,27 |
| Preflight ví (JPA) | 0,87 / 1,14 | 0,46 |
| **Lua claim (script nạp từ file)** | **12,7 / 14,9** | **0,12** |
| Lua claim (script nạp từ chuỗi) | không đo / 0,154 | 0,12 |

Mẫu đối chứng trong lần đo trước sửa (lần 2): cùng script, cùng Redis, cùng thao tác, chỉ khác cách nạp, mất **0,154 giây** so với **14,9 giây**. Đây là bằng chứng nhân quả chính.

### Nguyên nhân

[`LuaScripts`](../../java/services/promotion-service/src/main/java/com/platform/promotionservice/infrastructure/redis/LuaScripts.java) nạp script bằng `setLocation(new ClassPathResource(...))`. Với script kiểu `Resource`, Spring Data Redis (chạy trong JVM của ứng dụng, **không phải Redis**) kiểm tra file có bị sửa không (`isModified()`, tức stat file/jar) bên trong một khối `synchronized` dùng chung cho cả JVM, ở mỗi lần thực thi. 1000 thread muốn chạy script phải xếp hàng tuần tự qua khóa đó, mỗi thread giữ khóa khoảng 12 ms để làm I/O, rồi mới gửi `EVALSHA` sang Redis. Redis chạy Lua chỉ vài micro giây và gần như rảnh trong suốt thời gian đó.

Lỗi không ảnh hưởng tính đúng đắn (kết quả vẫn đúng), chỉ ảnh hưởng độ trễ. Test cũ chỉ chạy vài thread nên không lộ ra.

**Mức độ chắc chắn:** nhân quả được xác nhận bằng thí nghiệm A/B ở trên. Cơ chế chi tiết ("stat file trong khối `synchronized`") dựa trên hiểu biết về cách `DefaultRedisScript` hoạt động; **chưa chụp thread dump** để thấy trực tiếp các thread chờ khóa.

### Cách sửa

`LuaScripts.load(...)` đọc nội dung script đúng một lần lúc khởi động và tạo `DefaultRedisScript` từ chuỗi. Script từ chuỗi không có bước kiểm tra "file bị sửa", nên không còn I/O trong vùng khóa. Thay đổi áp dụng cho cả 5 script (claim, reserve, confirm prepare, confirm finalize, cancel). Đổi lại, sửa file `.lua` cần khởi động lại service mới nhận, đúng với quy trình deploy bình thường vì script nằm trong jar.

## 4. Hiệu năng trước và sau khi sửa

### Trước khi sửa (nạp script từ file)

| Kịch bản | Thời gian xử lý hết | Thông lượng | p50 | p95 | p99 | Max |
|---|---:|---:|---:|---:|---:|---:|
| A (5 vòng) | 12,5–14,4 s | 69–80 req/s | 6,8–7,9 s | 11,8–13,6 s | 12,3–14,2 s | 12,5–14,4 s |
| B (2000 request) | 25,3 s | 79 req/s | 13,2 s | 23,8 s | 24,7 s | 25,1 s |
| C | 12,2 s | 82 req/s | 6,6 s | 11,6 s | 12,0 s | 12,2 s |

### Sau khi sửa (nạp script một lần từ chuỗi)

| Kịch bản | Thời gian xử lý hết | Thông lượng | p50 | p95 | p99 | Max |
|---|---:|---:|---:|---:|---:|---:|
| A (5 vòng) | 1,6–2,8 s | 356–641 req/s | 1,2–2,2 s | 1,5–2,6 s | 1,5–2,7 s | 1,5–2,8 s |
| B (2000 request) | 2,8 s | 718 req/s | 1,9 s | 2,5 s | 2,7 s | 2,8 s |
| C | 1,3 s | 785 req/s | 0,9 s | 1,1 s | 1,2 s | 1,3 s |

### So sánh (kịch bản A)

| Chỉ số | Trước | Sau | Thay đổi |
|---|---:|---:|---|
| Thời gian xử lý hết 1000 request | 12,5–14,4 s | 1,6–2,8 s | khoảng 5–8 lần nhanh hơn |
| Thông lượng | 69–80 req/s | 356–641 req/s | khoảng 5–8 lần |
| p99 | 12,3–14,2 s | 1,5–2,7 s | khoảng 5–8 lần |

Riêng bước Lua nhanh hơn khoảng 100 lần (12,7 giây xuống 0,12 giây). Toàn bộ request chỉ nhanh hơn 5–8 lần vì phần còn lại là PostgreSQL và Hikari (16 connection mà 1000 request cùng chờ), chưa bị đụng tới.

## 5. Test suite sau các thay đổi

`mvn test` toàn bộ promotion-service: **96 test, 0 lỗi, 7 bị skip** (các test gated bằng biến môi trường, gồm benchmark và mô phỏng này).

## 6. Giới hạn của số đo

- Một máy phát triển, Docker trên Windows; gọi thẳng `ClaimService`, bỏ qua HTTP/Gateway, TrustedIdentityFilter, serialization. Dùng để so sánh trước/sau và kiểm đúng/ổn định, **không phải SLO**.
- File script khi đo nằm trên bind mount của Docker Desktop, nơi mỗi lần stat file chậm hơn nhiều so với đĩa thường hoặc jar trong image. Mức chậm của lỗi này trên production có thể nhẹ hơn 12,7 giây. **Chưa đo trên jar trong image production.** Cái khóa toàn cục và I/O trong nó thì giống nhau.
- "Thông lượng" là 1000 request chia cho thời gian xử lý của một cú nổ duy nhất, không phải thông lượng ổn định theo thời gian.
- Các vòng A sau khi sửa nhanh dần (vòng 1: 2,8 s, vòng 5: 1,6 s): hiệu ứng làm nóng (JIT, connection pool), không phải khác biệt logic.
- Số đo từng tầng dao động giữa các lần chạy (Redis GET: 0,31 giây trước sửa, 0,09 giây sau sửa dù không đụng tới Redis); đọc theo bậc độ lớn, không đọc từng con số.
- Chưa mô phỏng: Redis chết giữa chừng, DB chết hoặc chậm giữa chừng (nhánh `CLAIM_PENDING`), nhiều instance promotion-service chạy song song, đường HTTP đầy đủ.

## 7. Tái hiện

Từ thư mục gốc repo, theo công thức Testcontainers trong container Maven (`DOCKER_HOST`, `TESTCONTAINERS_HOST_OVERRIDE`, `-Dapi.version=1.44`):

```bash
MSYS_NO_PATHCONV=1 docker run --rm \
  -v /var/run/docker.sock:/var/run/docker.sock \
  -v "//c/Users/ASUS/MyProjects/e-commerce-microservices://repo" \
  -v "promotion-mvn-repo://root/.m2" \
  --add-host=host.docker.internal:host-gateway \
  -e DOCKER_HOST=unix:///var/run/docker.sock \
  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal \
  -e TESTCONTAINERS_RYUK_DISABLED=true \
  -e PROMOTION_CLAIM_STORM=true \
  -w //repo/java/services/promotion-service \
  maven:3.9-eclipse-temurin-21 \
  mvn -B test -Dtest=ClaimStormSimulationTest '-DargLine=-Dapi.version=1.44'
```

Số liệu in ra dòng `SIM|...` trong output của Maven. Để chỉ chạy phần đo từng tầng, thêm `#stageBreakdown` sau tên lớp.

## 8. Liên quan

- Thiết kế Redis keyspace và Lua: [`docs/promotion/data.md`](../promotion/data.md) §6–7 (đã ghi cách nạp script).
- Mô tả test: [`docs/promotion/development.md`](../promotion/development.md).
- Workflow claim: [`docs/promotion/workflows.md`](../promotion/workflows.md) (WF-PROMO-003).
