# E2E luồng 12 — Xuất kho và Admin xác nhận giao hàng (14/10/2026)

Phạm vi: **FUL01–FUL12** trong [e2e-test-checklist.md](./e2e-test-checklist.md), gồm retest ba dòng trước đây chỉ đạt một phần (FUL01, FUL05, FUL07). Chạy trên stack local thật: Frontend `:3000` → Gateway `:8088` → Order/Inventory/Payment/Promotion/Kafka/Debezium; thanh toán Stripe Sandbox bằng thẻ test công bố 4242.

**Kết quả: 10 Đạt (FUL01–09, FUL11) và 2 Đạt một phần (FUL10, FUL12). Không phát hiện lỗi nghiệp vụ (P0/P1/P2) ở Order/Inventory.** Có 3 điểm UI mức P3 và một lần tái hiện lỗi latency Product đã biết (xem phần Phát hiện).

| ID | Kết quả | Bằng chứng chính |
|---|---|---|
| FUL01 | **Đạt** | Dispatch dòng 23 đơn 770017 qua UI Inventory: POST `physical-dispatches` 200; `physical_dispatch` đúng kho/SKU/quantity 1, vận đơn, evidence, thời điểm, actor; `on_hand` 5→4, `committed` 1→0; root `PARTIALLY_DISPATCHED` rev 3; Order line DISPATCHED (rev 3) sau event. |
| FUL02 | **Đạt** | Đơn 770010 (COMMITTED, qty 2) và 770019 (RESERVED): sai kho, sai SKU, quantity 1, quantity 3, line không tồn tại, line đã DISPATCHED, line RESERVED → `409 DISPATCH_NOT_ALLOWED` (“The line is RESERVED, not COMMITTED”); thiếu/rỗng evidence → `400`. Tồn, movement, `physical_dispatch` không đổi (movement 84→84). |
| FUL03 | **Đạt** | Cùng Idempotency-Key + body → `200 replayed:true`, không thêm movement (86→87 đúng một lần); key mới + cùng identity → `409 OPERATION_IDENTITY_CONFLICT`; cùng key khác body → `409 IDEMPOTENCY_KEY_REUSED`; key mới + body khác nhưng cùng identity → `409 OPERATION_IDENTITY_CONFLICT`; `GET /commands/{id}` trả kết quả đã lưu. |
| FUL04 | **Đạt** | Đơn 770018 (hai kho): root COMMITTED → PARTIALLY_DISPATCHED → DISPATCHED; Buyer `buyer_tab` TO_SHIP → TO_RECEIVE ngay sau dispatch đầu tiên; dispatch hết hai line vẫn `PROCESSING`, không COMPLETED. Đơn 770017 cũng đi qua hai kho (23, 24 ở kho 01a10849; 25 ở kho 01a10837). |
| FUL05 | **Đạt** | UI Admin `/admin/orders/770018`: dialog chỉ liệt kê line DISPATCHED; bỏ chọn line 27, chỉ xác nhận line 26 → POST 200 đồng bộ (không polling, không Idempotency-Key), toast “Đã xác nhận giao hàng”, đơn vẫn Đang xử lý. Nút bị khóa khi chưa có line DISPATCHED. |
| FUL06 | **Đạt** | UI: xác nhận line cuối 25 của 770017 → `COMPLETED` đúng một lần; outbox có đúng 1 `order.completed.v1` và 1 notification `ORDER_COMPLETED` (`DECIDED` ở Notification); Buyer `can_return=true`, có “Yêu cầu trả hàng”; 3 `review_eligibilities` PENDING. |
| FUL07 | **Đạt** | Line PROCESSING → `409 DELIVERY_REQUIRES_DISPATCH`; line của đơn khác/trùng → `422 INVALID_DELIVERY_CONFIRMATION`; reference trống/toàn khoảng trắng/129 ký tự, thiếu `delivered_at`, field thừa, lines rỗng → `400`; `delivered_at` trước dispatch (kể cả 1 giây) và +30 phút → `422`; Buyer `403`, không token `401`, đơn không tồn tại `404`. Một line hợp lệ + một line sai → cả lệnh bị từ chối, line hợp lệ không đổi. UI: submit khóa khi thiếu reference; thời điểm tương lai trên 770002 → POST `422` và dialog hiện “Thông tin xác nhận giao hàng chưa hợp lệ…”, dữ liệu không đổi. |
| FUL08 | **Đạt** (xem ghi chú) | Replay đúng body → `200` no-op; khác reference hoặc `delivered_at` → `409 DELIVERY_ALREADY_CONFIRMED` (không ghi đè); replay sau khi đơn COMPLETED → `200`, không phát thêm event. Đua đồng thời line cuối 770018: reference A thắng `200`, reference B `409`; đúng 1 completed event/notification. 3 request giống hệt đồng thời trên 770010: cả ba `200`, đúng 1 completed event. |
| FUL09 | **Đạt** | Đơn 770020 có voucher; dừng `promotion-service` trước khi thanh toán → Order kẹt `PAID` (Inventory vẫn COMMITTED). Dispatch qua Inventory, Order line DISPATCHED, Admin xác nhận giao khi đơn còn `PAID` → `200`, `order_completed:false`. Bật lại Promotion: sau khoảng 48 giây đơn tự về `PROCESSING` rồi `COMPLETED`, không cần xác nhận/event lại; đúng 1 completed event; voucher `USED` (12.000 VND) sau khi repair xong. |
| FUL10 | **Đạt một phần** | *Trễ:* tạm dừng connector `inventory-outbox-connector`, dispatch line 25 ở Inventory (root DISPATCHED) → Order line vẫn PROCESSING, UI Admin “Đang chuẩn bị”, xác nhận giao trả `409 DELIVERY_REQUIRES_DISPATCH`; resume → Order line DISPATCHED sau 3 giây. *Trùng:* reset consumer `order-inventory-ship-consumer` về offset 0 (replay cả 14 event Inventory): hash trạng thái line/order, 47 outbox và 6 completed không đổi. *Chưa chạy:* event lệch kho/line — không có đường hợp lệ để tạo event này mà không giả event Kafka; repo cũng chưa có test tự động cho nhánh này. |
| FUL11 | **Đạt** | Kho QA (`01a128db…`) đặt `OUTAGE` + `is_active=false` sau khi 770010 đã COMMITTED: `sku_availability_state.is_in_stock` của SKU thành `false` (allocation mới bị ảnh hưởng); reservation line vẫn COMMITTED tại đúng kho, không tự đổi/hủy. Dispatch line cũ khi kho đang OUTAGE → `200`, tồn giảm đúng. Đã khôi phục kho về NORMAL/active (revision 3); UI danh sách kho hiện “Nhận phân bổ mới”. |
| FUL12 | **Đạt một phần** | Line của đơn legacy 770002 đã DISPATCHED từ 03/10 (11 ngày): `order_fulfillment_delivery_confirmation_overdue = 1.0` trên Prometheus của Order; đơn vẫn `PROCESSING`, tab TO_RECEIVE, `can_return=false`, UI vẫn “Đã xuất kho/Đang xử lý” và nút xác nhận còn dùng được; không có gì tự giao. Giới hạn: fixture này là dữ liệu legacy (Inventory không có reservation tương ứng), chưa chạy 7 ngày thật từ dispatch mới; nhánh này còn được `CheckoutFlowIT.dispatchedButUnconfirmedLinesAreCountedAsOverdue` đẩy lùi `dispatched_at` 8 ngày. |

