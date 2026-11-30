# E2E luồng 15 — Admin kho, 14/10/2026

> Cập nhật 15/10: F15-02/03/04 đã sửa trong source, 12 regression mới/362 test toàn frontend và production build đạt. Chưa deploy/retest browser vì bộ duyệt tự động chặn bước thay artifact local; INV10/INV11 hiện **Đạt một phần**. Các kết quả bên dưới giữ nguyên lịch sử 14/10. Xem [báo cáo sửa và giới hạn](./e2e-inventory-fix-report-2026-10-15.md).

Chạy khoảng **23:19–23:50, giờ Việt Nam**, trên Frontend `:3000` → Gateway `:8088` → Inventory/Checkout/Order/Product/Search/Payment thật. Phạm vi **INV01–INV16**, bao gồm retest INV16 trước đây chỉ đạt một phần. **14 mục đạt nhánh nghiệp vụ đã nêu, INV10 và INV11 có lỗi chưa sửa.** Có năm vấn đề cần theo dõi: một sự cố môi trường đã phục hồi, một lỗi recovery P2, hai lỗi UI P3 và Product timeout P1 đã có từ các lượt trước. Không phát hiện double movement hoặc bucket âm trong lượt runtime.

“Đạt” dưới đây có nghĩa nhánh chính đã qua UI và được đối chiếu runtime; các biến thể concurrency/guard/hạ tầng ghi rõ khi chạy qua API bổ sung. Không coi component test hay HTTP supplementary là bằng chứng browser fault injection. Không sửa code ứng dụng, không sửa SQL để tạo expected state. SQL chỉ đọc đối chiếu; fault contention sử dụng `SELECT … FOR UPDATE` trong transaction rồi `ROLLBACK`.

## Kết quả từng mục

