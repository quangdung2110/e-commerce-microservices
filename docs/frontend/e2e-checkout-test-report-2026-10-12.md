# E2E checkout follow-up — 12/10/2026

Phạm vi theo [checklist](./e2e-test-checklist.md): các nhánh checkout chưa có bằng chứng đầy đủ. Lượt này chỉ kiểm thử và báo cáo, không sửa source, contract hay thiết kế backend.

## Môi trường và dữ liệu

- Frontend local tại http://localhost:3000, Gateway http://localhost:8088; kiểm thử bằng Codex IAB theo UI thật. Lượt Admin kết thúc trước khi chuyển phiên tuần tự sang Buyer.
- Buyer QA step11@technova.test, xác nhận qua menu tài khoản. Đây là owner của đơn 770009; đơn đó, review, return/refund và payment không được mở hoặc sửa.
- Baseline UI trước test: cart rỗng, sổ địa chỉ có một địa chỉ default. Địa chỉ default giữ nguyên. PDP Terra X1 128GB/Xanh hiển thị “Còn hàng”, 13.900.000 VND; thêm đúng một line qua PDP UI để thử Preview, rồi xoá line đó qua cart UI.
- Tạo một địa chỉ non-default có prefix QA-E2E-CHK-20261012 qua sổ địa chỉ UI. Địa chỉ default không đổi. Một QA address còn lại; chi tiết contact bị redact khỏi evidence. Cart cuối lượt rỗng.
- Không submit quote hợp lệ, không tạo đơn/hold/payment, không sửa stock/price/campaign, không gọi SQL mutation hoặc fake event.

Evidence: [baseline](./e2e-checkout-evidence-2026-10-12/buyer-baseline-redacted.txt), [empty cart](./e2e-checkout-evidence-2026-10-12/empty-cart-checkout-result.txt), [valid-cart Preview](./e2e-checkout-evidence-2026-10-12/valid-cart-preview-failures.txt), [final fixture state](./e2e-checkout-evidence-2026-10-12/final-fixture-state.txt), [request correlation](./e2e-checkout-evidence-2026-10-12/checkout-log-correlation.txt). Raw filtered correlation is also in [wave traces](./e2e-wave-evidence-2026-10-12/checkout-preview-traces.jsonl) and [dependency metrics](./e2e-wave-evidence-2026-10-12/checkout-dependency-metrics.txt).

## Kết quả theo đúng nhánh đã chạy

| Checklist | Nhánh | Kết quả |
|---|---|---|
| CHK02 | No-address precondition | **BLOCKED (not run).** Buyer baseline has one default address. Không xoá resource baseline để tạo trạng thái rỗng. |
| CHK02 | Thêm address và đổi address trong quote | **Blocked.** Đã tạo address QA non-default qua UI, nhưng valid-cart Preview không trả quote; checkout disable address radios trong lúc lỗi nên không đổi selection hoặc chứng minh quote mới dùng địa chỉ mới. |
| CHK03 | Cart rỗng | **Pass sau một retry.** Lần đầu Preview trả 503 CHECKOUT_UNAVAILABLE; lần retry trả 422 CART_EMPTY, UI hiện “Giỏ hàng đang trống.”, link “Sửa giỏ hàng”, và disabled “Đặt hàng và thanh toán”. Không có quote/order. |
| CHK03 | SKU thiếu/inactive/mismatch; address đã xoá/non-owner; không tồn | **BLOCKED (not run).** Các fixture/nhánh riêng không có sẵn; no-stock chưa được tạo. |
| CHK04 | Quantity vượt tồn / all-or-nothing | **Blocked.** Không thể Preview cart hợp lệ để kiểm tra plan toàn bộ line; không tăng quantity để giả lập một kết quả khi tồn chưa biết. |
| CHK08 | Replay same key/body, different body, lost response | **Blocked.** Chưa có Preview thành công để tạo hoặc replay intent. |
| CHK09 | Sửa cart sau Preview và submit quote cũ | **Blocked.** Không có quote hợp lệ. Không đổi cart sau Preview và không Submit stale quote. |
| CHK13 | Fresh tab/reload supersede old quote | **Blocked.** Không có quote hợp lệ để giữ lại và supersede. |
| VCH01 | Voucher tray/options | **BLOCKED (not run).** Không có Preview thành công để đánh giá options, eligibility hay estimate. |
| VCH16 | Ownership/cross-account isolation | **BLOCKED (not run).** Không có hai account/token session độc lập trong lượt này; không đọc tray/token A dưới B. |

Không kết luận toàn bộ CHK02–04, CHK08–09, CHK13 hoặc VCH01/VCH16 đã pass.

## Lỗi môi trường cản quote hợp lệ

Empty-cart request đầu tiên: POST /api/v1/checkout/preview trả 503 CHECKOUT_UNAVAILABLE, request 3a72bef6-6d71-4995-95b2-dbedca10c5e1, trace 2ac389220f6faa5ee556a86df0a7b218, 4.405 giây. Retry qua UI trả 422 CART_EMPTY, request 214c541a-3642-4b93-b59c-6eb2749f50de, trace 1335845addb9e0801727b3dbcc197fa4, 186 ms; cart snapshot là 200 trong 11,7 ms. Vì vậy empty-cart guard đã được quan sát sau khi dependency hồi phục.

Với cart hợp lệ, hai lần POST /api/v1/checkout/preview trả 503 CHECKOUT_UNAVAILABLE: request d4fd29ff-5151-431d-80a9-d1d3b8a081cf / trace fa82366c9499472bf17d8dd949f36659 (1.582 giây), rồi request 800c748c-a830-4e51-a8b8-d9c7a79ac2aa / trace 31236bb4d65032885dea9a7840aa6363 (1.213 giây). Lần đầu cart snapshot vẫn 200 trong 5 ms; lần hai cart snapshot 200 trong 47,2 ms và User address snapshot 200 trong 31 ms. Metrics của lượt ghi nhận hai Product timeout khoảng 1,012 giây, một User timeout khoảng 506 ms và một Cart timeout khoảng 592 ms; không có Inventory hoặc Order call. Vì vậy không có quote trả về để đánh giá các nhánh phụ thuộc quote. Chi tiết request và metrics trong evidence links phía trên; nguyên nhân dependency được root tiếp tục điều tra.

## Fixture cuối lượt

Cart UI xác nhận rỗng sau khi xoá line thử nghiệm. Địa chỉ default ban đầu vẫn default và nguyên trạng. Địa chỉ non-default QA-E2E-CHK-20261012 Alternate còn lại trong sổ địa chỉ. Dialog xoá của app nói “Thao tác này không hoàn tác được.”; chưa commit delete.

Browser Use policy trong tài liệu của công cụ `mcp__cua_repl` ghi: “Permanently delete data: Confirm before any deletion the user cannot reverse through the product’s normal recovery flow, including emptying Trash or purging an account.” Vì dialog đánh dấu thao tác xoá địa chỉ là không hoàn tác, tôi không commit thao tác đó. Theo chỉ dẫn handoff của root, giữ lại địa chỉ QA và không hỏi user thêm.
