# E2E frontend Buyer với backend thật — 20/10/2026

**Kết quả: 6 luồng chính F01–F06 đã được chạy qua trình duyệt và đạt trong phạm vi dữ liệu nêu dưới đây. Có một lỗi môi trường ban đầu và một đơn QA còn cần xử lý: `770085` đang `CANCELLING`, Payment yêu cầu manual review. Không kết luận toàn bộ hệ thống E2E sạch lỗi.**

Frontend production chạy tại `http://127.0.0.1:3000`, gọi gateway thật `http://127.0.0.1:8088`. Không mock API, không chèn response trình duyệt, không sửa trực tiếp database để tạo trạng thái đạt. Fixture được tạo bằng UI/API nghiệp vụ; SQL và Redis chỉ dùng đọc đối chứng. Stripe dùng sandbox thật (`livemode=false`), không nhập thẻ hoặc xác nhận thu tiền.

Các thao tác trình duyệt được thực hiện bằng Computer Use. [36/36 kiểm tra đối chiếu minh chứng](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/verification-summary.json) đạt. Đây là kiểm tra tính nhất quán của ảnh/DOM/API/DB đã lưu, **không phải 36 test E2E tự động độc lập**, và chạy lại script đó không thay thế một lượt trình duyệt mới.

## 1. Kết quả theo từng lỗi

### F01 — Tiếp tục lượt thanh toán hiện có: ĐẠT

1. Từ cart và checkout thật, tạo đơn QA `770086`, giá 100.001₫, không dùng voucher. Backend tạo active attempt 1 và transaction `TXN_01M5CJG85F5VADCQ9H7EV426Y2`.
2. Rời trang Stripe về chi tiết đơn. Nút **Tiếp tục thanh toán** dẫn đúng `/orders/770086/payment?attempt=1`.
3. Mở link; Order API trước/sau giữ nguyên active transaction, attempt và deadline. Bảng Payment trước/sau đều có **1 transaction, max attempt 1**. Không phát sinh attempt mới.
4. Sau khi hủy, chi tiết đơn không có link tiếp tục. Mở lại URL attempt cũ hiện **“Lượt thanh toán không còn sử dụng được”**, không có form confirm.
5. Kiểm tra bổ sung bằng đơn `770087`: mở lại từ chi tiết đơn, chờ hết thông báo kết nối Stripe; iframe hiển thị **Số thẻ**, nút **Thanh toán an toàn** enabled. Vẫn chỉ có attempt 1. Đơn này cũng đã hủy sau kiểm tra.

Minh chứng: [link trên chi tiết đơn](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F01-resume-link.png), [Order trước](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F01-order-before-resume.json), [Order sau](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F01-order-after-resume.json), [count trước](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F01-attempt-count-before.txt), [count sau](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F01-attempt-count-after.txt), [Stripe ready sau resume](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F01-resumed-ready-770087.png), [guard attempt đã hủy](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F01-cancelled-attempt-blocked.txt).

Ảnh `F01-resumed-payment.png` của lượt đầu được chụp khi Stripe còn đang kết nối; dùng ảnh **`F01-resumed-ready-770087.png`** để đánh giá trạng thái ready.

### F02 — Bộ lọc lịch sử đơn: ĐẠT trên dữ liệu hiện có

- Chọn **Toàn bộ lịch sử**: hiện 26 đơn QA có sẵn tại thời điểm kiểm tra, trước khi tạo các đơn thử mới.
- Nhập từ **00:00 14/10 đến 00:00 15/10/2026 giờ Việt Nam**, chọn hai trạng thái `CANCELLED`, `REFUNDED`, số tiền **0–60.000₫**. UI trả đúng `770062`, `770061`, `770060`, `770059`, trùng API thật. URL chuyển ngày sang `2026-10-13T17:00:00.000Z` / `2026-10-14T17:00:00.000Z`, giữ hai query `order_status` lặp và giá trị minimum 0.
- Thêm payment status `REFUNDED`: còn đúng `770061`, `770060`, trùng API thật.
- Chuyển tab **Trả hàng & hoàn tiền** vẫn giữ điều kiện đã chọn.
- Đảo ngày bắt đầu thành 16/10 trong khi ngày kết thúc 15/10: form báo **“Đến ngày phải sau hoặc bằng từ ngày.”**, không điều hướng sang URL mới. Danh sách đã tải trước đó vẫn hiện.