| ID | Kết quả | Thao tác và bằng chứng |
|---|---|---|
| INV01 | **Đạt** | Tạo A qua browser, B qua API; UUID do Inventory sinh, name/address/priority/active persist; sửa A qua UI lên revision 3. Audit lưu actor USER, ADMIN, user/session, reason/evidence và command/correlation. Missing PATCH → 404 NOT_FOUND; invalid create body → 400 INVALID_REQUEST. |
| INV02 | **Đạt, kèm F15-03 P3** | Hai command Admin cùng expected_revision=1: một 200, một 409 WAREHOUSE_CONFLICT; GET chỉ giữ tên thắng, revision 2. Browser đang giữ revision 1 cũng bị chặn; reload rồi intent mới lưu revision 3 thành công. Hai intent API dùng cùng account Admin với hai command, không phải hai account độc lập. |
| INV03 | **Đạt** | Advisory allocation kiểm tie priority=0 → A có UUID nhỏ hơn; đổi A priority=10 → B. OUTAGE/inactive A → chỉ chọn B; Buyer preview mới 200. **Browser submit 770062 khi A inactive → line 73 quantity 3 RESERVED toàn bộ ở B**; activate lại A không đổi allocation đang có. 770059 giữ ở A cũng không đổi khi A OUTAGE. |
| INV04 | **Đạt** | Ban đầu SKU S1 có 3 ở A + 3 ở B, quantity 4 → internal 200 REJECT_ALL/NO_ELIGIBLE_WAREHOUSE, Checkout 422 INSUFFICIENT_STOCK. Browser retest ở trạng thái A=1, B=3, quantity 4 cũng chặn và disable submit. S1 quantity 2 + S2 quantity 2 → Order 770060 hai line tại A/B, không split line. |
| INV05 | **Đạt; dependency có F15-01/F15-05** | Receipt A qua UI +3 on_hand/+3 available, movement bất biến và command ACCEPTED có read lại; identity/source/evidence persist. SKU QA mới nhập trước activate vẫn được Search/PDP hiển thị Còn hàng sau phục hồi BFF. BFF outage và timeout được ghi riêng, không che bằng kết quả retest. |
| INV06 | **Đạt** | Receipt UI command `11372ddf…1d2c`: cùng key/body → 200 replayed=true, cùng movement; key cũ quantity khác → 409 IDEMPOTENCY_KEY_REUSED; key mới trùng receipt/line → 409 OPERATION_IDENTITY_CONFLICT. Stock vẫn 3, revision không tăng do duplicate. Các biến thể chạy qua API thật. |
| INV07 | **Đạt, kèm F15-03 P3** | Positive/negative ±2 qua API, positive +1 qua UI; missing evidence/reason → 400. DECREASE vượt available → 409 INSUFFICIENT_SELLABLE_STOCK. UI khi A có available=1/quarantine=2, giảm 2 → thông báo không đủ tồn bán được, không lấy quarantine. Sau sửa intent COUNT_GAIN, UI ghi nhận thành công. |
| INV08 | **Đạt** | 770059 RESERVED quantity 2: adjustment không lấy được reserved; Buyer cancel → RELEASED/BUYER_CANCELLED, adjustment mới đạt. 770060 qua Stripe Sandbox → COMMITTED tại hai kho; giảm quá available bị chặn. Dispatch line 70 tạo PARTIALLY_DISPATCHED; Admin refund được nhận 202 nhưng operation cuối **REJECTED/ADMIN_REFUND_REQUIRES_ALL_UNDISPATCHED**, không release line 71 hay gọi refund thành công. 770061 chưa dispatch được refund SUCCEEDED, committed về sellable rồi adjustment đạt. UI stock xác nhận 3=1+0+2+0 trước dispatch. |
| INV09 | **Đạt** | Receipt reversal partial 1+1+1 (sequence 1 qua UI, 2/3 qua API); sequence gap, cumulative vượt 3, reversal của reversal đều 409 MOVEMENT_NOT_REVERSIBLE. Reversal decrease thêm lại sellable; original movement vẫn +3, không bị overwrite. Fixture mới: drain available rồi đảo receipt → 409 INSUFFICIENT_SELLABLE_STOCK; restore theo reversal hợp lệ và cleanup về tồn ban đầu. |
| INV10 | **Có lỗi F15-04 P3** | Warehouse/stock/movement/command missing: API 404, bốn màn UI hiện lỗi riêng, không hiện empty. limit=0/cursor giả → 400. API hai trang limit=2 không trùng ID. UI movement A qua Trang 1/2 (25 dòng/trang), đổi warehouse B reset Trang 1 và bỏ toàn bộ row A. Đọc command REJECTED thiếu error_code/http_status trên UI và badge dùng màu success. |
| INV11 | **Có lỗi F15-02 P2** | Primary PostgreSQL pause khoảng 11 giây: query/mutation → 503 INVENTORY_UNAVAILABLE, recovery query 404 rồi same-key/body replay 200, lặp lại không thêm movement. Lock row 12 giây → 503 INVENTORY_BUSY; rollback lock rồi replay đạt. Instance QA cùng image, workers=false, write-freeze=true: read 200/write 503. Instance QA threshold=0 với **1 event chưa sequenced thật** → 503 backpressure; khôi phục rồi replay đúng key đạt. Discard response body sau commit → GET command ACCEPTED và replay cùng movement; audit count=1. **Component reproduction**: retry không sửa form giữ key; sửa evidence sau Axios ERR_NETWORK làm mất command cũ ở receipt/adjustment, 2 test thất bại. Chưa fault mất response sau commit bằng browser transport thật. |
| INV12 | **Đạt** | A OUTAGE/B NORMAL còn sellable → allocation vẫn đạt ở B; cả hai OUTAGE → REJECT_ALL/Checkout 422/global false. Drain sellable bằng adjustment thật: A S1 on_hand=2/quarantine=2, B S2 cũng 2/2, không còn available; cả SKU global=false, Search in_stock không có Product, PDP hai SKU OUT_OF_STOCK, UI Tạm hết hàng. Browser order 770062 giữ hết 3 tại B khi A inactive: B available=0/reserved=3/global S1=false. Hủy/reversal các fixture sau test. |
| INV13 | **Đạt; dependency có F15-01/F15-05** | Product QA DRAFT, nhập 3 S1 ở mỗi kho trước activate; receipt 200. Activate catalog_revision 2 sau receipt; readiness nhận revision 2 lúc 23:26:01, availability current=true sau đó. Không nhập thêm để kích hoạt publish. Search UI hiện một Product Còn hàng và PDP Còn hàng. BFF ban đầu chết; sau start retest đạt, Product timeout vẫn tái hiện riêng. |
| INV14 | **Đạt** | Retest fixture 770009 đã CLOSED: HOLD UI không đổi 1 quarantine và residual 1; DISPOSE UI có proof departure giảm on_hand/quarantine 1→0, queue empty. Supplier return API cũng giảm đúng, sau reversal giữ lại quarantine. Missing proof →400, vượt residual/sai receiving warehouse →409. Fixture mới 770060 được return-receive rồi final FAIL 2 ở A qua UI, FAIL 2 ở B qua API; bucket vẫn quarantine, scope refund/closure đi qua workflow thật. |
| INV15 | **Đạt** | DISPOSE reversal UI với return proof → quarantine 0→1, sellable=0. Sai sequence/cumulative vượt, HOLD reversal →409; sequence=0/missing proof →400; line không tồn tại →404. Supplier-return reversal đạt. Fixture disposition 2 đơn vị: partial reversal sequence 1 và 2 mỗi lần 1, sequence 3 vượt cumulative bị chặn; quarantine phục hồi 2, không sellable. |
| INV16 | **Đạt — đã retest mục một phần** | Scope cũ `01a12fe8…b14f` CLOSED revision 4 vẫn còn FAIL residual 1. HOLD rồi DISPOSE qua UI đạt; scope vẫn CLOSED revision 4, received/failed giữ nguyên. Queue residual hết sau outbound và trở lại sau reversal. Fixture mới 770060 cũng CLOSED revision 6/REFUNDED, còn hai FAIL line quantity 2; closure không bỏ nghĩa vụ disposition. |

