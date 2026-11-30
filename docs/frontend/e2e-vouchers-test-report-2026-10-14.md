# E2E luồng 9 — Voucher của Buyer trong checkout

Ngày chạy: **14/10/2026**, local TechNova, UI GMT+7; timestamp JSON/log là UTC. Phạm vi: **VCH01–16** trong [checklist](./e2e-test-checklist.md). Kết quả lượt chạy: **13 Đạt, 3 Có lỗi** (VCH05, VCH06, VCH07); sau khi sửa F09-01 và F09-03, checklist tính VCH06/VCH07 là **Đạt sau sửa**, chỉ VCH05 còn **Có lỗi** vì F09-02 chưa sửa; VCH10 và VCH16 tính là Đạt nhưng còn giới hạn ghi bên dưới. Đã retest ba ô trước đây "Đạt một phần" (VCH01, VCH08, VCH10) và ô bị chặn (VCH16). **Phát hiện 3 lỗi (F09-01…F09-03), chưa sửa mã sản phẩm.**

Lượt chạy gồm hai phần: Codex chạy VCH01–VCH14 (nhánh hủy chưa thanh toán) và dừng giữa chừng trước khi viết báo cáo; phần còn lại (nhánh thanh toán thành công + refund của VCH14, đổi tài khoản của VCH16) và báo cáo này do lượt tiếp theo hoàn thành. Kết quả của phần Codex lấy từ evidence nó để lại trong [evidence](./e2e-vouchers-evidence-2026-10-14/) (`requests.json` có 29 check PASS/FAIL, snapshot/ảnh từng bước), không chạy lại.

## Cách chạy và dữ liệu

UI localhost:3000 → Gateway:8088 → service thật. Buyer A `qa-cart-20261013@technova.test`, Buyer B `step11@technova.test`, Admin QA sẵn có. Campaign/voucher mang mã `QA VCH9 …` do harness tạo (`harness.mjs`, `prepare.js`); không sửa campaign gốc. Thanh toán dùng thẻ test Stripe 4242 ở chế độ test.

Fault injection giới hạn ở fixture: proxy local `localhost:3019` (hiện đã dừng) giả lập 202/mất response/429/stale tray/drop Preview; tranh budget bằng `POST /internal/v1/promotion-allocation/reservations`. **Nhánh 202 của VCH05 là mô phỏng bằng proxy, chưa chứng nhận DB persistence chậm thật.** PostgreSQL chỉ đọc để lấy bằng chứng.

## Kết quả từng ID