Minh chứng: [UI kết quả bốn đơn](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F02-filters-result.png), [API bốn đơn](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F02-filter-api.json), [URL + hai đơn khi lọc payment](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F02-payment-filter-url.json), [API payment filter](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F02-payment-filter-api.json), [giữ filter khi chuyển tab](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F02-tab-retains-filters.txt), [validation ngày sai](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F02-invalid-date.txt).

**Chưa kiểm chứng bằng bản ghi thực tế:** đơn quá 90 ngày và chuyển trang khi có đủ số lượng cho trang tiếp theo. Toàn DB có đơn cũ nhất ngày 27/09/2026, số đơn quá 90 ngày bằng 0 tại lượt đọc [order-age-coverage.txt](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/order-age-coverage.txt). Không backdate dữ liệu để giả lập bằng chứng.

### F03 — Địa chỉ và giới hạn ký tự: ĐẠT

- Chọn **An Giang → Long Xuyên → Mỹ Bình** trên form, lưu qua backend thật. API lưu đúng mã **89 / 883 / 30280**, địa chỉ không mặc định.
- Sửa fixture thành tên người nhận **200** và địa chỉ **500 Unicode code points**: lưu thành công, tải lại vẫn có dữ liệu; API xác nhận đúng độ dài.
- Nhập **201 / 501**: form hiện lỗi tối đa 200/500.
- Đổi fixture sang chế độ nhập mã ngoài danh mục, lưu mã QA `QA89 / QA883 / QA30280`; mở lại form tự giữ chế độ này và các mã đã lưu.
- Địa chỉ mặc định cũ `76c5cc16-7142-40a7-93d4-2a898313ac97` giữ nguyên.

Minh chứng: [ảnh địa chỉ An Giang đã lưu](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F03-address-created.png), [API sau tạo](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/addresses-after-create.json), [API biên 200/500](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F03-boundary-api.json), [form chặn quá biên](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F03-over-limit.txt), [mở lại mã ngoài danh mục](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F03-manual-codes-reopened.png), [API cuối](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F03-final-api.json).

Danh mục vẫn là **ba cấp trước 07/2025** như nhãn UI và báo cáo sửa; E2E này không xác nhận chuyển sang địa giới hai cấp mới.

### F04 — Lưu voucher chưa đủ điều kiện áp dụng: ĐẠT

Tạo campaign QA riêng `59`, voucher PUBLIC_SAVE `297` (`QA-BGAP-SAVE-114426`) qua Admin API. Minimum **600.001₫**, trong khi báo giá giỏ thật **100.001₫**.

- UI báo chưa đạt giá trị tối thiểu; **Lưu và áp dụng** disabled, **Lưu voucher** vẫn dùng được.
- Bấm **Lưu voucher**: UI báo thành công rồi chuyển thành **Đã có trong ví**. Database có wallet `SAVED`, chưa có `used_order_id`.
- Tổng tiền vẫn **100.001₫**, giảm giá **0₫**. Redis active reference (chỉ lưu SHA-256), số session, `created_at`, `updated_at`, `expires_at` và state `PREVIEWED` trước/sau hoàn toàn bằng nhau. Việc lưu này không thay phiên báo giá.
- Campaign QA đã chuyển `CANCELLED` sau kiểm tra để không xuất hiện trong lượt mua tiếp theo.

Minh chứng: [trước lưu](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F04-before-save.png), [sau lưu](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F04-after-save.png), [wallet DB](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F04-wallet-db.txt), [Redis trước](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F04-checkout-before.json), [Redis sau](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F04-checkout-after.json), [cleanup campaign](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F04-campaign-cleanup.json).

