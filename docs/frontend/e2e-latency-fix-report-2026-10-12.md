# Bản sửa latency Checkout/PDP và kết quả kiểm thử — 12/10/2026

Đã triển khai warm-up outbound trước readiness, bổ sung số đo client/server và đồng bộ tài liệu backend. **222 test tự động đạt.** Checkout lấy được quote và các nhánh trước đây bị chặn đã chạy được trên UI. PDP DRAFT trả trang 404 đúng sau startup. Tuy nhiên, **PDP vẫn có một Product timeout sau khoảng nghỉ dài**; chưa thể kết luận hai sự cố đã được loại bỏ hoàn toàn.

Phạm vi được phê duyệt tiếp nối [báo cáo đợt E2E](./e2e-wave-test-report-2026-10-12.md): sửa cơ chế khởi tạo và quan sát độ trễ, giữ các deadline nghiệp vụ và kiểm tra lại. Báo cáo này thay thế kết luận “chỉ báo cáo, chưa sửa” của đợt trước cho phần latency.

## Thay đổi đã triển khai

Checkout và Product Detail BFF chạy `ApplicationRunner` một lần trên **chính HTTP pool/WebClient và Product gRPC channel dùng cho request thật**. `HttpClient.warmup()` khởi tạo tài nguyên local; probe còn đi qua WebClient codec/observation và chờ provider phản hồi. Jackson readers được resolve khi tạo client. Chỉ bắt đầu kết nối gRPC bằng `getState(true)` không bảo đảm RPC đầu tiên đã sẵn sàng, nên Checkout chờ một `GetBatchSkus` đọc hoàn tất.

Probe Checkout dùng Cart/User GET với UUID zero và Product `GetBatchSkus` với SKU zero. BFF GET một slug warm-up của Product, chấp nhận 200/404. Mặc định ba round, mỗi probe tối đa 5 giây, tổng startup tối đa 30 giây, có tối đa hai retry backoff 100–500 ms mỗi round. Connect timeout vẫn dùng cấu hình client hiện hành. Không tạo quote, reserve, Order hoặc Payment trong startup.

Boot chưa quảng bá `ACCEPTING_TRAFFIC` khi runner còn chạy; thất bại thì startup thất bại. Orchestrator phải tôn trọng readiness. Compose chờ Product healthy cho BFF, và Redis/Cart/User/Product healthy cho Checkout. Readiness runtime vẫn kiểm tra local; Inventory/Promotion/Order và Inventory/Review của BFF không trở thành dependency bắt buộc của readiness. HTTP pools được dispose khi context đóng.

Các số đo mới gồm DNS/connect/response và pool pending acquire của Reactor Netty, JSON decode, thời gian warm-up, failure log kèm dependency/budget/request_id/trace_id. Product RPC có timing ở Checkout và interceptor ở Product server để đối chiếu cùng request. URI metric label dùng tên dependency, không dùng slug, token hoặc customer ID. Headers/transport timing bao gồm queue, scheduling, network và server; server handling cũng là elapsed time, không đồng nghĩa CPU hoặc DB time.

Deadline Cart/User 500 ms, Product của Checkout 1000 ms, Product của BFF 400 ms và các guard/cancellation/fail-closed giữ nguyên. Không thêm retry dependency trong request nghiệp vụ, không có worker warm-up định kỳ.

Code chính: [Checkout ClientTransports](../../java/services/checkout-service/src/main/java/com/ecommerce/checkout/client/ClientTransports.java), [ProductCallTiming](../../java/services/checkout-service/src/main/java/com/ecommerce/checkout/client/ProductCallTiming.java), [BFF ClientTransports](../../java/services/product-detail-bff/src/main/java/com/ecommerce/pdp/client/ClientTransports.java), [ProductRpcTiming](../../java/services/product-service/src/main/java/com/platform/productservice/infrastructure/grpc/ProductRpcTiming.java).

Tài liệu đã đồng bộ: Checkout [architecture](../checkout/architecture.md), [operations](../checkout/operations.md), [ADR-014](../checkout/decisions/ADR-014-resilience-budget-and-mesh-gateway-split.md); BFF [architecture](../product-detail-bff/architecture.md), [operations](../product-detail-bff/operations.md), [ADR-004](../product-detail-bff/decisions/ADR-004-resilience-budget-and-mesh-split.md); [Product operations](../product/operations.md). Chưa có bằng chứng deadline hoặc error mapping cũ sai thiết kế; phần bổ sung là startup lifecycle và diagnostics.