| ID | Kết quả | Bằng chứng và phạm vi đã chạy |
|---|---|---|
| VCH01 | **Đạt** | Tray có WALLET/PUBLIC, eligible/ineligible, applied. Eligible đứng trước; estimated discount giảm dần; tie theo promotion_id tăng. Lý do ineligible bằng tiếng Việt ("Đơn hàng chưa đạt giá trị tối thiểu", "chưa đáp ứng điều kiện"). Estimate không đổi tổng quote. [Ảnh](./e2e-vouchers-evidence-2026-10-14/VCH01-ranked-tray.png). |
| VCH02 | **Đạt** | WALLET `required_action=NONE`: chỉ Preview mới (không Save/Claim), tổng 100.001→90.001. |
| VCH03 | **Đạt** | PUBLIC_SAVE: PUT `{}` rồi Preview mới, 100.001→80.001; ví còn SAVED, chưa USED. |
| VCH04 | **Đạt** | LIMITED_CLAIM: POST đúng `expected_campaign_revision` lấy từ tray, Preview sau khi claim committed, 100.001→85.001. |
| VCH05 | **Có lỗi** | Mô phỏng 202: UI giữ intent, tự chờ 30 giây rồi hiện nút "Tiếp tục kiểm tra voucher", không coi là thất bại; resume cùng promotion/revision → committed. Mất response sau commit: UI khóa đặt hàng, replay nhận lại đúng wallet cũ. **Preview ngay sau claim gặp 503 (F09-02).** |
| VCH06 | **Có lỗi** | Hai Buyer tranh suất cuối: một 201, một 409 `OUT_OF_STOCK`. Cùng Buyer gửi claim đồng thời lần hai: cả hai 200, cùng wallet và cùng expiry. **Lần đầu cùng Buyer đồng thời: một request 409 `FINAL_COMMAND_STATE_INCONSISTENT` dù wallet đã tạo (F09-01)**; replay sau đó 200 cùng wallet. Chưa chạy "hai tab trình duyệt" cùng claim — mới chạy bằng API. |
| VCH07 | **Có lỗi** | API: stale revision → 409 `CLAIM_GATE_STALE`; trước start / tại end / đã đóng → 409 `CAMPAIGN_NOT_ACTIVE`; pool hết → 409 `OUT_OF_STOCK`; PAUSED bị chặn trên UI. **UI kẹt khi gặp stale revision (F09-03).** |
| VCH08 | **Đạt** | Retest UI: thay A→B, bỏ voucher (gửi `promotion_id=null`), đổi địa chỉ, tải báo giá mới — luôn tối đa một voucher, tổng khớp lựa chọn, không tự submit. Token cũ → 410. |
| VCH09 | **Đạt** | Save pending/unknown: UI khóa mọi nút áp dụng và đặt hàng; "Thử lại" giữ intent, replay xác nhận. Preview mất response: quote cũ bị khóa, "Thử lại cùng báo giá" lấy lại quote mới khớp voucher. |
| VCH10 | **Đạt** (giới hạn) | Tray 503 (timeout) và 429 (Retry-After 5s): chỉ vùng voucher báo lỗi, quote còn hợp lệ, nút đặt hàng không bị phá; retry 200. Token superseded → 410 và chặn submit. **Chưa chạy** token hết hạn và token đã submit (chuyển sang submission recovery). |
| VCH11 | **Đạt** | Không apply sai: chưa sở hữu → `VOUCHER_NOT_OWNED` (Preview 422), hết hạn → `VOUCHER_EXPIRED`, dưới min → `MIN_ORDER_NOT_MET`, sai rule → `CONDITIONS_NOT_MET`. Budget cạnh tranh sau khi quote eligible: Submit bị từ chối "Voucher vừa thay đổi…/Voucher đã hết lượt sử dụng", hiện "Xem báo giá mới", không tạo đơn. |
| VCH12 | **Đạt** | 12,34% làm tròn xuống số nguyên (80.001→9.872); cap 10.000 đúng; markdown trước voucher (100.001→80.001, voucher tính trên 80.001); fixed vượt subtotal bị clamp; final còn 1 VND được chấp nhận, final 0 VND bị từ chối. |
| VCH13 | **Đạt** | Wallet đã lưu khi campaign PAUSED/CANCELLED vẫn eligible ở cả ba validity mode. Campaign ENDED tự nhiên: CAMPAIGN_END → `VOUCHER_EXPIRED`; DURATION_AFTER_SAVE và FIXED_DATE vẫn eligible. |
| VCH14 | **Đạt** | Hủy khi chưa thanh toán (770014): wallet vẫn SAVED/eligible. Đơn 770015: trước thanh toán SAVED; sau Stripe thành công **USED** gắn `used_order_id=770015`, budget used_quantity 1 / 10.000 ₫; Admin refund pre-dispatch → "Đã hoàn tiền" ngay trên UI, **wallet vẫn USED và budget không đổi** (không restore). [DB](./e2e-vouchers-evidence-2026-10-14/VCH14-paid-refund-db.txt). |
| VCH15 | **Đạt** | 205 ứng viên PUBLIC; voucher tốt nhất (id 276) nằm cuối tập vẫn được xếp hạng #2 sau fixed-clamp, trả 50. Lần đầu harness FAIL vì token quote bị superseded (410), không phải lỗi sản phẩm; retest trên browser đạt. |
| VCH16 | **Đạt** (giới hạn) | API: Buyer B đọc tray của quote A → 404. Trình duyệt: đăng xuất A, đăng nhập B trên cùng browser → `/checkout` của B chỉ có địa chỉ/giỏ của B, không có voucher, báo giá hay địa chỉ của A. **Chưa chạy** dùng token A trực tiếp trên URL tray bằng phiên B qua UI; giỏ B bị "không đủ hàng" nên chưa có tray riêng của B để so sánh cache. |

