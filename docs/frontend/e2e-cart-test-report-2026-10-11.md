# Báo cáo E2E giỏ hàng — 11/10/2026

**Cập nhật lượt xử lý tiếp theo:** P2 toast đã sửa và retest pass. Đã tái hiện, profile và kiểm chứng nguyên nhân cold path Product; xem [báo cáo sửa lỗi và điều tra latency](./cart-toast-fix-product-latency-investigation-2026-10-11.md). Nội dung dưới đây giữ nguyên quan sát của lượt E2E ban đầu.

Đã chạy phần 7 của [checklist](./e2e-test-checklist.md) qua UI tại `http://localhost:3000`, Gateway và backend thật. Các nhánh thêm SKU, điều chỉnh số lượng, hai tab cùng thêm, clamp 100, đọc degraded/phục hồi và xoá dòng cuối hoạt động. Phát hiện **một lỗi UX P2 tại giới hạn 100**; đồng thời quan sát được **lỗi dependency timeout ban đầu**, đã phục hồi khi retry. Không sửa source/config trong lượt này.

## Môi trường và dữ liệu

- Dùng account QA đã tạo trong lượt Auth, ID `dcf867b2-4be7-46a4-8adf-10722c5c7821`; giỏ ban đầu rỗng. Không thao tác giỏ account khác.
- Khởi động `cart-service` đang dừng. Redis, Product, Kafka, Auth/Gateway và frontend đã chạy; Cart healthy.
- PDP Terra X1 128GB/Xanh, SKU `01a0f1ee-d33a-7648-b3dd-a5b0b176dd6e`, đơn giá 13.900.000 VND, trạng thái PDP IN_STOCK.
- Phần fault test tạm pause Product, đọc giỏ rồi unpause ngay. Kết thúc Product và Cart healthy, paused=false. Giỏ QA được đưa về rỗng bằng nút xoá SKU thử nghiệm; items/meta không còn trong Redis.
- Không checkout, tạo đơn, thanh toán, sửa catalog/tồn kho hoặc thay đổi timeout. Giữ tab PDP và giỏ để xem kết quả.

## Kết quả theo nhánh thực sự đã chạy

| Checklist / nhánh | Quan sát | Đánh giá |
|---|---|---|
| CART01 — add SKU mới | Hai request đầu bị timeout Product, giỏ vẫn rỗng. Retry qua nút Thử thêm lại thành công `201`; giỏ có đúng 1 dòng, quantity=1. | Pass khi dependency phục hồi; có lỗi vận hành ban đầu. |
| CART01 — add cùng SKU | Add tiếp quantity=1, `200`; vẫn 1 dòng, quantity=2, tổng 27.800.000 VND, badge=2. | Pass |
| CART01 — tăng/giảm, reload | Tăng 2→3, giảm 3→2→1. UI/tổng tiền/badge theo đúng số lượng; các lần reload/tải lại giữ dữ liệu backend. | Pass |
| CART02 — hai tab cùng add | Từ quantity=1, hai PDP tab gửi +1 cùng đợt. Hai POST `200`; sau tải lại quantity=3, một dòng, tổng 41.700.000 VND. | Pass nhánh hai tab; chưa kiểm replay cùng key hoặc response loss sau commit. |
| CART03 — biên dưới | Quantity=1: nút giảm disabled. | Pass guard UI; chưa gửi delta=0 hoặc delta âm làm kết quả ≤0 tới API. |
| CART03 — clamp 100 | Từ 3, add delta=100 qua PDP; backend giữ 100, không thành 103; nút tăng trong Cart disabled. Add thêm 1 qua PDP vẫn giữ 100. | Pass giới hạn quantity; **toast sai số lượng thêm**. |
| CART09 — Product lỗi lúc GET | Pause Product, bấm tải lại giỏ: GET vẫn `200`; giữ SKU/quantity=100 và giá lúc thêm. UI báo thông tin gián đoạn, giá/thành tiền/tạm tính chưa xác minh, không diễn giải thành 0. | Pass |
| CART09 — phục hồi | Unpause Product và tải lại: giá hiện tại 13.900.000 VND, thành tiền/tạm tính 1.390.000.000 VND, vẫn quantity=100. | Pass |
| CART05 — xoá dòng cuối | Nút xoá SKU trả `200`; UI về rỗng, badge biến mất. Reload vẫn rỗng; Redis HLEN items=0, EXISTS meta=0. | Pass nhánh xoá một/dòng cuối. |

Không kết luận toàn bộ CART01–12 đã pass. Chưa test rapid click theo số request được chấp nhận, replay/cùng key khác payload, mất response, 50 SKU, ownership/cache chéo account, hidden/deleted catalog, stock=0, reprice thật, batch deletion, paid cleanup hoặc abandonment 30 ngày.

## Lỗi UX P2: toast báo thêm hàng dù đã chạm giới hạn

**Tái hiện:** giỏ có SKU quantity=100; trên PDP chọn số lượng 1 rồi bấm Thêm vào giỏ hàng. Request trả `200` theo cơ chế clamp; giỏ vẫn 100. Tuy nhiên toast ghi “Đã thêm vào giỏ hàng / 1 sản phẩm”. Khi từ quantity=3 gửi +100, toast cũng ghi thêm 100 dù số lượng thực tế chỉ tăng 97.

**Expected:** thông báo phản ánh kết quả đã áp dụng hoặc cho biết giỏ đang ở giới hạn. **Actual:** số lượng trong thông báo là số nhập, không phải kết quả mutation.

