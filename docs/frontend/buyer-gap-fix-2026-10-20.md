# Kết quả sửa 6 khoảng trống frontend Buyer — 20/10/2026

**Cập nhật E2E:** Đã chạy lại các luồng F01–F06 bằng trình duyệt với backend local thật và Stripe sandbox. Xem [báo cáo E2E và minh chứng](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/e2e-buyer-gap-test-report-2026-10-20.md), gồm các nhánh đạt, giới hạn dữ liệu và đơn QA `770085` còn đang hủy/manual review sau lỗi khóa Stripe mẫu.

Đã triển khai các mục **F01–F06** trong [báo cáo khảo sát](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-audit-2026-10-20.md). Thay đổi thực hiện trên working tree hiện có, giữ các chỉnh sửa chưa commit từ trước; không thay contract/backend hoặc dữ liệu tài khoản, đơn hàng thật.

## 1. Hành vi sau sửa và minh chứng

| Mục | Hành vi sau sửa | Mã nguồn chính | Kiểm chứng |
|---|---|---|---|
| F01 | Chi tiết đơn có **Tiếp tục thanh toán**, dẫn đến active attempt đang chờ và còn trong hạn. Không gọi API tạo attempt mới. Trang payment giữ các bước đọc mới/kiểm tra credential trước confirm. Nút ẩn khi đơn đã hủy/đã trả tiền, thiếu active attempt, quá hạn hoặc đang xử lý lệnh. | [order-detail-content.tsx](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/orders/order-detail-content.tsx:87) | Test có link attempt 3 và không gọi `retryPayment`; các nhánh đơn hủy/đã trả/quá hạn/thiếu attempt không có link. |
| F02 | Lịch sử đơn có **90 ngày gần nhất / Toàn bộ lịch sử / Khoảng thời gian**; bộ lọc nâng cao theo nhiều trạng thái đơn, thanh toán và số tiền. URL, query key, API params giữ đủ filter; đổi filter về trang đầu. Tham số không hợp lệ hiện lỗi và chặn truy vấn thay vì âm thầm bỏ điều kiện. | [buyer-order-filters.ts](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/lib/buyer-order-filters.ts:17), [orders-page-content.tsx](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/orders/orders-page-content.tsx:100), [use-orders.ts](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/hooks/use-orders.ts:35) | Test round-trip URL, số tiền 0, trạng thái lặp, ngày/số tiền sai, múi giờ Việt Nam, chuyển tab giữ filter, đổi khoảng thời gian bỏ cursor cũ. |
| F03 | Thay bộ mẫu 3 địa phương bằng snapshot danh mục ba cấp có **63 tỉnh, 696 huyện, 10.051 xã** từ nguồn được ghi nhận; có nhập mã ngoài danh mục và tự mở chế độ đó cho địa chỉ cũ không nhận diện được. Giữ nguyên mã đã lưu, kể cả mã số không thêm zero đầu. Form nhận tối đa **200/500 Unicode code points** như backend. | [address.ts](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/lib/constants/address.ts:20), [AddressForm.tsx](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/profile/AddressForm.tsx:46), [nguồn dữ liệu](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/content/README.md) | Test tạo địa chỉ ngoài 3 địa phương mẫu, giới hạn Unicode 200/500 và từ chối 201/501, sửa mã ngoài danh mục, giữ mã không thêm zero đầu, reset huyện/xã khi đổi tỉnh. |
| F04 | Thêm **Lưu voucher** riêng, không thay voucher đang áp hoặc tạo Preview mới. Có thể lưu public voucher còn cho lưu khi đơn dưới minimum/chưa khớp điều kiện. Khóa áp dụng vẫn giữ nguyên. Sau lưu đọc lại quyền sở hữu ví. | [checkout-voucher-tray.tsx](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/checkout/checkout-voucher-tray.tsx:58), [use-checkout-vouchers.ts](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/hooks/use-checkout-vouchers.ts:56) | Test lưu voucher `MIN_ORDER_NOT_MET`, API save được gọi, Preview vẫn chỉ gọi một lần, không submit/claim/áp voucher; không hiện lưu khi campaign ngừng, promotion disabled hoặc voucher hết hạn. |
| F05 | Hồ sơ trả/hoàn hiển thị đúng tập dòng được trả: tên, biến thể, ảnh nếu có, số lượng, giá hàng, giảm giá phân bổ và net hoàn từng dòng. Tổng/net lấy từ response backend; không tự tính lại chính sách giảm giá. | [refund-case-card.tsx](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/orders/refund-case-card.tsx:52) | Test scope chọn một dòng trong hai dòng của đơn: chỉ hiện hàng được trả, số lượng 2, share 20.000₫, net 180.000₫. |
| F06 | Chi tiết đơn có lý do hủy/trả và danh sách mốc đặt, thanh toán, hoàn thành, hủy, hoàn tất xử lý hoàn tiền. Chỉ hiện mốc backend cung cấp và sắp theo thời gian; lý do hủy hệ thống có nhãn tiếng Việt. | [order-history.tsx](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/orders/order-history.tsx:15) | Test `PAYMENT_TIMEOUT`, `DAMAGED`, timestamp hủy chính xác; không dựng mốc hoàn tiền khi response chưa có. |

F02 gửi `order_status` và `payment_status` bằng **query parameter lặp**, không dùng dấu ngoặc `[]`, để khớp OpenAPI `explode: true`. [API adapter](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/lib/api/order.ts:33).

