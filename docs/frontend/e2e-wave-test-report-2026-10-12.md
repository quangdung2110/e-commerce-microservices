# Báo cáo đợt E2E — 12/10/2026

Phạm vi theo [checklist](./e2e-test-checklist.md): chọn các **nhánh chưa có bằng chứng kiểm thử đầy đủ** từ các báo cáo ngày 11–12/10. Đây là đợt chỉ kiểm thử và điều tra; không sửa source nghiệp vụ hoặc tài liệu thiết kế backend.

Đã hoàn tất năm nhóm kiểm thử. Các nhánh đã chạy của Catalog, Promotion, Review và Return/Inventory đạt; Checkout chỉ đạt nhánh giỏ rỗng, các nhánh cần quote bị chặn bởi Preview 503. Hai phát hiện cần lưu: **Checkout dependency timeout ảnh hưởng lấy báo giá** và **PDP Product DRAFT timeout tạm thời đã phục hồi**. Chưa đủ bằng chứng xác định nguyên nhân sâu của độ trễ hoặc quy thành lỗi thiết kế backend.

## Môi trường và phương pháp

- Frontend production local `http://localhost:3000`, container `frontend-step4`; Gateway `http://localhost:8088`. Khởi động lại container có sẵn, giữ volume, topic, offset và cấu hình.
- Ban đầu chỉ Gateway đang chạy. Auth/User/Cart/Notification thoát vì Kafka chưa nghe cổng; Order thoát với Temporal `DEADLINE_EXCEEDED` sau khoảng 2,99 giây. Chạy lại sau dependency ready phục hồi. Đây là tình trạng khởi động môi trường, không cộng thành lỗi nghiệp vụ của các scenario.
- Sau phục hồi, các container có healthcheck đều healthy; Search/frontend hoạt động. Payment dùng cả secret và publishable key Sandbox (chỉ kiểm prefix, không lưu key). Bốn connector **và các task** Order/Inventory/Payment/Review đều `RUNNING`.
- Chỉ có Codex IAB; Chrome không có, Playwright không có sẵn. Các tab IAB dùng chung cookie, nên xếp lượt Admin rồi Buyer; không tuyên bố chứng nhận hai browser context độc lập từ các tab này.
- Bằng chứng UI là điều kiện để PASS E2E; API/SQL read chỉ bổ sung. Không SQL mutation, không fake event, không hạ guard, không sửa tài liệu để làm test pass. Một ID có nhiều biến thể chỉ được đánh giá ở nhánh đã chạy.

Bằng chứng baseline: [runtime](./e2e-wave-evidence-2026-10-12/runtime-ready.txt), [CDC](./e2e-wave-evidence-2026-10-12/connector-status.json), [private API read](./e2e-wave-evidence-2026-10-12/private-api-before.jsonl).

## Phân công

Năm subagent dùng **GPT-6 Luna, reasoning max**, theo các lượt do giới hạn ba subagent hoạt động đồng thời:

| Subagent | Nhánh được chọn | Báo cáo |
|---|---|---|
| Catalog | CAT01–03: list/filter/paging, DRAFT create/reload/ẩn storefront, required/slug/SKU duplicate guards | [Hoàn tất](./e2e-catalog-test-report-2026-10-12.md) |
| Promotion | PROMO01–03: DRAFT create/edit, ba mode/validity voucher, nested rule/validation | [Hoàn tất](./e2e-promotions-test-report-2026-10-12.md) |
| Checkout | CHK02–04, CHK09/13, voucher options/ownership nếu đủ fixture | [Hoàn tất: giỏ rỗng đạt, nhánh cần quote bị chặn](./e2e-checkout-test-report-2026-10-12.md) |
| Review | REV01–04, REV10/11/12 trên completed event thật | [Hoàn tất: các nhánh đã chạy đạt; REV11 mới kiểm UI](./e2e-reviews-test-report-2026-10-12.md) |
| Return/Inventory | RET01–03, RET07/09/12 và INV16 nếu đủ fixture | [Hoàn tất: một line quantity 1, toàn FAIL vẫn refund; residual quarantine](./e2e-returns-test-report-2026-10-12.md) |

