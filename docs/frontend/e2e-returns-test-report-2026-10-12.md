# E2E Return/Inventory — 2026-10-12

## Kết quả

Đã chạy bằng UI thật trên frontend local hiện hữu, gateway và backend đang chạy; không rebuild/deploy. Nhánh một dòng hàng, số lượng đầy đủ, toàn bộ FAIL đã hội tụ từ Buyer → Order → Inventory → Payment Sandbox. Không phát hiện lỗi nghiệp vụ mới trong nhánh đã chọn.

| Nhánh | Kết quả | Bằng chứng chính |
|---|---|---|
| RET01 — chọn đủ số lượng | PASS | Buyer chọn dòng 9 với quantity 1/1; order UI sau submit hiển thị một dòng hàng trả. |
| RET02 — guard trạng thái rỗng | PASS (empty only) | Trước submit, chưa chọn dòng thì CTA gửi yêu cầu bị disable. Không thử payload invalid bằng API. |
| RET03 — one-shot UI guard | PASS | Sau khi quyền trả đã dùng, `/orders/770009/return` hiển thị “Đơn hàng không thể gửi yêu cầu trả”; không gửi request lần hai. |
| RET07 — nhận hàng trả | PASS | Admin Inventory nhận 1/1 tại kho QA đang hoạt động/NORMAL; scope chuyển sang đang nhận và kiểm định. |
| RET09 — toàn bộ inspection FAIL | PASS | Kiểm định cuối quantity 1/1, FAIL/DAMAGED; scope hoàn tất dù pass 0, fail 1; refund thành công. |
| RET12 — hội tụ tài chính/scope | PASS | Buyer UI hiển thị “Hoàn tiền thành công”, số tiền dự kiến 13.900.000 ₫ và kho đã hoàn tất. Read-only backend confirmation có đúng một refund thành công 13.900.000 VND; scope CLOSED/REFUNDED. |
| INV16 — quarantine sau khi đóng scope | PASS | Sau khi scope đóng, hàng đợi cách ly còn 1/1 SKU, lý do “Hư hỏng”; không xử lý/dispose phần tồn dư. |

## Fixture và thao tác

- Đơn QA `770009`, dòng `9`, SKU `01a0f1ee-d33a-7648-b3dd-a5b0b176dd6e`, quantity `1`, tổng `13.900.000 VND`; đơn ban đầu COMPLETED/PAID.
- Buyer gửi yêu cầu một lần qua UI, chọn toàn bộ quantity 1. Request đã được chấp nhận; không thử lại khi UI đang chờ.
- Refund request `rfr_01a12fe8-c71b-7234-b017-c50e3dbb6b11`; operation `01a12fe8-c6fd-755e-bdf1-aaf1adc47f11`; scope `01a12fe8-d16a-71d7-b48d-c2fc206ab14f`.
- Kho `01a128db-5aae-7476-8bc5-bb7205b4c0ea` được đọc trên Admin UI là đang hoạt động và NORMAL.
- Receipt UI command `4d94179f-75e9-4e4c-8c42-9acb05d1ddfa`, operation `01a12fed-3578-714b-a701-422668a02d3f`; received quantity 1/1 vào cách ly.
- Inspection UI command `cd960f9f-ced1-41bb-8ab4-646f9116f919`, operation `01a12fee-789a-7b57-b18a-fa896fab7377`; final result FAIL, reason DAMAGED, quantity 1/1.
- Identity references bắt đầu bằng `QA-E2E-RET-20261012`. Scope cuối CLOSED/REFUNDED revision 4; line 9 received 1, passed 0, failed 1. Payment có một refund row `RFD_01M4QYX3H4AGW6JEG04MRTKN3F`, SUCCESS, 13.900.000 VND. Inventory QA warehouse còn quarantine 1; disposition chưa ghi nhận.

## Giới hạn kết luận

Fixture chỉ có một dòng quantity 1, không voucher. Kết quả này không chứng nhận subset/partial return, rounding/voucher allocation, RET16 hay J08. RET02 chỉ kiểm guard empty; không dùng API để ép trạng thái invalid. RET03 chỉ xác nhận guard UI sau khi one-shot đã tiêu thụ; không kiểm duplicate webhook hoặc lost-response replay. Case refund one-shot đã được tiêu thụ vĩnh viễn; hàng FAIL còn trong quarantine để lại cho QA follow-up. Đây là Payment Sandbox local, không có tiền thật.

Chi tiết trạng thái UI đã khử dữ liệu riêng tư nằm trong [bằng chứng UI](e2e-returns-evidence-2026-10-12/ui-observations.md).

Snapshot read-only bổ sung: [Order](e2e-wave-evidence-2026-10-12/order-after-inspection.txt), [Inventory](e2e-wave-evidence-2026-10-12/inventory-after-inspection.txt), [Payment](e2e-wave-evidence-2026-10-12/payment-after-inspection.txt).