Lượt này kiểm tra khi chưa áp voucher nào; nhánh giữ nguyên một voucher khác đang được áp chưa chạy lại qua browser.

### F05 — Dòng hàng và tiền hoàn: ĐẠT trên hồ sơ thật hiện có

Mở đơn `770060`, hồ sơ `BUYER_RETURN_SELECTED_LINES`, `SUCCEEDED`, scope kho `COMPLETED`:

| Dòng Order | Số lượng | Đơn giá | Gross | Discount share | Net hoàn |
|---|---:|---:|---:|---:|---:|
| 70 | 2 | 20.000₫ | 40.000₫ | 0₫ | 40.000₫ |
| 71 | 2 | 10.000₫ | 20.000₫ | 0₫ | 20.000₫ |

UI hiện đúng tên snapshot **QA Inventory 15**, số lượng và các số tiền từ hồ sơ; tổng 60.000₫. Đây là đọc hồ sơ đã tồn tại, không tạo yêu cầu hoàn tiền mới.

Minh chứng: [ảnh chi tiết hồ sơ](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F05-F06-refund-detail.png), [refund API](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/refund-770060.json), [Order API để join dòng](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/order-770060.json).

Fixture này trả cả hai dòng, discount share bằng 0 và không có ảnh/variant snapshot. Các nhánh **chỉ trả một phần số dòng**, discount share khác 0 và ảnh/variant có dữ liệu chưa được kiểm chứng lại bằng browser với backend thật; regression tests trước đó có bao phủ một phần các nhánh này.

### F06 — Lý do và mốc xử lý: ĐẠT

- Đơn trả hàng `770060` hiện **Sản phẩm bị hư hỏng** (`DAMAGED`), các mốc đặt, thanh toán, hoàn thành và hoàn tiền theo timestamp backend.
- Hủy đơn QA `770086` qua UI: Order chuyển `CANCELLED`, reason `USER_CANCEL`, `cancelled_at=2026-10-20T11:53:48.634352Z`. UI hiện **Bạn đã yêu cầu hủy đơn**, mốc hủy **18:53 20/10/2026** giờ Việt Nam. Không dựng thêm mốc đã thanh toán/hoàn tiền.
- Đơn bổ sung `770087` cũng hủy hoàn tất, không còn link tiếp tục thanh toán.

Minh chứng: [UI đơn hủy](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F06-cancelled-order.png), [Order cuối](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F06-order-770086-final.json), [UI đơn bổ sung đã hủy](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F06-cancelled-770087.txt).

## 2. Lỗi môi trường và tồn đọng

**ENV-01 — Payment container dùng khóa Stripe mẫu.** Lần submit đầu tạo đơn `770085`, Payment trả `PROVIDER_REQUEST_REJECTED`. Dữ liệu provider ghi `AUTHENTICATIONEXCEPTION`, HTTP 401, thông báo khóa không hợp lệ đã được che. Đã recreate riêng Payment bằng cấu hình sandbox có sẵn trong `.env.local`:

```powershell
docker compose --env-file .env --env-file .env.local up -d --no-deps --no-build --force-recreate payment-service
```

Sau đó gọi Stripe đọc balance thành công, `livemode=false`; hai đơn sau khởi tạo PaymentIntent thật thành công. Không chỉnh nội dung file khóa, không đưa khóa/token/client secret vào minh chứng.

**Tồn đọng ENV-01: đơn `770085` chưa hủy xong.** UI đã gửi yêu cầu hủy, Order ghi `CANCELLING`, reason `USER_CANCEL`, chưa có `cancelled_at`. Transaction `TXN_01M5CJ7Y03455GCGGX41AVQ1XC` còn `INITIATING`, `requires_manual_review=true`; review case `PRC_01M5CJ8073WVBMMWDY2ZQ78AJT`, reason `PROVIDER_CREATE_REJECTED`, `OPEN`. Việc nạp lại khóa không tự làm sạch command bị từ chối trước đó. Đây là giới hạn recovery/backend quan sát được; cần xử lý qua quy trình Payment review/correction và kiểm tra compensation. Không sửa DB để ép thành công hoặc xác nhận giả rằng provider không tạo giao dịch.

