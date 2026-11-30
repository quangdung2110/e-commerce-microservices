# Sửa toast Cart P2 và điều tra latency Product — 11/10/2026

**Cập nhật lượt khắc phục:** đã triển khai warm-up/readiness Product và retest thành công; xem [báo cáo khắc phục cold path](./product-cold-start-fix-report-2026-10-11.md). Các số đo dưới đây là bằng chứng của lượt điều tra trước sửa.

Đã sửa toast P2, build và retest trên frontend local chạy thật. Đã tái hiện **chi phí khởi tạo đường đọc catalog ở lần gọi đầu tiên, dù Product đã healthy**, bằng hai lần restart Product: một lần có Java Flight Recorder (JFR), một lần không profiler và không gRPC reflection. Đây là cơ chế gây chậm được xác minh trong môi trường local; không có trace lịch sử để khẳng định mọi timeout trước đó đều có cùng nguyên nhân.

## Sửa P2 và kiểm chứng

[AddToCartButton](../../frontend/src/components/product/add-to-cart-button.tsx) dùng `result.quantity` từ mutation response thay cho số nhập trên PDP. Toast đổi thành **“Đã cập nhật giỏ hàng / Giỏ hiện có N sản phẩm của biến thể này.”** Response chỉ có quantity cuối, không có applied delta; thông báo này không suy ra số đã thêm từ dữ liệu giỏ có thể cũ khi nhiều tab cùng thao tác.

| Ca UI với SKU Terra X1 Xanh | Kết quả |
|---|---|
| Giỏ rỗng, thêm 1 | Toast quantity=1. |
| Giỏ có 1, nhập thêm 100 | Backend clamp 100; toast quantity=100. |
| Giỏ đã có 100, nhập thêm 1 | Toast quantity=100; Cart vẫn 100, nút tăng disabled. Không còn báo đã thêm 1. |
| Dọn dữ liệu thử nghiệm | Xoá SKU qua UI; giỏ rỗng, Redis items/meta=0. |

Targeted ESLint, `npm run build` và `npx tsc --noEmit` thành công. Restart `frontend-step4` để phục vụ build `TjHhbD2KaVv5AeCIJX4Go`. Không thay đổi logic clamp/backend hoặc deadline.

![Toast phản ánh quantity cuối dù PDP nhập thêm 1 ở giới hạn 100](./cart-toast-product-latency-evidence-2026-10-11/toast-at-limit-fixed.png)

## Kết quả đo Product

Probe chỉ đọc cùng SKU/product QA. Không restart PostgreSQL, không sửa dữ liệu catalog/tồn kho. Chỉ restart riêng Product hai lần; chờ healthy trước khi probe. Request gRPC chẩn đoán có deadline 5 giây để quan sát cả kết quả chậm thay vì cắt ở 200 ms. Các số dưới đây là mẫu kiểm chứng, không phải P95/P99 hoặc benchmark tải.

| Phép đo | Lần đầu | Các lần kế tiếp |
|---|---:|---:|
| GetSku, không profiler, dùng proto local để bỏ reflection: client Dial | 299,6 ms | 6,5–8,9 ms |
| Cùng phép đo: client InvokeRPC | 580,0 ms | 21,8–22,3 ms |
| Cùng phép đo: timer GetSku trong Product | **509,4 ms** | Trung bình **19,0 ms** của 3 request còn lại |
| GetSku với JFR: timer trong Product | 388,8 ms | Trung bình 17,1 ms của 3 request còn lại |
| Buyer HTTP sau restart không profiler, qua UI/BFF | **384,2 ms** trong Product; Gateway **503 / 476 ms** | Retry Product **50,9 ms**; Gateway **200 / 163 ms** |
| Buyer HTTP với JFR, gọi trực tiếp | Client 320,7 ms; server 312,2 ms | Client 57,7–75,8 ms |

