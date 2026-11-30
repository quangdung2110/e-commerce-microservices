# Khắc phục cold path Product — 11/10/2026

Đã triển khai bản sửa vào Product local và kiểm chứng request đầu sau readiness qua PDP và Cart thật. **GetSku đầu của Cart giảm từ 509,4 ms xuống 17,0 ms trong Product; Cart add trả 201 ngay, không retry.** Giữ nguyên deadline Cart 200 ms và BFF Product 400 ms.

## Thay đổi

- [CatalogWarmup](../../java/services/product-service/src/main/java/com/platform/productservice/infrastructure/startup/CatalogWarmup.java) là ApplicationRunner kiêm health indicator `catalogWarmup`. Trước khi Spring chuyển readiness sang ACCEPTING_TRAFFIC, service tự đọc qua **gRPC GetSku, GetBatchSkus và buyer HTTP loopback**, mặc định 3 vòng. Dùng transport thật để khởi tạo Netty/protobuf, ORM, servlet và serializer.
- [SkuRepository](../../java/services/product-service/src/main/java/com/platform/productservice/infrastructure/persistence/SkuRepository.java) tìm một SKU/product ACTIVE, LIMIT 1, query timeout 5 giây. Không hardcode SKU QA, không tạo seed, ghi catalog, outbox hoặc revision.
- Budget tổng **30 giây**, gồm discovery DB và các request. Timeout/lỗi giữ health DOWN và làm startup thất bại. Không có worker định kỳ, cache hay dependency mới. Catalog rỗng dùng UUID/slug không tồn tại, chấp nhận 404; không bắt buộc dữ liệu seed.
- [Readiness config](../../java/services/product-service/src/main/resources/application.yml) gồm `readinessState,db,catalogWarmup`. [Compose](../../docker-compose.yml) và router Product chuyển probe sang `/actuator/health/readiness`; liveness giữ riêng. Cập nhật [operations guide](../product/operations.md) về cấu hình, hành vi lỗi và giới hạn warm-up.

## Kiểm chứng

### Tests/build

- Full `mvn -o -Dos.detected.classifier=linux-x86_64 test`: **171 tests, failures=0, errors=0, skipped=0**. Dùng PostgreSQL container riêng `product-warmup-tests-postgres`; không chạy test có TRUNCATE trên database Product thật. Container test đã dọn sau khi hoàn tất.
- Có 5 test loopback HTTP/gRPC thực: readiness chờ cả transport; catalog rỗng/404; HTTP 503 không ready; transport treo bị cắt budget; cấu hình rounds=0 bị từ chối. Hai integration test discovery xác nhận chọn catalog ACTIVE, không phát outbox/sửa Product và không đòi seed.
- Các test buyer-read, gRPC, phân quyền, contract/proto, revision/outbox và domain hiện có cũng pass. [Kết quả từng suite](./product-warmup-fix-evidence-2026-10-11/test-results.json).
- `docker compose build product-service` thành công (Maven package trong Dockerfile); `docker compose up -d --no-deps product-service` thay riêng Product. Image được chạy: `sha256:35211c69f0b767aa7a3891c2e4f738fb27dfab3a2e89a065c6942915959bbdf0`. Source/config không tăng timeout của Cart/BFF.
- Lần thử `mvn verify -o` ban đầu chưa chạy do cache thiếu maven-jar-plugin. Vì vậy kết quả xác nhận là full `mvn test` và Docker package/build, không báo `mvn verify` đã pass.

### Readiness lúc startup

Log warm-up hoàn tất lúc **16:30:09.010 UTC**, mất **1.536 ms**. Probe thực ghi 503/DOWN từ khi HTTP listener mở đến **16:30:08.999**, rồi 200/UP lúc **16:30:09.262**. Không báo ready trước khi warm-up hoàn tất.

Ngay sau startup, metric có đúng **3 GetSku + 3 GetBatchSkus + 3 buyer HTTP** thành công, khớp 3 vòng warm-up, trước các request E2E. GetSku chậm nhất trong warm-up là 252,9 ms — chi phí đó đã được trả trước readiness, thay vì cắt request shopper ở deadline 200 ms.