**Nguyên nhân đã xác minh:** [AddToCartButton dòng 22–24](../../frontend/src/components/product/add-to-cart-button.tsx#L22) không dùng dữ liệu response trong `onSuccess`; dựng message từ biến `quantity` của form PDP. Backend clamp đúng nên không làm quantity vượt 100; lỗi nằm ở thông báo frontend.

Hướng sửa: dùng thông báo cập nhật giỏ cùng quantity do server trả về, hoặc thông báo giới hạn phù hợp; tránh khẳng định số đã thêm chỉ từ input. Chưa sửa vì lượt này là chạy test và báo lỗi.

![Giỏ đã đạt giới hạn nhưng toast vẫn báo thêm 1](./e2e-cart-evidence-2026-10-11/add-at-limit-toast.png)

## Lỗi dependency timeout quan sát được trước khi fault test

### Cart add — nguyên nhân trực tiếp đã xác nhận

POST đầu `24bc3d92-6e0e-4e03-a51f-05dab54be35d` và retry `8a929957-b892-431b-b81a-a594efd9c1b1` trả `503 PRODUCT_UNAVAILABLE`, thời gian 203,5 ms và 201,6 ms. Log có `rpc error: code = DeadlineExceeded desc = context deadline exceeded`.

[Cấu hình Cart](../../go/services/cart-service/configs/application.yaml#L51) đặt `get_sku_timeout: 200ms`; [client Product](../../go/services/cart-service/internal/infrastructure/product/client.go#L110) giới hạn context trước `GetSku`. TCP từ Cart tới `product-service:9091` mở, địa chỉ runtime đúng. Sau đó retry `c478c5d0-6e1b-4f5f-b631-9c82ff4b74a5` thành công `201` trong khoảng 59,9 ms.

Đã xác nhận bước lỗi là xác minh catalog qua gRPC Product vượt deadline, không phải Inventory hay ghi Redis. Redis/GET giỏ sau hai lỗi vẫn không có item. UI khoá lựa chọn, hiện lỗi và cho retry; khi thành công quantity chỉ 1. Không dùng kết quả này để chứng nhận đầy đủ idempotency cho trường hợp response bị mất sau commit.

Chưa có trace phía Product/DB đủ chi tiết để xác định vì sao hai request vượt 200 ms. Không kết luận do cold start, DB hay mạng; cần trace/latency phân bố để chọn biện pháp, không tự tăng timeout chỉ để test pass.

### PDP read — lỗi tạm thời trước add

PDP đầu báo thông tin gián đoạn, trace `6ad4d8004779935cad80f40bc1403a5d`. Gateway ghi `503` trong 571 ms; bấm Thử lại nhận `200` trong 218 ms. Metric BFF có một Product timeout, tổng khoảng 416,6 ms; [PDP config](../../java/services/product-detail-bff/src/main/resources/application.yml#L31) timeout Product 400 ms. Các bằng chứng phù hợp Product call vượt deadline; metric là số cộng dồn từ khi BFF khởi động, không thay thế trace đầy đủ để phân tích độ chậm bên trong Product.

## Bằng chứng

- [Log Cart request/status/error đã lọc](./e2e-cart-evidence-2026-10-11/cart-request-log.json), [Gateway PDP](./e2e-cart-evidence-2026-10-11/pdp-gateway-requests.txt), [metric Product BFF](./e2e-cart-evidence-2026-10-11/pdp-product-metrics.txt), [backend cuối lượt](./e2e-cart-evidence-2026-10-11/final-backend-state.txt).
- [PDP lỗi ban đầu](./e2e-cart-evidence-2026-10-11/pdp-initial-error-dom.txt), [add lỗi](./e2e-cart-evidence-2026-10-11/first-add-error-dom.txt), [retry thành công quantity=1](./e2e-cart-evidence-2026-10-11/first-add-one-item-dom.txt).
- [Add lại quantity=2](./e2e-cart-evidence-2026-10-11/same-sku-quantity-two-dom.txt), [biên 1](./e2e-cart-evidence-2026-10-11/quantity-one-lower-bound-dom.txt), [hai tab quantity=3](./e2e-cart-evidence-2026-10-11/two-tabs-add-quantity-three-dom.txt).
- [Clamp 100](./e2e-cart-evidence-2026-10-11/quantity-100-clamped-dom.txt), [toast thêm tại limit](./e2e-cart-evidence-2026-10-11/add-at-limit-toast-dom.txt), [Cart vẫn 100](./e2e-cart-evidence-2026-10-11/add-at-limit-cart-unchanged-dom.txt).
- [Product pause → Cart degraded](./e2e-cart-evidence-2026-10-11/product-paused-cart-degraded-dom.txt), [Product hồi phục](./e2e-cart-evidence-2026-10-11/product-recovered-cart-dom.txt), [xoá dòng cuối](./e2e-cart-evidence-2026-10-11/delete-last-item-empty-dom.txt), [ảnh giỏ cuối lượt](./e2e-cart-evidence-2026-10-11/final-empty-cart.png).

Request hai tab: `a0244be0-9afe-44df-8f51-d484b331f3d0` và `902061a4-77e3-4a8c-ad5d-967b6249f740`. Clamp +100: `01cd05d8-4e83-4b59-ba75-336b81985740`. Add +1 tại 100: `0d2efe8e-d638-431c-b277-2e9ef3dd0104`. Xoá dòng cuối: `8d8c4912-39a3-4e8d-b32d-68221194fc9b`.