## Build và kiểm tra tự động

| Bộ kiểm tra | Test | Failure / error / skipped |
|---|---:|---:|
| Checkout, toàn bộ suite, 21 class | 150 | 0 / 0 / 0 |
| Product Detail BFF, toàn bộ suite, 19 class | 67 | 0 / 0 / 0 |
| Product `CatalogWarmupTest`, có interceptor timing | 5 | 0 / 0 / 0 |
| Tổng | **222** | **0 / 0 / 0** |

Regression chạy fresh application context, không gửi Preview/PDP nghiệp vụ để pre-warm trước assertion đầu tiên. Kiểm tra startup read-only, startup thất bại khi dependency bắt buộc không usable, optional provider không chặn startup, quote đầu tiên không tạo Order, phân biệt Product 404 với timeout 503 và `no-store`.

Maven chạy qua image `maven:3.9-eclipse-temurin-21` với cache volume hiện có. Các test mới được compile/chạy bằng `mvn -o test`; hai full suite chạy `mvn -o surefire:test` trên classes đã compile. Checkout dùng Docker socket cho Testcontainers. Product chỉ chạy suite liên quan, không tuyên bố toàn bộ suite Product đã chạy. [Tổng hợp Surefire](./e2e-latency-fix-evidence-2026-10-12/test-summary.json).

Ba image Product/Checkout/BFF build thành công; recreate bằng Compose `--no-deps --wait`, đều healthy. Frontend `frontend-step4` và Gateway giữ nguyên, không xóa volume hoặc reset database. [Image ID và startup time](./e2e-latency-fix-evidence-2026-10-12/runtime-images.txt).

Warm-up thực tế: BFF 1424 ms, Checkout 1406 ms, đều ba round. Product RPC startup của Checkout lần đầu 372 ms rồi 48/52 ms. [Checkout log](./e2e-latency-fix-evidence-2026-10-12/checkout-runtime.jsonl), [BFF log](./e2e-latency-fix-evidence-2026-10-12/pdp-runtime.jsonl).

## Kiểm thử trên UI sau bản sửa

Môi trường local: frontend `http://localhost:3000`, Gateway `http://localhost:8088`; Buyer QA đã có hai địa chỉ và cart baseline rỗng. Thời gian dưới đây là log UTC; duration là elapsed ở Checkout, không phải toàn bộ thời gian browser. Chỉ đánh giá nhánh thực sự đã chạy.

| Nhánh | Quan sát UI và backend | Kết quả / bằng chứng |
|---|---|---|
| PDP Product QA DRAFT sau startup | Trang không tìm thấy; không lộ Product DRAFT | Đạt; [ảnh](./e2e-latency-fix-evidence-2026-10-12/draft-404.jpg) |
| CHK03, cart rỗng | `422 CART_EMPTY`, 1185 ms lúc 13:02:03; UI báo giỏ trống, Submit disabled | Đạt; [UI](./e2e-latency-fix-evidence-2026-10-12/empty-cart-ui.txt) |
| Quote hợp lệ đầu tiên | Terra X1 128GB/Xanh, quantity 1, tổng 13.900.000 VND, `200` / 1721 ms lúc 13:04:45 | Đạt; [UI](./e2e-latency-fix-evidence-2026-10-12/valid-preview-ui.txt), [ảnh](./e2e-latency-fix-evidence-2026-10-12/valid-preview.jpg) |
| CHK02, đổi địa chỉ | Chọn địa chỉ Alternate tạo quote mới; `200` / 118 ms lúc 13:05:59 | Đạt nhánh đổi địa chỉ; [UI](./e2e-latency-fix-evidence-2026-10-12/address-change-ui.txt) |
| CHK13, quote bị thay thế | Tab thứ hai tạo quote mới; Submit quote cũ ở tab đầu bị từ chối `410 CHECKOUT_SUPERSEDED` / 156 ms | Đạt nhánh superseded; [UI](./e2e-latency-fix-evidence-2026-10-12/superseded-ui.txt) |
| CHK09, cart thay đổi | Cart tăng quantity 1→2; Submit quote quantity 1 trả `409 CART_CHANGED` / 407 ms | Đạt; [UI](./e2e-latency-fix-evidence-2026-10-12/cart-changed-ui.txt) |
| CHK04, thiếu tồn | Quantity 100 trả `422 INSUFFICIENT_STOCK` / 1996 ms lúc 15:55:32; UI chỉ đúng SKU, Submit disabled | Đạt; [UI](./e2e-latency-fix-evidence-2026-10-12/insufficient-stock-ui.txt), [ảnh](./e2e-latency-fix-evidence-2026-10-12/insufficient-stock.jpg) |
| Preview hợp lệ sau idle ngắn | Không có Checkout request giữa 15:55:32 và 15:58:23, khoảng 170 giây; quote quantity 1 `200` / 403 ms, voucher options `200` / 770 ms | Đạt trong khoảng đã đo; [UI](./e2e-latency-fix-evidence-2026-10-12/idle-valid-preview-ui.txt), [ảnh](./e2e-latency-fix-evidence-2026-10-12/idle-valid-preview.jpg) |