Bằng chứng chính: [runtime JSONL](./e2e-inventory-evidence-2026-10-14/runtime.jsonl), [audit/ledger](./e2e-inventory-evidence-2026-10-14/audit.jsonl), [request index](./e2e-inventory-evidence-2026-10-14/request-index.json), [validation summary](./e2e-inventory-evidence-2026-10-14/validation-summary.json). Runtime có cả expected 400/409/503, các lần đang chờ hội tụ và lỗi helper; đọc kết quả cuối theo label `retest`/`confirmed`/`final`, không tính mọi response lỗi là bug.

## Lỗi và vấn đề đầy đủ

Đối chiếu trách nhiệm ngày **15/10/2026** với code và bằng chứng của lượt test 14/10 (không chạy lại E2E, chưa sửa ứng dụng):

| Lỗi | Thuộc lớp nào | Kết luận nguyên nhân và phạm vi sửa |
|---|---|---|
| F15-01 | **Backend BFF + cấu hình vận hành/Gateway** | BFF thoát vì warm-up không kết nối được Product, không có tự restart. Gateway mất route trả 404; frontend nhận 404 rồi chuyển sang not-found. Cần xử lý startup/recovery và phân biệt service unavailable với resource missing ở Gateway. Frontend có thể bổ sung phân biệt 404 hợp lệ với lỗi định tuyến; không phải nguyên nhân khiến BFF chết. |
| F15-02 | **Frontend — đã xác nhận** | Form gọi startNewIntent khi chỉnh field sau mọi isError, xóa command đang cần recovery. useCommand giữ key khi Axios network error; form bên ngoài lại reset. Backend Inventory query/replay/dedupe đã chạy đúng. Sửa hai form và quản lý frozen intent ở frontend. |
| F15-03 | **Frontend — đã xác nhận** | Dùng isError để gán nhãn retry cho cả 409 không retryable; thiếu hành động tải revision mới. Backend trả WAREHOUSE_CONFLICT/INSUFFICIENT_SELLABLE_STOCK đúng contract. |
| F15-04 | **Frontend — đã xác nhận** | Backend đã trả result, http_status và error_code đầy đủ; CommandDetail bỏ qua hai field lỗi, cố định badge success. Sửa render/mapping thông điệp ở frontend. |
| F15-05 | **Backend/dependency — xác nhận lớp lỗi, chưa chốt nguyên nhân sâu** | BFF gọi Product vượt budget 400 ms (log 423/430 ms); Cart cũng trả PRODUCT_UNAVAILABLE. Frontend hiển thị lỗi backend. Cần điều tra Product latency, BFF/client budget và kết nối/tài nguyên runtime; bằng chứng hiện có chưa phân biệt được chậm do xử lý Product, connection pool, mạng hay tranh chấp tài nguyên. Không đủ cơ sở kết luận chỉ tăng timeout là sửa xong. |