[Timeline readiness](./product-warmup-fix-evidence-2026-10-11/startup-readiness.json), [log startup](./product-warmup-fix-evidence-2026-10-11/startup-log.txt), [metric sau startup](./product-warmup-fix-evidence-2026-10-11/after-startup-metrics.txt).

### Request ngoài service sau readiness

| Phép kiểm | Trước sửa | Sau sửa |
|---|---|---|
| GetSku đầu từ Cart | Cold server 509,4 ms; Cart budget 200 ms không chứa được. Lượt E2E trước đã có POST 503/DeadlineExceeded. | Count tăng 3→4, total time 0,275431231→0,292389719 s: **16,958488 ms**. POST add **201 / 46,365836 ms**, request `8cedc50f-1517-46b2-b87f-ac0daca35e3b`, không retry. |
| PDP sau restart | Product 384,2 ms; BFF Product timeout; Gateway 503 / 476 ms. | Reload PDP trả **200**, giá 13.900.000 VND, SKU Xanh Còn hàng. Hai HTTP buyer calls của lần reload đều 200, trung bình **54,7 ms trong Product**; Gateway **350 / 98 ms**. |
| Kết nối gRPC mới | Lần đầu Dial khoảng 299,6 ms trước khi warm transport. | 3 grpcurl clients mới, bỏ reflection, **deadline 200 ms**: cả 3 pass. Dial **6,5–12,4 ms**, InvokeRPC **18,3–38,7 ms**, tổng timing client **44,1–75,1 ms**. |
| Giỏ qua UI | Hai lỗi đầu giữ giỏ rỗng, cần retry ở lượt cũ. | Lần add đầu sau startup có đúng **1 SKU / quantity=1 / 13.900.000 VND**, toast phản ánh quantity backend. |

Số trong Product và tổng latency Cart/Gateway đo các đoạn khác nhau. PDP reload phát sinh 2 buyer calls nên dùng **trung bình của delta count/sum**, không khẳng định thời gian một request riêng. Các phép đo dùng một Product local và vài request, không phải P95/P99/load test.

Phiên QA đã hết hạn trong quá trình chạy suite; đăng nhập lại cùng account trước Cart add. Trước add, GetSku vẫn count=3, nên đây là RPC thật đầu từ Cart sau warm-up, không phải hit validation cache. BFF Product timeout count/sum vẫn **2 / 0,836555963 s**, bằng cuối lượt điều tra trước; không phát sinh Product timeout mới trong retest.

Nguồn: [metric trước add](./product-warmup-fix-evidence-2026-10-11/before-first-cart-add-metric.txt), [sau add](./product-warmup-fix-evidence-2026-10-11/after-first-cart-add-metric.txt), [Cart logs đã lọc](./product-warmup-fix-evidence-2026-10-11/cart-requests.jsonl), [PDP metric](./product-warmup-fix-evidence-2026-10-11/after-first-pdp-metric.txt), [Gateway PDP](./product-warmup-fix-evidence-2026-10-11/pdp-gateway-requests.txt), [3 clients mới](./product-warmup-fix-evidence-2026-10-11/fresh-connection-200ms-probes.txt), [BFF metric](./product-warmup-fix-evidence-2026-10-11/bff-product-metrics.txt).

![Giỏ sau lần add đầu, không cần retry](./product-warmup-fix-evidence-2026-10-11/cart-quantity-one.png)

## Phạm vi và trạng thái cuối

Cold initialization được chuyển vào startup và readiness đã kiểm chứng thực tế. Warm-up một sample không đảm bảo latency của mọi shape/category/media, hoặc của Product mới được tạo sau khi khởi động với catalog rỗng. Caller đi thẳng vào port vẫn cần tôn trọng readiness; lúc restart service, Cart/PDP tiếp tục chính sách dependency unavailable. Chưa chứng nhận latency dưới tải hoặc sau thời gian idle dài.

Product và Cart healthy, paused=false. Đã xoá SKU thử nghiệm qua UI, giỏ QA rỗng; Redis items HLEN=0 và meta EXISTS=0. Không tạo đơn/thanh toán; DB catalog thật không bị test suite sửa. [Trạng thái cuối](./product-warmup-fix-evidence-2026-10-11/final-backend-state.txt), [DOM giỏ rỗng](./product-warmup-fix-evidence-2026-10-11/final-cart-empty-dom.txt).