## Fixture downstream

Đơn `770009` thuộc Buyer QA `590a1ca3-1c7d-40aa-b897-03e1993cf503`, baseline `COMPLETED/PAID`, một line `9`, SKU `01a0f1ee-d33a-7648-b3dd-a5b0b176dd6e`, quantity `1`, `DELIVERED`, reference `QA-TRACK-770009`; chưa có refund case. Buyer API có `can_return=true`. Review entitlement `d5cf25b9-8c90-47d8-b75c-cc906f9c957b` còn `PENDING`, hạn `10/11/2026`.

Provenance: [payment → dispatch → Admin delivery confirmation qua UI ngày 11/10](./delivery-confirmation-live-local-2026-10-11.md). Đợt này kiểm downstream từ fixture đó; không mặc định chứng nhận trọn J07/J08 hoặc subset/multiple-line từ một đơn một line.

[Order baseline](./e2e-wave-evidence-2026-10-12/order770009-before.txt), [entitlement baseline](./e2e-wave-evidence-2026-10-12/eligibility770009-before.txt).

Fixture mới giữ lại trong local: một Product QA DRAFT có một SKU ACTIVE, một campaign QA DRAFT với ba voucher definitions, một địa chỉ QA non-default (cart đã phục hồi rỗng; địa chỉ default ban đầu giữ nguyên). Review của đơn `770009` đã dùng quyền tạo và lượt sửa duy nhất; Return đã tiêu thụ lifetime one-shot khi acceptance thành công. Retest tạo/sửa Review hoặc Return lần đầu cần một đơn QA mới đi qua workflow UI thật, không reset các guard bằng SQL. Chi tiết resource refs có trong báo cáo từng nhóm.

## Kết quả và điều tra

Các nhánh Catalog/Promotion/Review đã chạy đạt, với một quan sát timeout đã phục hồi ở PDP. Checkout đã đạt nhánh giỏ rỗng nhưng các nhánh cần báo giá bị chặn bởi Preview 503. Return/Inventory đã hội tụ refund thành công sau toàn FAIL; chưa kết luận mọi biến thể của mỗi ID đã pass.

Review dùng entitlement thật của đơn `770009`: UI tạo bài 4 sao, auto-approved; sửa lần đầu thành 5 sao và clear text. Reload owner detail xác nhận đã dùng lượt sửa duy nhất; Public Reviews/PDP/Search đều hiển thị 5.0 với một review. Snapshot read-only bổ sung xác nhận `APPROVED`, rating 5, `content=null`, `edit_count=1`, không media; entitlement `CLAIMED`. Đây là nhánh no-media và UI second-edit guard, chưa chứng minh concurrent/lost-response/media hoặc backend negative guards. [Snapshot sau Review](./e2e-wave-evidence-2026-10-12/review-after.txt).

Return UI đã chấp nhận một case, khóa đúng 13.900.000 VND cho line `9`, expected quantity `1`, scope revision `1` lúc đăng ký. Màn hình pending khoảng 15 giây rồi tự chuyển detail; `useOrderCommand` có bounded operation polling 45 giây, nên quan sát này chưa phải lỗi. Không retry Return command. [Snapshot sau acceptance](./e2e-wave-evidence-2026-10-12/return-after-acceptance.txt).