Trong phạm vi đã kiểm thử, **chưa phát hiện lỗi logic backend Inventory** về bucket, movement, revision guard, idempotency hay disposition; kết luận này không chứng nhận toàn bộ backend không còn lỗi.

### F15-01 — P1 môi trường: BFF chết, PDP diễn đạt thành không tìm thấy

- **Tái hiện thực tế:** mở `/products/qa-inventory15-20261014` sau activate. Product GET đang ACTIVE và Search có document, nhưng Gateway `/api/v1/storefront/products/…` trả 404 text/plain, không có route được chọn; UI “Không tìm thấy trang này”.
- **Mong đợi:** Product tồn tại phải có PDP; dependency/service không sẵn sàng phải có thông báo gián đoạn có thể phục hồi, không khẳng định Product không tồn tại.
- **Nguyên nhân có bằng chứng:** BFF `Exited(1)` từ 22:08:32 trước lượt test; log warm-up `Outbound client warm-up failed; refusing startup traffic`, caused by connection refused tới `product-service:8081`. Container restart policy là `no`. Đây là sự cố startup cũ, không do receipt.
- **Đã xử lý môi trường:** `docker start product-detail-bff`, readiness healthy; reload PDP hiển thị Còn hàng. Không đổi restart policy, code, budget hay deploy image.
- **Trạng thái:** service đã phục hồi; vấn đề startup/dependency và mapping Gateway 404 chưa sửa nguyên nhân. [Trước phục hồi](./e2e-inventory-evidence-2026-10-14/INV13-pdp-after-activation.png), [sau phục hồi](./e2e-inventory-evidence-2026-10-14/INV13-pdp-recovered.png), [log](./e2e-inventory-evidence-2026-10-14/bff-runtime.log).

### F15-02 — P2: sửa form sau kết quả chưa rõ làm mất command cần recovery

- **Ảnh hưởng:** `/admin/inventory/receipts/new` và `/admin/inventory/adjustments/new`.
- **Bước tái hiện đã xác nhận bằng component test:** điền một intent hợp lệ → API client trả `AxiosError(ERR_NETWORK)` mô phỏng mất response sau commit → form hiện “Thử lại đúng lệnh” → sửa **chỉ evidence_reference** → bấm nút đó.
- **Thực tế:** body được build lại với evidence mới, **Idempotency-Key mới**. Receipt key `6b5d40d1…e252` → `a62d3306…1248`; adjustment key `ddb074ba…e106` → `d11418e5…0972`. Nút vẫn nói phát lại đúng lệnh, nhưng đó là intent khác. Không sửa form thì hai control test giữ key và body đúng.
- **Mong đợi:** khi outcome chưa rõ, giữ command/body/correlation ban đầu; query/replay trước khi cho thay đổi intent. Nếu cho tạo intent mới sau reconciliation, UI cần nói rõ.
- **Điểm code:** `StockReceiptForm.edited()` dòng 36–40 và `StockAdjustmentForm.edited()` dòng 46–50 gọi `startNewIntent()` cho mọi `isError`, không phân biệt retryable/unknown với durable rejection. `useCommand` giữ key cho Axios network error nhưng form xóa nó khi chỉnh field.
- **Rủi ro đã chứng minh:** mất khả năng recovery theo command cũ; cùng business identity sẽ trả OPERATION_IDENTITY_CONFLICT dù intent trước có thể đã thành công. **Chưa quan sát double stock**; nếu thay cả business identity thì guard dedupe theo identity cũ không còn áp dụng, đó là rủi ro cần sửa, không phải bằng chứng double effect hiện tại.
- **Trạng thái:** chưa sửa. [Source reproduction](./e2e-inventory-evidence-2026-10-14/inventory-recovery-repro.test.tsx), [4 test: 2 control pass/2 reproduction fail](./e2e-inventory-evidence-2026-10-14/recovery-reproductions.json), [receipt calls](./e2e-inventory-evidence-2026-10-14/recovery-receipt-edited.json), [adjustment calls](./e2e-inventory-evidence-2026-10-14/recovery-adjustment-edited.json). Đây là component transport mock, không giả là browser E2E lost-response.

