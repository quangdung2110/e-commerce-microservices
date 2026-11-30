# Bật PDP Inventory và kiểm thử lại — 11/10/2026

Theo yêu cầu tiếp nối của người dùng, đã bật Inventory enrichment cho PDP local và chạy lại trên trình duyệt thật với backend thật. Báo cáo này cập nhật trạng thái cấu hình so với lần [test Search trước](./e2e-search-test-report-2026-10-11.md).

## Cấu hình đã áp dụng

Trong `docker-compose.yml`, service `product-detail-bff`:

```yaml
PDP_INVENTORY_ENABLED: "true"
PDP_INVENTORY_BASE_URL: http://inventory-service:8080
```

Recreate riêng BFF bằng `docker compose up -d --no-deps --no-build product-detail-bff`; dùng image có sẵn. Inventory nhận service identity `product-detail-bff` do BFF tự gắn, đúng allowlist hiện hành. Không đổi timeout 300ms, policy UNKNOWN hoặc cấu hình authorization.

Đã cập nhật comment Compose để phân biệt bật local phục vụ integration test và production rollout gate. Không thay đổi source Java/Next.js. BFF và Inventory cuối test đều **running/healthy**, `paused=false`; tích hợp được giữ **bật**.

## Kết quả UI và API

PDP được mở và giữ trong trình duyệt:

`http://localhost:3000/products/dien-thoai-terra-x1?sku=01a0f1ee-d33a-7648-b3dd-a5b0b176dd6e`

| Checklist | Thao tác/kết quả | Đánh giá |
|---|---|---|
| PDP01/PDP04 | Mở SKU 128GB/Xanh: đúng biến thể, giá 13.900.000 VND, UI **Còn hàng** | PASS; BFF trả `IN_STOCK`, khớp Inventory batch-read. |
| PDP01/PDP04 | Đổi sang 128GB/Đen: giá 12.990.000 VND, UI **Chưa xác định tình trạng hàng** và cảnh báo sẽ kiểm tra khi đặt hàng | PASS; SKU chưa có availability state nên Inventory trả `UNKNOWN`, không gán thành hết hàng. |
| PDP01 | Đổi Đen → Xanh | PASS; giá trở lại 13.900.000 VND và trạng thái Còn hàng. |
| PDP04 (anonymous) | IN_STOCK và UNKNOWN đều có link **Đăng nhập để thêm vào giỏ**, đúng SKU trong return URL | PASS boundary anonymous; chưa thực hiện mutation add-to-cart qua tài khoản Buyer trong lần này. |
| PDP05 | Pause ngắn container Inventory, reload PDP với SKU Xanh | PASS: catalog/giá vẫn hiển thị, SKU chuyển UNKNOWN, không tiếp tục ghi Còn hàng. |
| PDP05 | Unpause Inventory, reload PDP | PASS: SKU Xanh phục hồi **Còn hàng**; UNKNOWN do lỗi trước đó không giữ lại sau reload. |
| PDP04 — OUT_OF_STOCK | Môi trường hiện không có availability state `false` phù hợp để chạy nhánh trên PDP | CHƯA CHẠY; không đổi tồn kho thật hoặc seed trạng thái giả để đánh dấu PASS. |

Sau phục hồi, ba request Gateway liên tiếp đều `200`, cùng trả một SKU `IN_STOCK` và hai SKU `UNKNOWN`; thời gian đo tại client lần lượt 260/71/82ms. Đây là smoke check, không phải load test hoặc chứng nhận SLO. Cả ba response có `Cache-Control: no-store` vì vẫn có SKU UNKNOWN.

## Lỗi/degradation và nguyên nhân

### Timeout của request Inventory đầu tiên sau startup

Sau khi BFF healthy, request PDP đầu tiên vẫn trả mọi SKU UNKNOWN. Metrics trước kiểm tra trực tiếp ghi:

```text
pdp_dependency_calls_seconds_count{dependency="inventory",outcome="timeout"} 1
pdp_dependency_calls_seconds_max{dependency="inventory",outcome="timeout"} 0.305162402
pdp_sku_unknown_total{source="call_failed"} 3
```

Batch-read trực tiếp Inventory sau đó trả SKU Xanh `IN_STOCK` (revision 7), hai SKU còn lại UNKNOWN. Reload BFF đã trả trạng thái đúng, không cần tăng timeout.

**Nguyên nhân trực tiếp đã xác nhận:** lời gọi Inventory đầu tiên vượt timeout BFF 300ms; không phải thiếu base URL, sai identity hoặc SKU đã hết hàng. Thời điểm xảy ra ngay sau startup phù hợp với cold request, nhưng chưa có profiling để xác định phần latency nằm ở kết nối, khởi tạo client hay provider. UNKNOWN là fallback đúng theo PDP policy.

Fault test pause Inventory tạo thêm một timeout chủ động. Cuối test metrics có hai timeout tổng cộng (một startup, một fault injection); không được diễn giải cả hai là lỗi tự phát. Inventory đã unpause và healthy trở lại.

### UNKNOWN còn lại là dữ liệu thiếu theo từng SKU

Hai SKU `01a0eb4f-6b95-74ba-9280-1e4bdb2648f2` (128GB/Đen) và `01a0f1ee-d372-7aad-9acd-d85603ee4ff4` (256GB/Bạc) được chính Inventory trả `UNKNOWN`, revision/evaluated_at null. Bật cờ BFF không tự tạo availability state cho SKU chưa được kho project.

SKU Xanh có `evaluated_at=2026-10-11T09:41:02.928993Z`. Theo `AvailabilityReadService`, freshness guard xét **tuổi pending work**, không phải chỉ tuổi evaluated_at; không suy snapshot đã stale chỉ vì timestamp cũ.

### Search không tự được sửa bởi việc bật PDP

PDP đọc Inventory trực tiếp; Search cập nhật qua stock events/projection riêng. Thay đổi này không khắc phục topic stock/index availability còn thiếu trong báo cáo Search trước. Không đánh dấu các ca Search blocked trước đó thành PASS.

Trong khoảng BFF recreate/startup, trang mở đầu từng hiện not-found; sau readiness và reload trang đã hiện sản phẩm. Không ghi nhận lỗi 404 dai dẳng; chưa trace request lúc chuyển container để xác định lớp đã trả 404, nên không quy kết Product đã mất dữ liệu.

## Bằng chứng

- [Ảnh UI Còn hàng và biến thể Xanh](./e2e-pdp-inventory-evidence-2026-10-11/in-stock-visible.png)
- [DOM IN_STOCK](./e2e-pdp-inventory-evidence-2026-10-11/in-stock-dom.txt), [DOM UNKNOWN](./e2e-pdp-inventory-evidence-2026-10-11/unknown-dom.txt)
- [DOM khi Inventory timeout](./e2e-pdp-inventory-evidence-2026-10-11/inventory-timeout-dom.txt), [DOM sau phục hồi](./e2e-pdp-inventory-evidence-2026-10-11/recovered-dom.txt)
- [Response API sau phục hồi](./e2e-pdp-inventory-evidence-2026-10-11/api-after-recovery.json), [metrics cuối test](./e2e-pdp-inventory-evidence-2026-10-11/metrics-after-tests.txt)

`git diff --check` hoàn tất không có lỗi whitespace. Không chạy unit tests vì thay đổi chỉ là Compose/config; kiểm chứng bằng runtime và UI/API thật như trên.