CHK02 chưa chạy nhánh không có địa chỉ rồi tạo địa chỉ mới; CHK13 chưa chờ quote hết hạn 20 phút trên UI. Không đánh PASS toàn bộ hai ID này; các clock/validation regression tự động không thay thế bằng chứng E2E của nhánh còn thiếu. Không Submit quote hợp lệ hoặc thực hiện thanh toán trong đợt retest.

Probe đọc bổ sung chạy 24 request PDP qua Gateway, concurrency 4: 12 ACTIVE trả 200 và 12 DRAFT trả 404; p95 324 ms, max 419 ms. Cả 12 ACTIVE có Review AVAILABLE, SKU Xanh IN_STOCK; hai SKU khác UNKNOWN không tự chứng minh timeout. Header `no-store` phù hợp payload có UNKNOWN. Không có dependency failure mới trong window này. Đây là mẫu đọc nhỏ trên local, không phải chứng nhận production SLO hay load benchmark. [Từng request](./e2e-latency-fix-evidence-2026-10-12/public-read-load.json).

## Những sự cố còn quan sát được

### Product timeout của PDP sau khoảng nghỉ dài

Lúc 15:56:27, mở PDP ACTIVE qua UI trả màn hình gián đoạn. BFF ghi Product `timeout`, budget 400 ms, elapsed 458 ms, request `6bed2b70-6ebf-4b0b-88c0-3db9f7e6b38c`, trace `f85297940caf344a44d4a57db51bf0f6`. Khoảng nghỉ tác vụ từ các lượt 13:09 tới 15:55 là khoảng 2 giờ 46 phút; không có traffic generator do agent chạy trong khoảng này, nhưng không có access log đầy đủ để khẳng định hệ thống hoàn toàn không nhận request khác. Nút **Thử lại** sau đó phục hồi PDP, hiển thị SKU Xanh còn hàng và Review 5.0/1 bài.

**Nguyên nhân trực tiếp xác nhận:** Product dependency không hoàn tất trước deadline BFF; 503 là fail-closed đúng policy. Warm-up startup chạy một lần nên không bảo đảm mọi request sau idle dài. Chưa có HTTP server trace cùng request hoặc JFR tại thời điểm này để chia 458 ms thành DNS/pool/event-loop/server/GC. Timer max ở snapshot sau đó là cửa sổ trượt và không thể dùng để phủ nhận timeout trước đó. [Log](./e2e-latency-fix-evidence-2026-10-12/pdp-runtime.jsonl), [UI](./e2e-latency-fix-evidence-2026-10-12/idle-pdp-timeout-ui.txt), [ảnh](./e2e-latency-fix-evidence-2026-10-12/idle-pdp-timeout.jpg).

Số đo gRPC cung cấp thêm bằng chứng về độ trễ sau khoảng nghỉ: Preview thiếu tồn request `15c078b5-d7d3-4fef-b1e0-0f03b9e77ac7` có transport 882 ms / headers 865 ms và **Product server handling 531 ms**. Request Preview hợp lệ tiếp theo có transport 90 ms / server 31 ms. Vì vậy ít nhất một lần chậm có phần đáng kể trong vùng xử lý server; không thể quy tất cả cho việc tạo client lần đầu. Không đồng nhất 531 ms với query DB, CPU hoặc với request HTTP PDP khác. [Hai đầu RPC](./e2e-latency-fix-evidence-2026-10-12/product-runtime.txt).

