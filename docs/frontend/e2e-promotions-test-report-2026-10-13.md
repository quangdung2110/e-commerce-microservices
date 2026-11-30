# E2E luồng 16 — Admin campaign, voucher và markdown

> Cập nhật sau sửa 13/10: integer Promotion và Stripe theme đã retest đạt; badge đã sửa/regression đạt, chưa thêm PAID E2E mới. ([sửa ba lỗi 13/10](./promotion-cart-payment-fix-report-2026-10-13.md)). Các kết quả dưới đây mô tả lượt chạy trước sửa.

Ngày chạy: **13/10/2026**, local TechNova, UI GMT+7; timestamp JSON/log là UTC. Phạm vi: **PROMO01–14** trong [checklist](./e2e-test-checklist.md). Kết quả: **11 Đạt ở nhánh chính, 1 Có lỗi, 2 Đạt một phần**. Đã retest hai khoảng trống cũ: cursor của PROMO01 và evaluation backend của PROMO03.

“Đạt” dùng định nghĩa của checklist: nhánh chính qua UI/backend thật. Bảng dưới ghi riêng những biến thể chạy qua API hoặc can thiệp vận hành; không chứng nhận mọi biến thể đều được thao tác qua UI. Chưa sửa mã sản phẩm trong đợt test này. Workspace có thay đổi từ công việc khác; kết quả mô tả hành vi quan sát tại thời điểm chạy.

## Cách chạy và dữ liệu

UI localhost:3000 → Gateway:8088 → service thật. Dùng Admin QA sẵn có và Buyer riêng `qa-promo16-20261013@technova.test`, được người dùng cho phép tạo/verify bằng OTP local. Test stale form dùng hai phiên độc lập UI và API của cùng tài khoản Admin; chưa dùng hai danh tính Admin khác nhau. Product và campaign mang mã QA riêng; không sửa campaign gốc 1–6. Giỏ Buyer QA cũ được giữ lại SKU Terra có sẵn, chỉ bỏ SKU do đợt này thêm.

Fault injection giới hạn ở fixture: mất response qua proxy localhost:3016, xóa runtime Redis theo promotion ID QA, key sai kiểu sau commit, trì hoãn scheduler bằng pause có watchdog/unpause, restart Promotion và phát lại nguyên event ACTIVE đã thật sự phát ra. PostgreSQL chỉ đọc bằng chứng, không sửa dữ liệu; không chế event kinh doanh giả. Token, password, OTP và client secret được che trong evidence.

## Kết quả từng ID