Minh chứng: [provider error đã che](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/provider-initial-error.txt), [ảnh đang hủy](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F01-provider-blocked-cancelling.png), [Order cuối của đơn lỗi](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F06-order-770085-final.json), [review case](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/provider-review-case.txt), [Payment cuối](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/payment-final-db.txt).

Tài khoản QA thứ hai có SKU robot đã hết hàng: preview thật từ chối đúng. Đã tạm thay bằng SKU QA đủ tồn kho, sau đó khôi phục SKU/số lượng giỏ ban đầu. Không tăng tồn kho của sản phẩm để vượt qua kiểm tra.

## 3. Môi trường, dữ liệu còn lại và giới hạn

- Đã khởi động các container sẵn có, giữ volume. PDP BFF/Checkout cần khởi động lại sau khi dependency healthy. Frontend build lại với `API_UPSTREAM=http://127.0.0.1:8088`, chạy standalone bản vừa build; [build log](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-fix-evidence-2026-10-20/e2e-production-build.txt). Không sửa source ứng dụng trong lượt E2E; hash 20 file khớp manifest bản sửa.
- [Environment](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/environment.json) ghi build ID, image IDs, startup/health. [Sáu CDC connector](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/connectors.json) đều RUNNING, mỗi connector có một task RUNNING. Backend và frontend được để chạy để có thể kiểm tra tiếp.
- Tài khoản thử: `qa-cart-20261013@technova.test` và `step11@technova.test`. Giỏ tài khoản đầu không đổi; giỏ tài khoản thứ hai đã khôi phục SKU/số lượng [trước](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/buyer2-cart-before.json) / [sau](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/buyer2-cart-restored.json). Timestamp của thao tác cart có thể thay đổi do khôi phục.
- Còn địa chỉ QA mới `84d71a4a-610b-4c5d-854b-3c8e93bc8d6c`, tên **QA BGAP 20261020**, không mặc định; mã QA ngoài danh mục chỉ phục vụ test. Các địa chỉ cũ giữ nguyên.
- Campaign QA `59` đã CANCELLED; wallet voucher `297` là dữ liệu lịch sử test còn trong DB.
- Đơn `770086`, `770087` đã CANCELLED. Stripe xác nhận cả hai `canceled`, `amount_received=0`, `latest_charge=null`: [đơn thứ nhất](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F01-F06-stripe-final.json), [đơn bổ sung](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/F01-ready-stripe-final.json). Đơn `770085` còn tồn đọng như mục 2.
- Không chạy full capture/webhook/payment-success/refund-new/email-delivery trong lượt này. Phạm vi F01 là resume existing attempt và terminal guard; F05 dùng hồ sơ refund thật đã có. Chưa coi các nhánh thiếu dữ liệu ở F02/F04/F05 là E2E đã đạt.

## 4. Đọc và kiểm tra lại minh chứng

Toàn bộ ảnh, DOM, API/SQL/Redis đối chứng nằm trong [thư mục minh chứng](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20). [manifest.json](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-evidence-2026-10-20/manifest.json) ghi SHA-256 các tệp.

Kiểm tra lại tính nhất quán của dữ liệu đã lưu:

```powershell
python docs/frontend/e2e-buyer-gap-evidence-2026-10-20/verify-evidence.py
```

Để chạy E2E mới, cần đăng nhập QA, dùng fixture PUBLIC_SAVE còn hiệu lực, lặp các bước UI tại mục 1 và đọc lại API/DB ở thời điểm đó. Campaign của lượt này đã hủy và các attempt đã terminal, nên không tái sử dụng chúng như fixture pending/active mới.