Snapshot host lúc 16:00:56 UTC còn khoảng 429 MiB RAM vật lý trống trên 15,25 GiB. Áp lực tài nguyên là yếu tố cần kiểm tra, **chưa chứng minh paging/GC là nguyên nhân**. [Dung lượng bộ nhớ](./e2e-latency-fix-evidence-2026-10-12/host-memory.json).

Hướng tiếp theo: tái hiện idle với đủ headroom, thu trace HTTP Product theo request_id và JFR/GC/scheduling ở cả BFF và Product; đối chiếu pool acquire/DNS/connect với thời gian server. Chỉ chọn sửa pool lifecycle, resource allocation hoặc server read path khi số đo chỉ ra phần chậm. Chưa có căn cứ nâng deadline, thêm retry vào hot path hoặc giữ nóng toàn hệ thống bằng polling định kỳ.

### Inventory/Review optional timeout và voucher options

PDP ACTIVE lúc 13:02:24 có Review timeout 311 ms và Inventory timeout 328 ms, budget 300 ms; lúc 13:09:45 lặp lại với 313/370 ms. UI hiển thị tồn kho UNKNOWN và Review tạm gián đoạn, Product core vẫn usable. Lần thứ hai là **timeout mới trong log**, không chỉ là UI giữ trạng thái từ cache. Các lượt đọc 15:56 và UI retry sau đó đã có Review AVAILABLE và SKU Xanh IN_STOCK. Startup hiện chỉ network-probe dependency bắt buộc Product, không warm optional provider bằng business call. Chưa chứng minh phần chậm nằm trong provider hay transport/scheduling. [BFF failure log](./e2e-latency-fix-evidence-2026-10-12/pdp-runtime.jsonl).

Voucher options đầu tiên lúc 13:04:46 trả `503 VOUCHER_OPTIONS_UNAVAILABLE`: Promotion options timeout 1007 ms trên budget 1000 ms. Quote vẫn hợp lệ; UI thông báo lỗi khu vực voucher. Lượt tiếp theo trả 200 / 491 ms, về cuối retest 200 / 770 ms và UI hiển thị voucher đầy đủ. Không có provider log tương ứng trong window được đọc để kết luận query hoặc kết nối là nguyên nhân sâu. [Checkout failure/access log](./e2e-latency-fix-evidence-2026-10-12/checkout-runtime.jsonl).

Các quan sát này là sự cố latency đã phục hồi hoặc còn cần điều tra. Không gọi là lỗi tính giá, lộ DRAFT, mất cart hoặc sai guard. Chưa có đủ bằng chứng để thay đổi thiết kế optional/readiness; nếu thay đổi sau điều tra, phải tiếp tục đồng bộ code và tài liệu service liên quan.

## Fixture và bảo toàn workspace

Cart QA đã phục hồi rỗng bằng UI. Giữ hai địa chỉ và default ban đầu; Product/campaign QA DRAFT, Review, Return/quarantine của đợt trước không bị reset. Read-only SQL xác nhận Buyer không có Order mới từ 13:00 UTC; Order 770009 vẫn REFUNDED/REFUNDED. Stock kho QA vẫn on_hand 3, available_to_sell 2, reserved/committed 0, quarantine 1. [Cart phục hồi](./e2e-latency-fix-evidence-2026-10-12/cart-restored-ui.txt), [Order](./e2e-latency-fix-evidence-2026-10-12/order-after.txt), [Inventory](./e2e-latency-fix-evidence-2026-10-12/inventory-after.txt).

18 file tracked đã dirty trước đợt sửa và nằm ngoài phạm vi chỉnh vẫn giữ nguyên hash. Hai file baseline Compose/Product operations được bổ sung theo phạm vi và giữ thay đổi có sẵn. Không sửa frontend, không commit/PR. `git diff --check` và `docker compose config --quiet` đạt. [Đối chiếu hash](./e2e-latency-fix-evidence-2026-10-12/worktree-preservation.json).

Metric bổ sung: [Checkout](./e2e-latency-fix-evidence-2026-10-12/checkout-metrics.txt), [BFF](./e2e-latency-fix-evidence-2026-10-12/pdp-metrics.txt), [Product](./e2e-latency-fix-evidence-2026-10-12/product-metrics.txt). Evidence không lưu JWT, password, checkout/submission token hoặc payment secret.