| ID | Kết quả | Bằng chứng và phạm vi đã chạy |
|---|---|---|
| PROMO01 | **Đạt** | UI list, status filter/reload, tabs, copy tạo DRAFT mới, sửa tên/reload; lịch 09:00 GMT+7 lưu 02:00Z. Tạo thêm fixture để UI đi tới/lùi hai trang cursor, không trùng ID; API đối chiếu cursor. Phase/filter có bằng chứng đợt 12/10; khoảng trống cursor đã retest. Children dùng revision campaign cha. |
| PROMO02 | **Có lỗi** | Ba distribution/validity, fixed/percentage/cap/min-order/budget đọc lại; pool thiếu, validity thiếu, bps >10000 bị chặn. Duration 7 ngày và 1 giờ, FIXED_DATE được giữ đúng, không tự 30 ngày. **API nhận số thập phân rồi cắt phần lẻ để persist** ở tiền/bps/quota; xem F16-01. |
| PROMO03 | **Đạt** | UI AND/OR lồng và client chặn group rỗng từ đợt trước được đối chiếu với readback. API retest malformed/empty/unknown field/operator; backend evaluate IN=ANY, NOT_IN=ALL-not-match, missing facts=false, nested AST. Client tự khai user.tier=GOLD không tạo trusted fact; checkout_channel=WEB bị từ chối. |
| PROMO04 | **Đạt một phần** | UI publish ACTIVE, API publish UPCOMING, hết hạn bị 409 INVALID_STATE_TRANSITION; UI fields khóa, API sửa sau publish bị chặn. SQL đọc pool promo11=3, promo45=1. Campaign rỗng publish 200: contract/domain hiện không yêu cầu ít nhất một child, cần chốt ý nghĩa “thiếu definition hợp lệ”; chưa kết luận lỗi nghiệp vụ. |
| PROMO05 | **Đạt** | API trước start/trong ACTIVE/sau end; UI trước start không mở save/claim, sau end reject. Campaign43 ACTIVE: UI save46/claim47 thành công; sau natural end markdown 900→1000, public đã lưu vẫn giảm100, tổng900. Scheduler pause qua cả start/end rồi phục hồi: ENDED, không kéo dài save/claim, không áp markdown hết hạn. Restart trong ACTIVE campaign42 giữ pool/claim; không phải restart chính xác tại millisecond boundary. |
| PROMO06 | **Đạt** | UI publish→pause→cancel với reason/confirm code; không nút resume. API PAUSED→PUBLISHED và edit published bị 409. New save/claim bị chặn khi pause; wallet đã lưu vẫn có thể eligible sau pause/cancel theo validity. |
| PROMO07 | **Đạt** | UI copy campaign5→7 với mã child mới; IDs mới, config giữ, counters0. API copy cancelled và campaign đã có order paid: counters/claim/used budget reset ở bản copy, nguồn giữ consumed. Duplicate code409; copy campaign có rule invalidated bỏ rule, không dangling. |
| PROMO08 | **Đạt** | UI Admin grant cho UUID Buyer, Buyer thấy wallet/expiry. API grant UPCOMING201, replay200 cùng wallet, hết quota409; grant lại USED của order770011→ALREADY_USED_VOUCHER, expired wallet→VOUCHER_EXPIRED. |
| PROMO09 | **Đạt** | Cả form campaign/voucher/markdown giữ input khi UI save stale nhận412, cảnh báo và reload lấy revision mới. Phiên Admin API đồng thời sửa parent, không overwrite. API child stale bị412; patch nested discount cả khối giữ field khác. |
| PROMO10 | **Đạt** | UI tạo product markdown12.34%, cap20000 rồi publish. Product A100001→87661, B50000→43830; Search/PDP/Cart hiện giá; order thật dùng giá đã đổi A200001→180001. API thay base lúc ACTIVE tái tính cap; fixed300000 clamp về0 cho cả hai SKU. |
| PROMO11 | **Đạt** | API tạo/transition các campaign cạnh tranh, quan sát giá Product thật: priority20 thắng→170001; tie ruleID nhỏ thắng; pause winner→160001; cancel winner kế→180001. Không cộng markdown. Biến thể đổi winner do natural end chưa chạy riêng; natural end được kiểm trong PROMO05. |
| PROMO12 | **Đạt** | API xóa Product QA qua workflow thật, UI rule hiện “Vô hiệu hoá” và lý do Product bị xóa, fields khóa. Clone bỏ rule; tạo rule cho tombstone bị chặn; Search không còn Product. Replay nguyên ACTIVE cũ sau pause/delete/end không phục hồi giá hay Product. Đây là replay stale/duplicate event thật, chưa chứng nhận first delivery của event chưa từng xử lý. |
| PROMO13 | **Đạt một phần** | UI quote eligible rồi cạnh tranh reserve hết budget: Submit409 PROMOTION_CHANGED/action CHANGE_VOUCHER/promotion_reason BUDGET_EXHAUSTED, không thêm order. Sau release, direct voucher thanh toán Sandbox770011; counter1/budget10000 và một receipt finalized. Mất response trên **replay receipt đã hoàn tất** rồi retry giữ nguyên receipt/counters. **Chưa chứng nhận timeout lần confirm đầu sau capture khi receipt chưa commit/forward repair còn pending.** |
| PROMO14 | **Đạt** | Runtime fixture mất: rebuild replay cùng claim, competitor OUT_OF_STOCK, durable count1. UI create campaign39 commit201 nhưng mất response: form giữ input, tìm/readback một record, tạo trùng409. UI publish40 commit nhưng Redis post-commit sync lỗi: claim fail closed; dọn key riêng, rebuild201/replay200, competitor409. Scheduler lag/restart bổ sung ở PROMO05. Không chứng nhận mọi tổ hợp hỏng DB/Redis/network toàn hệ thống. |