### F15-03 — P3: hướng dẫn retry không khớp durable rejection/intent mới

- **Tái hiện browser:** mở detail kho revision 1 → Admin khác cập nhật revision 2 → lưu trang cũ. Banner yêu cầu tải lại vì WAREHOUSE_CONFLICT nhưng chỉ có nút **“Thử lại đúng lệnh”**, không có nút tải revision mới. Reload trình duyệt rồi sửa/lưu mới đạt.
- **Tái hiện thứ hai:** adjustment vượt available nhận 409 → sửa reason/quantity/evidence thành intent hợp lệ. Nút vẫn “Thử lại đúng lệnh”; request thực tế là command mới và thành công. Same-key durable 409 dù phát lại cũng không tự thành công.
- **Mong đợi:** terminal 409 cho tải resource mới/sửa intent; chỉ dùng nhãn retry đúng lệnh cho unknown/retryable và frozen request. Điều này độc lập với lỗi lost update: backend revision guard vẫn đúng.
- **Điểm code:** các form dùng `retry={mutation.isError}` và `SubmitButton` tại [inventory-shared.tsx](../../frontend/src/components/admin/inventory/inventory-shared.tsx), không kiểm `isRetryable` trước chọn nhãn.
- **Trạng thái:** chưa sửa. [Adjustment bị chặn](./e2e-inventory-evidence-2026-10-14/INV07-ui-protected-quarantine.png); warehouse revision/race có label INV02 trong runtime.

### F15-04 — P3: command REJECTED có màu thành công, không hiển thị nguyên nhân

- **Tái hiện:** mở `/admin/inventory/commands/458e9a82-f4da-48d4-bf10-a263f750e93a` (negative adjustment vượt available).
- **Backend:** GET command 200 trả `result=REJECTED`, `http_status=409`, `error_code=INSUFFICIENT_SELLABLE_STOCK`.
- **UI:** badge REJECTED màu success; chỉ hiện REJECTED, operation và thời gian; không có mã lỗi hay diễn giải thiếu tồn. Người vận hành dùng màn recovery không biết vì sao lệnh bị từ chối.
- **Mong đợi:** badge theo result; hiển thị error_code và thông điệp Việt tương ứng cho rejected outcome, phân biệt kết quả nghiệp vụ với HTTP 200 của read endpoint.
- **Điểm code:** [command-detail.tsx](../../frontend/src/components/admin/inventory/command-detail.tsx) dòng 29 cố định `variant="success"`; dòng 31–37 bỏ `error_code/http_status`.
- **Trạng thái:** chưa sửa. [Screenshot](./e2e-inventory-evidence-2026-10-14/INV10-rejected-command.png), label `F15-command-rejected-detail` trong runtime. Vì vậy INV10 không được chốt pass toàn bộ.

### F15-05 — P1 dependency đã biết: Product timeout tiếp tục gián đoạn PDP/Cart

- Sau BFF healthy, lần GET PDP lúc **23:35:16** trả `503 PRODUCT_DETAIL_UNAVAILABLE`; log Product timeout **423 ms / budget 400 ms**, request/trace `3397e12c7114dddbe3a2e6dad332c7dc`. Các lần sau có PDP 200 và OUT_OF_STOCK đúng.
- PDP lúc **23:43:08** cũng 503; add Cart lúc 23:43 và restore Cart lúc 23:46–47 trả `503 PRODUCT_UNAVAILABLE`. Retry cùng Cart key/body sau đó đạt 201; giỏ cuối khớp baseline.
- **Mong đợi:** đọc Product không gián đoạn ở tải local này; receipt đúng không làm Buyer mất khả năng xem/mua. **Thực tế:** transient dependency failure, không phải Inventory trả sai tồn hoặc làm negative bucket.
- **Trạng thái:** vẫn mở, liên quan Product latency/F17-08 đã ghi trong checklist; không thay budget hoặc sửa Product trong lượt này. [Runtime lỗi](./e2e-inventory-evidence-2026-10-14/errors-runtime.json), [BFF log](./e2e-inventory-evidence-2026-10-14/bff-runtime.log). Cũng có Review optional timeout 305/300 ms lúc 23:28:33, PDP degrade review nhưng còn stock; không chốt root cause sâu chỉ từ triệu chứng.
- Khay voucher trên một preview UI từng báo chưa tải được, vẫn đặt không voucher được; reload preview sau có voucher. Đây là điểm dependency ngoài phạm vi kho, không tính thành lỗi allocation mới.