Inventory UI xác nhận kho QA active/NORMAL, nhận đủ `1/1`, rồi inspection toàn FAIL với lý do `DAMAGED`. Admin và Buyer Order UI hiển thị đã hoàn tiền, 13.900.000 VND, kho đã hoàn tất; scope UI `CLOSED`, PASS `0` / FAIL `1`. Quarantine queue vẫn có residual `1/1`, được giữ nguyên. Buyer mở lại route Return thấy lifetime entitlement đã dùng và không thể gửi yêu cầu mới; không gửi command thứ hai. Read-only bổ sung xác nhận một refund `RFD_01M4QYX3H4AGW6JEG04MRTKN3F` `SUCCESS` đúng 13.900.000 VND, Order `REFUNDED/REFUNDED`, case `SUCCEEDED`, scope `CLOSED/REFUNDED` revision `4`. Stock position kho QA: on_hand `3`, available_to_sell `2`, reserved/committed `0`, quarantine `1`; inspection disposed_quantity `0`. Toàn FAIL vẫn hoàn tiền đúng workflow; scope closure không tự giải phóng hàng hỏng sang sellable. Chưa kiểm concurrent keys, webhook duplicate/lost response, nhiều line/kho, discount rounding hoặc disposition. [Inventory](./e2e-wave-evidence-2026-10-12/inventory-after-inspection.txt), [Order](./e2e-wave-evidence-2026-10-12/order-after-inspection.txt), [Payment](./e2e-wave-evidence-2026-10-12/payment-after-inspection.txt).

### PDP của Product DRAFT: 503 tạm thời, rồi 404 đúng

Hai lần mở UI PDP của Product QA DRAFT mới tạo trả màn hình gián đoạn, trace `b0fd7cc180100e3c56e2bf19d6760a91` và `d72bd5ce222fe24f62b4e77cddb2fb62`. Search không có card và PDP không lộ chi tiết sản phẩm. Nút **Thử lại** sau đó trả trang không tìm thấy.

Root tái hiện qua `/api/v1/storefront/products/qa-e2e-cat-20261012-product`: hai probe qua frontend ban đầu trả `503 PRODUCT_DETAIL_UNAVAILABLE`; các probe qua Gateway và frontend tiếp theo trả `404 PRODUCT_DETAIL_NOT_FOUND`. Metric BFF cuối đợt đối chiếu này có bốn Product dependency timeout (hai UI và hai probe), tổng khoảng 2,010 giây; sáu call success tổng khoảng 0,440 giây.

**Nguyên nhân trực tiếp xác nhận:** BFF→Product không hoàn tất trong deadline Product 400 ms (`java/services/product-detail-bff/src/main/resources/application.yml:31`). `ProductDetailComposer` trả Unavailable khi dependency thất bại; khi Product đọc được và trả 404, `ProductClient` chuyển sang not-found. `frontend/src/lib/api/server.ts` đã chuyển HTTP 404 thành null và page gọi `notFound()` đúng. Vì vậy đây không phải lỗi frontend biến mọi 404 thành 503. Chưa có profiler/trace upstream đủ để kết luận vì sao latency vượt deadline hoặc quy thành lỗi thiết kế backend.

Phân loại: **sự cố độ trễ đã phục hồi**, cần giữ bằng chứng; nhánh DRAFT không lộ dữ liệu đạt, nhánh PDP not-found đạt sau retry. Không nới timeout, đổi guard hoặc sửa code trong lượt này.

Bằng chứng: [probe ban đầu](./e2e-wave-evidence-2026-10-12/draft-pdp-probe.jsonl), [probe hồi phục](./e2e-wave-evidence-2026-10-12/draft-pdp-probe-after.jsonl), [metric](./e2e-wave-evidence-2026-10-12/draft-pdp-dependency-metrics.txt).

### Checkout Preview: dependency timeout, các nhánh cần quote bị chặn

| Thời điểm UTC | Giỏ | Kết quả | Trace / thời gian Checkout |
|---|---|---|---|
| 11:20:48.829 | Rỗng | `503 CHECKOUT_UNAVAILABLE` | `2ac389220f6faa5ee556a86df0a7b218` / 4405 ms |
| 11:21:56.557 | Rỗng, retry | `422 CART_EMPTY`; UI báo giỏ rỗng, nút Submit disabled | `1335845addb9e0801727b3dbcc197fa4` / 186 ms |
| 11:24:03.434 | Một SKU Terra X1, quantity 1 | `503 CHECKOUT_UNAVAILABLE` | `fa82366c9499472bf17d8dd949f36659` / 1582 ms |
| 11:24:14.574 | Cùng giỏ, retry | `503 CHECKOUT_UNAVAILABLE` | `31236bb4d65032885dea9a7840aa6363` / 1213 ms |