Nguồn: [gRPC không profiler/reflection](./cart-toast-product-latency-evidence-2026-10-11/cold-no-profiler-no-reflection-grpc.txt), [timer server](./cart-toast-product-latency-evidence-2026-10-11/cold-no-profiler-server-metric.txt), [metric sau profile](./cart-toast-product-latency-evidence-2026-10-11/cold-after-metrics.txt), [HTTP trực tiếp](./cart-toast-product-latency-evidence-2026-10-11/cold-http-probes.txt), [HTTP trước retry](./cart-toast-product-latency-evidence-2026-10-11/pdp-cold-product-server-metric.txt), [sau retry](./cart-toast-product-latency-evidence-2026-10-11/pdp-retry-product-server-metric.txt), [Gateway](./cart-toast-product-latency-evidence-2026-10-11/pdp-restart-gateway-requests.txt).

Trong lần có JFR, grpcurl dùng reflection nên `InvokeRPC` 760 ms còn chứa công việc khám phá descriptor; không coi toàn bộ 760 ms là thời gian riêng `getSku`. Lần kiểm chứng thứ hai bỏ reflection, vẫn tái hiện GetSku server >500 ms. Timer server và client đo các đoạn khác nhau, không cộng tuỳ tiện các số này.

## Nguyên nhân sâu đã xác minh

1. **Nạp lớp và khởi tạo đường gRPC ở request đầu.** Trong cửa sổ request đầu `16:06:05–16:06:07 UTC`, JFR ghi **1.058 sự kiện ClassLoad trên các thread gRPC**. Stack của boss/worker chạy `LaunchedClassLoader`, đọc nested JAR, khởi tạo Netty HTTP/2/allocator. Stack executor có khởi tạo protobuf descriptor/FieldSet và resolve transaction manager của Spring. Kết nối mới đầu tiên mất khoảng 300 ms, các kết nối mới kế tiếp chỉ 7–12 ms. Vì các probe đều tạo client mới mà chỉ lần đầu chậm mạnh, không đủ cơ sở quy mọi độ chậm cho DNS/client dial.

2. **Chi phí ORM Java lần đầu lớn hơn thời gian SQL thực thi.** Timer repository trong đợt JFR có `SkuRepository.findById` max **140,8 ms**, `ProductMediaRepository.findByProductIdOrderBySortOrderAscMediaIdAsc` max **157,8 ms**; `ProductRepository.findById` max 5,3 ms. Profile executor còn nạp lớp trong đường ORM. Buyer HTTP đầu có stack khởi tạo repository invoker và đọc nested JAR. Các timer repository bao gồm framework/mapping/round trip, không phải chỉ thời gian PostgreSQL.

3. **Healthy chưa làm nóng các đường đọc business.** Compose kiểm `/actuator/health`; probe đầu vẫn có GetSku count=0. Không có warm-up cho catalog gRPC/buyer HTTP được tìm thấy trong source Product. Readiness về tính sẵn sàng và chi phí lần gọi đầu đang tách rời: client thật phải trả chi phí này. Cart còn tạo gRPC connection không blocking, nên `dial_timeout: 5s` không bảo đảm connection/request đầu đã sẵn sàng trước deadline 200 ms.

4. **Budget dependency không chứa được lần gọi lạnh.** Cart đặt GetSku **200 ms**; riêng xử lý server đã đo 389–509 ms. Contract gRPC ghi recommended deadline 500 ms (batch 1 giây), trong khi Cart dùng 200 ms cho cả hai. PDP BFF giới hạn Product **400 ms** cho toàn bộ call, gồm kết nối/body decode. Trong retest UI, Product đã dùng 384 ms; BFF timeout mới ghi **419,9 ms** (timer có độ trễ scheduling), dẫn tới 503 dù Product cuối cùng hoàn thành 200. Retry sau làm nóng thành công.

Nguồn: [stack JFR request đầu](./cart-toast-product-latency-evidence-2026-10-11/first-grpc-profile-summary.json), [ClassLoad request đầu](./cart-toast-product-latency-evidence-2026-10-11/first-grpc-classloads.txt), [toàn bộ stack đã trích](./cart-toast-product-latency-evidence-2026-10-11/cold-profile-summary.json), [repository timers](./cart-toast-product-latency-evidence-2026-10-11/repository-metrics.txt), [baseline](./cart-toast-product-latency-evidence-2026-10-11/cold-before-metrics.txt), [Cart client](../../go/services/cart-service/internal/infrastructure/product/client.go), [Cart config](../../go/services/cart-service/configs/application.yaml), [gRPC contract](../../contracts/grpc/ecommerce/product/v1/product_service.proto), [BFF timeout](../../java/services/product-detail-bff/src/main/resources/application.yml), [BFF HTTP client](../../java/services/product-detail-bff/src/main/java/com/ecommerce/pdp/client/UpstreamHttp.java).