## Lỗi cần xử lý

### F09-01 — P1: claim đồng thời lần đầu của cùng Buyer trả 409 dù wallet đã tạo — **đã sửa và retest đạt**

> Sửa 14/10 trong promotion-service. Hai request của cùng user dùng chung một `claim_id`; request thua bị chặn ở `UPDATE coupon_claims … WHERE status='AVAILABLE'` chờ request thắng, rồi thấy 0 dòng và claim đã `CLAIMED` bởi chính user nên kết luận nhầm "wallet bị xóa", dù wallet vừa được commit. [ClaimPersistenceService](../../java/services/promotion-service/src/main/java/com/platform/promotionservice/service/ClaimPersistenceService.java) nay đọc lại wallet và trả replay `created=false`. Test đồng thời mới lộ thêm một cửa sổ cùng họ: request đến sau khi request thắng đã commit và dọn pending nhận `ALREADY_CLAIMED` (Lua) dù wallet đã có; [ClaimService](../../java/services/promotion-service/src/main/java/com/platform/promotionservice/service/ClaimService.java) nay đọc lại wallet trước khi từ chối. `ClaimAndTombstoneIntegrationTest.concurrentClaimsOfOneUser` (6 luồng × 20 user): trước sửa fail ngay lượt đầu với đúng thông điệp lỗi trên; sau sửa đạt, cùng 74 test promotion-service xanh. Retest stack local sau build lại: 12 voucher × 6 luồng cùng Buyer = 72 request, **12 × 201 và 60 × 200 replay, không lỗi**; DB 12 wallet, `claimed_quantity` mỗi voucher = 1. Dữ liệu QA: campaign 54 "QA F09-01 RACE". Mô tả gốc bên dưới.

Hai POST `/api/v1/me/promotion-voucher-claims` cùng promotion, cùng Buyer, gửi song song trên campaign vừa publish. Kỳ vọng cả hai thành công (một 201, một replay 200) hoặc request thua nhận 202/409 có thể retry. Thực tế một request **409 `FINAL_COMMAND_STATE_INCONSISTENT`** — "Claim is owned by the user but the wallet row is missing" (request `9e36167c-8dcb-4392-8fdd-7d8446134570`, 04:52:26Z, `retryable:false`) — trong khi request kia 201 và wallet 36 tồn tại. Replay sau đó 200 cùng wallet 36, nên dữ liệu cuối đúng. Hệ quả: request thua đọc receipt đã có nhưng wallet chưa commit (race giữa receipt và wallet), trả lỗi `retryable:false` nên UI coi là thất bại cứng. Chưa tái hiện ở lần chạy đồng thời thứ hai (đạt), nên đây là race không ổn định. Bằng chứng: check "VCH06 first concurrent same user one wallet" trong [requests.json](./e2e-vouchers-evidence-2026-10-14/requests.json).

### F09-02 — P1: Preview ngay sau claim trả 503 do Redis timeout 200 ms

Sau claim thành công, Preview kế tiếp gặp 503 `CHECKOUT_UNAVAILABLE`: `RedisUnavailableException: redis peek_preview failed` do `FluxTimeout` (cấu hình `redis-timeout: 200ms` trong checkout-service `application.yml`). Request `e0e942d6-db00-4855-9a7e-d207f3167a81` (04:52:45Z, 831 ms) và `dc7280b5-f1f8-4b9a-9630-0ec737b7e321` (04:53:46Z, 1216 ms); log: [checkout-failures.jsonl](./e2e-vouchers-evidence-2026-10-14/checkout-failures.jsonl). Retry phục hồi. Ngoài lượt Codex, lượt này cũng gặp 503 `CHECKOUT_UNAVAILABLE` ở Preview lần đầu sau đăng nhập (trace `d19a56566857de9d0609cd7005dace66`): DependencyGuard product timeout 1017 ms so với budget 1000 ms; retry thành công. Cùng họ với F16-03 trong [báo cáo Promotion 13/10](./e2e-promotions-test-report-2026-10-13.md): timeout ngân sách ở lần gọi lạnh. Chưa đủ để kết luận nguyên nhân sâu của độ trễ.