“Toàn bộ lịch sử” gửi `created_from=1970-01-01T00:00:00.000Z` để bỏ cửa sổ mặc định 90 ngày. UI lưu ý định bằng `history=all` trên URL; đây là lựa chọn giao diện, không thêm tham số `history` vào API backend. Cách này bao phủ lịch sử đơn thương mại điện tử trên mốc thời gian Unix; không thay chính sách lưu/xóa dữ liệu backend.

## 2. Dữ liệu địa chỉ và ranh giới tương thích

Nguồn [Province Open API](https://provinces.open-api.vn/) phân biệt **v1 trước sắp xếp 07/2025** và **v2 sau sắp xếp**. Backend hiện yêu cầu ba trường `province_code`, `district_code`, `ward_code`, nên bản sửa dùng **danh mục ba cấp v1**, gắn rõ phiên bản ngay trên form. Không trình bày 63 tỉnh này là danh mục hành chính hiện hành.

- Snapshot lấy ngày 20/10/2026, chuẩn hóa code tỉnh/huyện/xã về 2/3/5 chữ số. Metadata, số lượng và hash response nguồn nằm ở [address-source.json](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-fix-evidence-2026-10-20/address-source.json).
- Danh mục lưu local trong bundle; form không gửi PII hay gọi nguồn ngoài khi khách nhập địa chỉ.
- Một số huyện đảo không có xã trong dữ liệu nguồn. Form hướng dẫn dùng nhập mã ngoài danh mục; không tự tạo mã xã giả.
- Địa chỉ không có trong danh mục vẫn có thể nhập/sửa các mã hợp lệ theo backend. Đây là đường tương thích, chưa phải trải nghiệm chọn tỉnh/xã hai cấp mới; chuyển toàn hệ thống sang mô hình đó cần đổi contract ba cấp.
- Mã số cũ có/không zero đầu được so sánh tương đương để tra nhãn, nhưng payload lưu vẫn giữ nguyên mã của người dùng. Không chuyển tự động giữa địa giới cũ và mới.

## 3. Kiểm thử đã chạy

| Kiểm tra | Kết quả | Bằng chứng |
|---|---|---|
| Nhóm kiểm thử mục tiêu đầu tiên: 6 file | **81/81 đạt** | [targeted-tests-initial.txt](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-fix-evidence-2026-10-20/targeted-tests-initial.txt) |
| Toàn bộ Vitest frontend: 52 file | **435/435 đạt** | [frontend-tests.txt](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-fix-evidence-2026-10-20/frontend-tests.txt) |
| Chạy lại 2 file component sau chỉnh ảnh refund/useWatch | **15/15 đạt** | [final-component-tests.txt](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-fix-evidence-2026-10-20/final-component-tests.txt) |
| TypeScript `tsc --noEmit` | **Đạt** | [typecheck.txt](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-fix-evidence-2026-10-20/typecheck.txt) |
| ESLint cho 18 file TS/TSX sửa/thêm | **Đạt, không warning** | [eslint.txt](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-fix-evidence-2026-10-20/eslint.txt) |
| Next.js production build | **Đạt** | [production-build.txt](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-fix-evidence-2026-10-20/production-build.txt) |

Các log TypeScript/lint rỗng là kết quả thành công không có diagnostic; exit code của lần chạy là 0. Production build cũng chạy TypeScript và tạo route thành công.

Regression tests chính:

- [buyer-gap-fixes.test.tsx](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/orders/__tests__/buyer-gap-fixes.test.tsx): F01/F02/F05/F06.
- [address-coverage.test.tsx](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/profile/__tests__/address-coverage.test.tsx): F03.
- [buyer-order-filters.test.ts](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/lib/__tests__/buyer-order-filters.test.ts): F02 validation/serialization/timezone.
- [checkout.test.tsx](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/checkout/__tests__/checkout.test.tsx): F04 qua component checkout thật, mock các API.
- [use-checkout-vouchers.test.tsx](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/hooks/__tests__/use-checkout-vouchers.test.tsx): F04 không gọi callback áp voucher khi chỉ lưu.

**Phạm vi kiểm chứng ở thời điểm sửa:** component/hook tests dùng API/Stripe giả lập; build/test unit không được coi là bằng chứng E2E. Lượt E2E tiếp theo đã được ghi riêng trong báo cáo liên kết ở đầu tài liệu, với backend thật và Stripe sandbox; chưa bao gồm capture/webhook thành công hoặc email delivery. Không thay các guard confirm payment, idempotency, Retry-After hay recovery đã có.

## 4. Tệp đối chiếu và cách chạy lại

[turn-only.patch](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-fix-evidence-2026-10-20/turn-only.patch) đối chiếu **10 file production đã tồn tại** với nội dung ở đầu lượt sửa, để tránh trộn các thay đổi chưa commit có sẵn vào phần báo cáo. Các file mới và kiểm thử được dẫn trực tiếp ở trên. [source-manifest.json](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/buyer-gap-fix-evidence-2026-10-20/source-manifest.json) ghi hash 20 file production/data/test liên quan sau sửa.

Từ thư mục `frontend/`, với dependency đã có:

```powershell
node node_modules/vitest/vitest.mjs run --no-color --maxWorkers=3
node node_modules/typescript/bin/tsc --noEmit --pretty false
node node_modules/next/dist/bin/next build
```

Giữ nguyên báo cáo/bộ minh chứng khảo sát ban đầu như lịch sử **trước sửa**. Không chạy lại các assertion xác nhận sự thiếu vắng trong `buyer-gap-audit-2026-10-20-evidence/reproduce.test.tsx` để đánh giá bản sửa: các assertion đó được thiết kế để tái hiện lỗi cũ. Dùng regression tests hiện tại.

Ví voucher độc lập và Chat (B01/B02) không thuộc 6 mục được yêu cầu sửa; chưa triển khai trong lượt này.