## Lỗi cần xử lý

### F16-01 — P1: API cắt phần lẻ thay vì từ chối dữ liệu integer

Tái hiện bằng API Admin local trên campaign DRAFT, với If-Match đúng. Gửi payload hợp lệ ngoại trừ một field số nguyên có phần lẻ. Kỳ vọng 400/422 và không persist. Thực tế POST child **201**, trả và lưu giá trị đã cắt phần lẻ:

| Field | Gửi | Lưu | Request ID |
|---|---:|---:|---|
| discount.value.amount_minor | 1.5 | 1 | 4cb0a3cc-e878-41fd-ae3e-fe1c341c4ca1 |
| discount.value_basis_points | 1234.9 | 1234 | d72c1c1b-89e4-4914-934f-1c58a9415a93 |
| min_order_amount.amount_minor | 100.9 | 100 | 6047adc7-3c83-4160-807d-be63b2a07f0b |
| budget.total_claim_quantity / total_redemption_quantity / total_budget.amount_minor | 2.9 / 3.9 / 100000.9 | 2 / 3 / 100000 | b77e85d9-1aee-4f52-97da-ff9867d20379 |

Bằng chứng: [guards đúng DRAFT/ETag](./e2e-promotions-evidence-2026-10-13/guards-1791867594093.json), [money edges](./e2e-promotions-evidence-2026-10-13/money-edges-1791868034134.json). Ảnh UI không chứng minh được malformed JSON này; lỗi nằm ở server boundary dù form có thể chặn ở client. Hệ quả: discount, threshold và quota được lưu khác ý định caller, vi phạm expected integer. Cần kiểm tra cấu hình coercion lúc deserialize và reject số không nguyên trước persist; chưa triển khai sửa.

### F16-02 — P1: badge giỏ không cập nhật sau PAID

Tái hiện lỗi đã có ở [báo cáo Cart 13/10](./e2e-cart-test-report-2026-10-13.md). Buyer mua 3 SKU QA trong order770011; sau webhook Order PAID/PROCESSING và backend Cart đã rỗng, header success/chi tiết order vẫn báo **3**. Vào `/cart` mới thấy giỏ rỗng và badge hết. Bằng chứng: [success](./e2e-promotions-evidence-2026-10-13/Sandbox-payment-success.png), [order paid](./e2e-promotions-evidence-2026-10-13/Order-770011-paid.png), [Cart rỗng](./e2e-promotions-evidence-2026-10-13/Cart-empty-after-paid.png). Chưa sửa trong đợt này.

### F16-03 — P1: dependency gián đoạn trong luồng thật

Các lỗi sau xuất hiện khi không chủ động tiêm fault vào request đó; retry phục hồi. Không tính 503 cố ý khi làm hỏng runtime hoặc 404 tạm thời trong restart là bug mới.

- Thêm SKU QA vào giỏ: 503 PRODUCT_UNAVAILABLE, request `9d42cc69-1f0c-4697-87f8-a5b471403724`.
- PDP: “Thông tin sản phẩm đang tạm gián đoạn”, trace `69594989fa2703c5837d728bef1c71ed`; nút Retry phục hồi. [Ảnh PDP](./e2e-promotions-evidence-2026-10-13/PDP-interrupted.png).
- Preview Checkout: 503 CHECKOUT_UNAVAILABLE, trace `59be9e83694f0b0cbc1f347e18d66878`. [Ảnh](./e2e-promotions-evidence-2026-10-13/Checkout-interrupted-boundary.png), [log](./e2e-promotions-evidence-2026-10-13/checkout-boundary-errors.log).