**Nguyên nhân trực tiếp:** metric Checkout ghi Cart timeout một lần (~592 ms), Product timeout hai lần (~1010 ms/call), User timeout một lần (~506 ms) và User success một lần (~131 ms). Hai request giỏ có hàng đã đọc Cart thành công; retry sau cùng đọc User HTTP200. Deadline cấu hình ở `java/services/checkout-service/src/main/resources/application.yml:55` là Cart/User 500 ms, Product 1000 ms. `PreviewService` fail-closed khi dependency không usable, trước Wave 3 Inventory và trước mọi Submit/Order. Metric chưa có call Inventory/Order trong lượt này; không có đơn hoặc Payment mới.

Đối chiếu thêm: endpoint Checkout `product-service:9091` đúng, port mở; Product đã warm-up và readiness healthy. Metric Product trước probe có hai `GetBatchSkus CANCELLED` (tổng ~148 ms), mười `OK` (tổng ~743 ms). Hai probe gRPC read-only độc lập sau lỗi trả `grpc_status=0` trong 232 ms / 39 ms. Các số đo từ hai đầu có phạm vi khác nhau, không đủ để kết luận query DB chậm hay stock thiếu. Chưa có distributed trace/profiler đủ để phân biệt scheduling, transport và thời gian xử lý trước/sau vùng metric. Redis startup warning xảy ra lúc 10:54; chưa có bằng chứng gắn warning đó với ba lỗi Preview trên.

Phân loại: **lỗi runtime cần điều tra tiếp**, ảnh hưởng trực tiếp khả năng lấy báo giá. CHK03 giỏ rỗng đạt sau retry; CHK02/04/09/13 chưa có bằng chứng hoàn tất, không đánh PASS từ API probe. Đợt sửa sau cần trace cùng request ở client/server, so ngân sách deadline với latency thực tế; không nới timeout chỉ để làm test pass.

Đã đối chiếu thiết kế: `docs/checkout/architecture.md:60` và `docs/checkout/operations.md:79` quy định đúng các budget này và việc trả 503 khi timeout; `docs/product-detail-bff/architecture.md:78` quy định Product 400 ms của PDP. Hiện chưa chứng minh có sai lệch code–tài liệu ở timeout/error mapping. Nếu sau điều tra phải đổi budget/policy, phải cập nhật cả implementation, architecture/operations và ADR tương ứng (Checkout ADR-014; BFF quyết định resilience liên quan).

Bằng chứng: [request logs](./e2e-wave-evidence-2026-10-12/checkout-preview-traces.jsonl), [Checkout metric](./e2e-wave-evidence-2026-10-12/checkout-dependency-metrics.txt), [Product metric](./e2e-wave-evidence-2026-10-12/product-grpc-metrics.txt), [probe gRPC bổ sung](./e2e-wave-evidence-2026-10-12/product-grpc-probe.jsonl).

### Hai báo lỗi do thao tác công cụ đã loại trừ

CUA `selectOption` có lúc đổi giá trị DOM nhưng không kích hoạt React onChange; fill-only trên datetime-local cũng chưa commit state của form. Sau full reload và thao tác bàn phím thật, filter URL/data, cả hai nút reset và lịch campaign đều hoạt động đúng. Không tính các quan sát đó là lỗi ứng dụng.

## Yêu cầu cho đợt sửa sau

Nếu nguyên nhân nằm ở thiết kế backend hoặc có thay đổi contract/domain/workflow, phải sửa đồng bộ **code và tài liệu thiết kế của service liên quan**, rồi retest nhánh lỗi và chuỗi downstream. Đợt hiện tại chỉ ghi bằng chứng, phân tích nguyên nhân và đề xuất phạm vi sửa.

Kiểm tra bảo toàn worktree: hash của 20 file tracked đã có thay đổi trước lượt này vẫn khớp baseline; team chỉ tạo báo cáo/evidence và helper chẩn đoán trong `.tools` bị ignore. [Kết quả đối chiếu](./e2e-wave-evidence-2026-10-12/worktree-preservation.json).