Ghi chú FUL08: các request đồng thời dùng cùng một tài khoản Admin (cùng token) để tạo đua trên server; không có hai danh tính Admin khác nhau, nên `delivery_confirmed_by` chỉ có một giá trị. Tuần tự hóa nằm ở khóa order phía server nên không phụ thuộc danh tính.

## Dữ liệu tạo cho lượt chạy

- Buyer QA `qa-ful12-20261014@technova.test` (profile + địa chỉ mặc định). Admin: `admin@technova.test`.
- Nhập kho `SUPPLIER_RECEIPT` 5 đơn vị cho 5 SKU: Nova Light 1, 2 và Camera Luma 1 ở kho `01a10849…` (ưu tiên 12); Nova Light 3 và Camera Luma 2 ở kho `01a10837…` (ưu tiên 19) để allocation tự chia hai kho.
- Đơn: **770017** (3 line, 2 kho, 1.170.000 ₫, COMPLETED); **770018** (2 line, 2 kho, 1.480.000 ₫, COMPLETED); **770020** (1 line qty 3 + voucher 12.000 ₫, COMPLETED); **770010** (fixture cũ qty 2, COMPLETED); **770019** (chưa thanh toán, để thử dispatch line RESERVED, đã hết hạn → CANCELLED); **770016** (lần đầu thất bại do tôi thao tác trình duyệt quá lâu, hết hạn 10 phút → CANCELLED, không phải lỗi sản phẩm).
- Đơn 770017/770018/770020 tạo preview/submit qua API Buyer; thanh toán bằng form Stripe Sandbox trên UI. Dispatch dòng 23 đi qua UI Inventory; các dispatch còn lại qua API Inventory Admin thật. Không sửa SQL, không giả event; hai thao tác can thiệp hạ tầng (pause/resume connector, dừng/bật Promotion, reset offset consumer) đã hoàn tác, trạng thái cuối: connector `RUNNING`, Promotion `healthy`, Order `healthy`, kho QA `NORMAL`.
- Đơn **770002** (legacy) được giữ nguyên là DISPATCHED để làm bằng chứng cảnh báo quá hạn.