Log cùng trace lúc **06:23:45 UTC** cho thấy Product GetBatchSkus gRPC OK **1101ms**, headers1072ms; DependencyGuard product timeout **1202ms**, budget1000ms, sau đó Preview503. Retry lúc06:25:11 Product OK31ms và quote thành công. Đây là bằng chứng vượt budget ở lần gọi này; chưa đủ kết luận nguyên nhân sâu của độ trễ hoặc tất cả lỗi Cart/PDP có cùng root cause. Môi trường cũng có hoạt động rebuild khác trong ngày.

### F16-04 — P2: Payment Element dark mode khó đọc

Trong Sandbox, input sáng nhưng label tương phản thấp khi theme tối. Ghi nhận lại vấn đề X10 đã có trong [live-local](./live-local-2026-10-11.md); chưa chạy đầy đủ contrast/a11y để chứng nhận mức độ trên mọi viewport. Không lưu ảnh có thông tin thẻ.

## Hai điểm chưa thể chứng nhận toàn bộ

**PROMO04:** Campaign không có voucher/markdown vẫn publish200. [Workflow](../promotion/workflows.md) và [domain](../promotion/domain.md) mô tả validate children/pool nhưng không nêu min children. Cần quyết định có cấm campaign rỗng hay chỉ cấm child definition invalid. Không gán đây là lỗi chắc chắn theo một quy tắc chưa có.

**PROMO13:** Thử trì hoãn Promotion trước bước payment đã được phục hồi trước khi người dùng bấm thanh toán. Do đó không có capture trong thời gian fault. Proxy mất response chỉ replay CONFIRM của receipt đã finalized. Không dùng kết quả này để kết luận initial confirm timeout, forward repair pending hoặc mọi crash window đều đạt. Nhãn “forward repair” trong một assertion cũ chỉ là kiểm một receipt finalized, không phải bằng chứng nhánh fault đầu tiên. Cần một đợt Sandbox có điều phối fault chính xác sau capture để hoàn tất phần này.

## Đơn thật trong Sandbox và cleanup

Order **770011**: 3×180001=540003 VND; voucher DIRECT_GRANT33 giảm10000; final **530003 VND**. Người dùng tự bấm nút cuối thanh toán; webhook xác nhận PAID/PROCESSING. SQL đọc thấy một receipt `REDEEM_FINAL:770011:33`, finalized; used_quantity1/used_budget10000. Sau quyền hoàn tiền cụ thể của người dùng, Admin refund toàn bộ được chấp nhận; Order/payment **REFUNDED**, refund case **SUCCEEDED**, amount530003. Voucher và budget vẫn consumed đúng policy, không trả lại sau refund.

Đã xóa hai Product QA disposable, dọn SKU boundary khỏi giỏ Buyer riêng, cancel các campaign QA PUBLISHED/PAUSED; giữ DRAFT và lịch sử claim/wallet/receipt/order để audit. Account QA và địa chỉ giả còn để đọc bằng chứng. Không chạy publish chỉ để dọn DRAFT. [Trạng thái fixture cuối](./e2e-promotions-evidence-2026-10-13/final-fixtures.json) và [mục lục bằng chứng](./e2e-promotions-evidence-2026-10-13/README.md) chỉ rõ artifact nên đọc. Các tiến trình harness/proxy đã dừng sau khi chốt.

![Voucher đã lưu còn dùng được sau natural end; markdown trở về giá gốc](./e2e-promotions-evidence-2026-10-13/PROMO05-saved-usable-after-end.png)

![Đơn Sandbox 770011 đã hoàn tiền thành công](./e2e-promotions-evidence-2026-10-13/Order-770011-refunded.png)