## Verification và giới hạn

- **38/38 backend:** 7 domain + 31 integration, Testcontainers PostgreSQL, 0 failure/error/skip; Maven BUILD SUCCESS. [Log](./e2e-inventory-evidence-2026-10-14/backend-tests.log).
- **24/24 frontend regression** Inventory logic/payload/API/list. [JSON](./e2e-inventory-evidence-2026-10-14/frontend-tests.json).
- **4 recovery component scenarios:** 2 control pass, 2 fail xác nhận F15-02. Không cộng vào số dòng E2E đạt.
- Scan tất cả stock_position: **0 bucket sai/âm**. Sáu position QA ở A/B: mỗi tổng movement delta bằng đúng bucket hiện tại; **0 ledger mismatch**. Outbox chưa sequenced về **0** sau phục hồi.
- Infrastructure faults chủ yếu qua API; manual freeze/backpressure chạy instance tạm **cùng image/cùng DB**, workers disabled, không thay config của Inventory chính. Backpressure dùng threshold 0 để có thể chạm guard với một fact thật, không chứng nhận load/capacity ở ngưỡng production 100000.
- Response loss runtime được mô phỏng bằng bỏ body sau server commit; chưa đo browser socket disconnect, crash browser hoặc hai thiết bị. Concurrency kho dùng hai intent cùng Admin, không chứng nhận phân quyền của hai Admin độc lập.
- Không thực hiện physical disposal/return ngoài đời. Các chứng từ `LOCAL-QA-*` biểu diễn thao tác vật lý của fixture trong môi trường test; kiểm được validation, guard và bucket transition.

## Dữ liệu và hoàn tác

- Kho A `01a13b36-c904-728f-b3d6-97447bf1a960`; B `01a13b37-1637-7dce-8c0a-33f148cb9721`. Cuối lượt cả hai **NORMAL/inactive**, không nhận allocation mới.
- Product `01a13b3b-d0ef-7aa3-92ca-ff69d492ebab`, slug `qa-inventory15-20261014`; S1 `01a13b3b-d127-73f1-9ad6-ff1755de8460`, S2 `01a13b3e-16be-7715-8c9b-d1cfdd5fc21b`. Product được **HIDDEN** sau khi chụp bằng chứng để không xuất hiện trên storefront.
- Đơn 770059 và 770062 đã hủy/release. 770061 REFUNDED, committed released hợp lệ. 770060 đã dispatch/deliver/return/FAIL/refund; scope CLOSED revision 6, còn A S1 quarantine 2 và B S2 quarantine 2. Không chỉnh terminal state bằng SQL.
- Fixture cũ 770009: scope CLOSED revision 4 vẫn giữ; disposition/reversal append-only đã ghi, cuối cùng **quarantine 1** như baseline, không trở thành sellable.
- Primary DB đã unpause; row/lease locks rollback; instance `qa-inventory-freeze`/`qa-inventory-backpressure` đã xóa; Inventory/Product/BFF/Postgres healthy. BFF giữ running để ứng dụng hoạt động. Giỏ Buyer QA khớp SKU/quantity baseline.
- Fixture và immutable audit/movement được giữ để truy vết, không xóa SQL. Temporary reproduction source đã dời ra khỏi `frontend/src`, chỉ giữ trong evidence. Không sửa/commit/push code ứng dụng.
- Lỗi công cụ đã tách: token API hết hạn và closure helper giữ token cũ tạo 401; sửa helper rồi replay nguyên key/body đạt. Lượt backpressure đầu backlog=0 nên command 200 **không phải lỗi guard**; lượt thứ hai backlog=1 mới là bằng chứng. Prototype reproduction đầu dùng Error thường thay vì AxiosError và một lần cwd sai; kết quả cuối dùng Axios ERR_NETWORK, đúng cwd và control pass. Query ledger đầu dùng sai tên cột, đã chạy lại `delta_available` đúng. Không dùng các lỗi thử nghiệm này làm bug sản phẩm.