## Phát hiện

Không có lỗi nghiệp vụ mới. Các điểm cần xem:

1. **P3 — Địa chỉ hiện mã hành chính thô ở chi tiết đơn.** Đơn mới hiển thị `1 Duong QA Giao Hang, 26734, 760, 79` ở cả `/orders/{id}` (Buyer) và `/admin/orders/{id}`, trong khi trang checkout hiển thị tên phường/quận/tỉnh. Đơn legacy 770002 có địa chỉ đầy đủ chữ nên không lộ ra. Cần quyết định hiển thị theo snapshot hay tra cứu mã.
2. **P3 — Toast sai ngữ cảnh khi xác nhận một phần.** [delivery-confirmation-dialog.tsx:79](../../frontend/src/components/admin/orders/delivery-confirmation-dialog.tsx:79) luôn nói “Các dòng còn lại cần được kho xuất và xác nhận giao riêng” kể cả khi các dòng còn lại đã được kho xuất (770018: line 27 đã DISPATCHED), lúc đó chỉ còn chờ Admin xác nhận.
3. **P3 — Chi tiết Admin của đơn đã thanh toán vẫn hiển thị “Hạn thanh toán”** (770017 COMPLETED vẫn ghi 14:02) và dòng gợi ý “Đơn hiện không có thao tác vòng đời tự động phù hợp…” trên đơn đã hoàn thành.
4. **Latency Product (đã biết, P1 theo checklist) tái hiện**: ba lần đầu thêm giỏ sau thời gian nghỉ, hai lần trả `503 PRODUCT_UNAVAILABLE` rồi thành công khi thử lại; Preview checkout đầu tiên trên UI hiện “Thanh toán đang gián đoạn” rồi phục hồi khi bấm “Thử lại cùng báo giá”. Không liên quan trực tiếp đến luồng xuất kho/giao hàng.
5. **Dữ liệu fixture bị nhân đôi do thao tác kiểm thử, không phải lỗi ứng dụng.** Dispatch dòng 23 của 770017 lưu `dispatch_id = QA-FUL-770017QA-FUL-770017-A-A`, vận đơn và evidence cũng bị lặp, vì tôi dùng `form_input` rồi gõ tiếp vào cùng ô React trong công cụ trình duyệt. Bản ghi `physical_dispatch` là bất biến nên giữ nguyên; các giá trị này chỉ là chuỗi tham chiếu, không ảnh hưởng tồn hay trạng thái.
6. **Một lỗi script của tôi**: khi thử reference trống, hàm trợ giúp thay chuỗi rỗng bằng reference mặc định nên line 23 của 770017 được giao sớm bằng API (reference `QA-REF`). Ca “thời điểm trước dispatch/tương lai” được chạy lại đúng trên line 24; không ảnh hưởng kết luận.

## Chưa chạy / giới hạn

- FUL10: event dispatch lệch kho/line (không có harness hợp lệ).
- FUL12: chưa chờ 7 ngày thật từ dispatch mới; hai Admin khác danh tính (FUL08).
- Chưa kiểm thử đa kho kết hợp subset refund (thuộc luồng 13), kiểm tra trên trình duyệt mobile/dark cho dialog xác nhận và trang phân bổ kho.
- `form_input` của công cụ trình duyệt không cập nhật state của input React nên mọi nhập liệu UI trong lượt này dùng bàn phím mô phỏng.