### F09-03 — P1: UI kẹt khi nhận `CLAIM_GATE_STALE` — **đã sửa và retest đạt trên browser**

> Sửa 14/10: `unresolved` trong [use-checkout-vouchers.ts](../../frontend/src/hooks/use-checkout-vouchers.ts) loại trừ `CLAIM_GATE_STALE`, nên khay không còn bị khóa và người dùng bấm "Tải lại voucher" như luồng contract. Thêm test hook (backend trả `retryable: true`) và mở rộng test checkout cho cả `retryable` false/true; 303 test frontend, typecheck và eslint đạt.
>
> Retest sau build lại và restart `frontend-step4`: backend thật trả 409 `CLAIM_GATE_STALE` (revision gửi 2, campaign 3); UI hiện thông báo, **"Tải lại voucher", "Tải báo giá mới" và "Đặt hàng và thanh toán" đều bật**, không có nút "Tiếp tục kiểm tra voucher". "Tải lại voucher" gọi lại voucher-options 200; sau reload, nhận voucher với revision đúng thành công (giảm 12.000 ₫, tổng 68.001 ₫). Giới hạn: request stale tạo bằng hook XHR hạ revision trong trang (backend thật, response thật), không đổi revision phía server được vì campaign đã publish không sửa được. [Bằng chứng](./e2e-vouchers-evidence-2026-10-14/F09-03-retest.txt); trạng thái nút trước sửa ở dòng bên dưới.

Tái hiện bằng backend thật: tray giữ `expected_campaign_revision` cũ → bấm "Nhận và áp dụng" → 409 `CLAIM_GATE_STALE`. UI hiện "Chương trình vừa thay đổi. Vui lòng tải lại rồi thử nhận voucher." nhưng **"Tải lại voucher", "Tải báo giá mới" và "Đặt hàng và thanh toán" đều bị disabled** ([snapshot](./e2e-vouchers-evidence-2026-10-14/VCH07-real-stale-retry-stuck.txt)); nút kiểm tra tiếp dùng lại revision cũ nên vẫn 409. Chỉ reload trang mới thoát. Contract nói "refresh rồi retry" ([Promotion domain](../promotion/domain.md)), nên UI phải cho refresh được.

Nguyên nhân (đọc mã, chưa sửa): backend trả `retryable: true` cho `CLAIM_GATE_STALE`; [use-checkout-vouchers.ts:64](../../frontend/src/hooks/use-checkout-vouchers.ts) coi mọi lỗi `isRetryable` là `unresolved`, nên `busy` luôn true và khóa mọi nút ở [checkout-voucher-tray.tsx](../../frontend/src/components/checkout/checkout-voucher-tray.tsx); nút retry gọi lại `acquire.variables` với revision cũ. Cần tách lỗi từ chối xác định (stale) khỏi kết quả chưa rõ, và refetch tray để lấy revision mới. Test frontend hiện chưa có ca này.

## Giới hạn của lượt chạy

- VCH05: nhánh 202 chỉ qua proxy mô phỏng.
- VCH06: chưa chạy hai tab trình duyệt; mới API cho hai request đồng thời.
- VCH10: chưa chạy token hết hạn và token đã submit.
- VCH16: chưa chạy token A trên URL phiên B qua UI.
- VCH14: chỉ chạy refund pre-dispatch bằng UI; không chạy refund sau dispatch hay refund từng dòng (thuộc luồng Returns).
- Workspace có thay đổi chưa commit từ công việc khác (`PromotionClient.java`, `DiscoveryService.java`, `VoucherReadWarmup.java`…); kết quả mô tả hành vi tại thời điểm chạy, không tách riêng ảnh hưởng của các thay đổi đó.
- Dữ liệu QA còn lại: đơn 770014 (hủy) và 770015 (đã hoàn tiền); các campaign `QA VCH9 …` chưa dọn, trong đó campaign 52 bị PAUSE lúc retest F09-03 và không resume được; campaign 53 "QA F09-03 RETEST" còn ACTIVE; giỏ Buyer A còn 1 sản phẩm QA và voucher QA F09-03 CLAIM đang được áp dụng trong quote.