## Những nguyên nhân chưa có bằng chứng

- **Không thấy DB pool nghẽn:** baseline pool pending=0, timeout count=0; trong đợt lạnh acquire max 2,34 ms. `pg_stat_activity` chỉ thấy kết nối idle chờ client và chính SELECT chẩn đoán, không thấy lock wait.
- **Không thấy SQL catalog chậm:** EXPLAIN SELECT SKU/slug/media execution lần lưu bằng chứng lần lượt **0,122 / 0,033 / 0,319 ms**. Index PK/slug/media tồn tại; planner chọn seq scan cho bảng nhỏ 86 SKU/30 product là bình thường. Không đề xuất thêm index chỉ vì thấy seq scan.
- **Không thấy GC gây lần gọi lạnh đã profile:** GC pause count trước/sau vẫn 1, tổng 19 ms, thuộc lúc startup. JFR socket read PostgreSQL trên executor của request đầu ghi 2,99 / 2,41 / 4,57 ms, không thấy đợi SQL hàng trăm ms trong các event đã ghi. Ngưỡng ghi socket read là 1 ms; không coi tổng các event này là tổng mọi I/O của request.
- Không có CPU/memory limit cho container Product; snapshot trước restart CPU thấp và khoảng 710 MiB RAM. Điều này không loại trừ mọi spike/scheduling trên host vào thời điểm lịch sử.

[Execution plan và DB waits](./cart-toast-product-latency-evidence-2026-10-11/db-explain-and-waits.txt). JFR chỉ được dùng để trích stack, class-load và timing; không lưu raw recording hay environment/properties vào báo cáo.

## Hướng xử lý phù hợp sau điều tra

Ưu tiên warm-up có kiểm soát cho **cả GetSku đường SKU tồn tại và buyer HTTP** trước khi nhận traffic; không chỉ mở port hoặc gọi health. Warm-up phải dùng dữ liệu đọc hợp lệ của môi trường triển khai, không hardcode SKU QA, có thời hạn và trạng thái readiness rõ ràng. Sau đó đo cold/warm latency với connection được tái sử dụng và kiểm tra dưới tải để xác lập SLO/budget.

Rà soát deadline Cart với contract và budget toàn request. Chỉ tăng lên 500 ms vẫn không bảo đảm lần cold đã đo 509 ms thành công; tăng timeout đơn thuần không loại bỏ chi phí khởi tạo. Tách metric connect/pool wait/server/repository và truyền request/trace ID xuyên BFF→Product và Cart→gRPC để điều tra được spike sau thời gian idle. Chi phí nested JAR/class-loading đã xuất hiện trong profile; nếu còn lớn sau warm-up, có thể thử cách đóng gói/runtime rồi so sánh bằng cùng phép đo, thay vì coi thay JDK hoặc thêm index là giải pháp đã chứng minh.

Chưa sửa hiệu năng Product/deadline trong lượt này vì yêu cầu là tìm nguyên nhân. Cơ chế cold path đã tái hiện cả gRPC và PDP. Với hai Cart timeout và PDP timeout ở lượt test trước, bằng chứng mới giải thích một cơ chế phù hợp nhưng không thay thế trace lịch sử để xác nhận từng request.

## Trạng thái kết thúc

Product và Cart healthy, paused=false. Frontend phục vụ build mới; PDP retry thành công, hiển thị giá và IN_STOCK; giỏ QA rỗng. Không tạo đơn/thanh toán. [Trạng thái backend](./cart-toast-product-latency-evidence-2026-10-11/final-backend-state.txt), [PDP phục hồi](./cart-toast-product-latency-evidence-2026-10-11/final-pdp-recovered-dom.txt), [giỏ rỗng](./cart-toast-product-latency-evidence-2026-10-11/final-cart-empty-dom.txt).
