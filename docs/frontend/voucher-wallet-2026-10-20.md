# Ví voucher độc lập — B01 — 20/10/2026

**Đã triển khai cả API đọc ví và trang `/vouchers`, kiểm tra bằng backend local thật.** Người mua xem được voucher đã lưu/được cấp, chưa dùng, đã dùng và hết hạn mà không cần tạo checkout preview, giỏ hàng hoặc địa chỉ giao hàng.

## Thay đổi

- Thêm `GET /api/v1/me/promotion-vouchers`, mặc định 20/tối đa 100 dòng, keyset pagination theo wallet ID giảm dần; lọc `status=SAVED|USED|EXPIRED`. Owner lấy từ JWT qua Gateway, không cho chọn ví của người khác. Response `Cache-Control: no-store`.
- Response chứa ownership, mức giảm cố định/phần trăm/trần giảm, đơn tối thiểu, mô tả điều kiện, hạn dùng snapshot, số tiền đã giảm và đơn đã sử dụng. Không đưa raw rule AST, danh sách audience UUID hay budget quản trị vào response.
- Phân biệt `wallet.status` durable với `effective_status` tại thời điểm DB `as_of`: SAVED đã qua hạn được hiển thị/lọc EXPIRED; USED luôn giữ USED kể cả qua hạn. GET không ghi lazy expiry hoặc thay đổi quyền sở hữu, tránh can thiệp luồng payment/Confirm đang xử lý. Campaign kết thúc/hủy không được dùng làm điều kiện loại lịch sử ví.
- Thêm index qua migration `V3__wallet_history_read_index.sql`: `(user_id, id DESC)`.
- Trang `/vouchers` có bốn tab, tải thêm, tải lại, skeleton, lỗi/thử lại, trạng thái rỗng, phần điều kiện và liên kết đơn đã dùng. Bộ lọc giữ trên URL. Lối vào có trong menu tài khoản và sidebar hồ sơ.
- Cache frontend tách theo account/filter, đọc lại khi mở/focus; save/claim ở checkout invalidate ví. Trang ví dẫn đến giỏ để chọn voucher khi thanh toán, không tự áp hoặc tự dựng giá.

Thiết kế: [Promotion ADR-023](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/promotion/decisions/ADR-023-independent-buyer-wallet-read.md). Contract: [Promotion HTTP v1](C:/Users/ASUS/MyProjects/e-commerce-microservices/contracts/http/promotion/v1/openapi.yaml).

## Kiểm chứng

| Kiểm tra | Kết quả | Bằng chứng |
|---|---|---|
| Backend mới: ownership, phân trang/cursor, expiry, USED, invalid input, no-store, không lộ audience UUID | **5/5 đạt** | [backend-tests-final.txt](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/backend-tests-final.txt) |
| Hồi quy Promotion: discovery, voucher lifecycle, HTTP contract | **19/19 đạt** | [backend-regression-tests.txt](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/backend-regression-tests.txt) |
| Toàn bộ frontend, 53 file | **441/441 đạt** | [frontend-all-tests.txt](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/frontend-all-tests.txt) |
| TypeScript và ESLint phạm vi sửa | **Đạt** | [typecheck.txt](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/typecheck.txt), [eslint.txt](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/eslint.txt) |
| OpenAPI Redocly và HTTP conventions | **Đạt** | [openapi-lint-final.txt](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/openapi-lint-final.txt), [http-contract-check.txt](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/http-contract-check.txt) |
| Next.js production build có route `/vouchers` | **Đạt** | [frontend-build-final.txt](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/frontend-build-final.txt) |
| Build/recreate Promotion image mới | **Đạt** | [backend-image-build.txt](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/backend-image-build.txt), [backend-deploy.txt](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/backend-deploy.txt) |
| API live qua gateway, PostgreSQL thật | **16/16 đạt** | [live-api-summary.json](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/live-api-summary.json) |

Backend integration tests chạy trên database QA riêng `qa_wallet_read_20261020_1912` và Redis QA riêng port 6399, không chạy fixture reset/truncate trên database nghiệp vụ. Testcontainers trên Windows không kết nối được Docker API trong lần đầu; đã chạy lại thành công bằng cơ chế external dependency mà test base hỗ trợ. Log final là kết quả đạt, không tính lần lỗi môi trường thành test đạt.

### Trình duyệt → API thật

Frontend production `http://127.0.0.1:3000` trỏ gateway `http://127.0.0.1:8088`. Không mock response hoặc truy cập state ẩn của ứng dụng để làm kiểm thử.

1. Vào **Ví voucher** từ menu của QA `step11@technova.test`: hiển thị lịch sử 16 voucher của tài khoản; tab **Chưa dùng** rỗng hiện thông báo và đường mua sắm. [Menu](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/ui-menu.txt), [mục rỗng](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/ui-empty-filter.png).
2. Đăng nhập `qa-cart-20261013@technova.test`, tạm đưa giỏ QA về rỗng. Trang ví vẫn đọc được; trang đầu 20 voucher, **Tải thêm** nối thêm 15. Thứ tự và toàn bộ 35 mã UI khớp chính xác API, không trùng dòng. [Giỏ rỗng API](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/live-cart-empty.json), [UI khi giỏ rỗng](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/ui-wallet-empty-cart-page1.png), [20 mã trang đầu](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/ui-page1-codes.json), [35 mã sau tải thêm](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/ui-all-codes.json).
3. Tab **Chưa dùng** có đúng 1 voucher `QA-P16-DIRECT-20261013`: giảm 7,5%, trần 10.000₫, đơn tối thiểu 50.000₫, hạn 22/10. Mở điều kiện và reload vẫn giữ filter. [Ảnh](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/ui-wallet-saved-terms.png), [reload](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/ui-reload-filter.txt), [API](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/live-wallet-saved.json).
4. Tab **Đã dùng** có 2 voucher: đã giảm 10.000₫ ở đơn `770015`, 25.000₫ ở đơn `770047`. Voucher qua hạn vẫn hiện USED. Bấm liên kết đơn `770015` mở đúng trang chi tiết đơn của Buyer. [UI](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/ui-wallet-used.png), [liên kết đã mở](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/ui-used-order-link.txt), [API](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/live-wallet-used.json).
5. Tab **Hết hạn** tải đủ 32 voucher, khớp API. [UI](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/ui-wallet-expired.txt), [API](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/live-wallet-expired.json).
6. API qua gateway: anonymous 401; status/limit/cursor sai 400; cursor mang sang owner/filter khác 400. Header/query user ID giả không đổi được ví được đọc. Hash toàn bộ row ví trước/sau GET bằng nhau. [Negative probes](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/live-negative-probes.json), [DB proof/index](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/live-db-read-proof.json).

Các số lượng trên là dữ liệu tại thời điểm kiểm thử, không hardcode trong UI. Sau khoảng tạm ngắt, thời gian thực đã qua hạn voucher `297`, nên nó nằm trong 32 voucher hết hạn; đây là hành vi đúng.

## Dữ liệu và phạm vi còn lại

- Giỏ QA đã khôi phục đúng SKU/số lượng ban đầu: [trước](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/live-cart-before.json) / [sau](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/live-cart-restored.json). Timestamp cart có thể đổi do thao tác khôi phục. Không tạo voucher/order/payment/refund mới trong lượt này.
- Nạp migration V3 và image Promotion mới trên stack local; các dữ liệu wallet cũ giữ nguyên. Sau khi người dùng tạm ngắt, đã khởi động lại các container và frontend để tiếp tục kiểm tra. Backend/frontend được để chạy để xem kết quả.
- Không thêm catalog voucher công khai, nhập mã, chuyển nhượng hoặc tự áp voucher từ ví. Việc lưu PUBLIC_SAVE vẫn được thực hiện qua luồng hiện có; đọc ví bao gồm mọi voucher đã sở hữu, kể cả được grant/claim.
- Điều kiện danh mục hiển thị phạm vi theo số danh mục được chỉ định, chưa tra tên danh mục. Điều kiện người nhận không tiết lộ UUID. Mức giảm hiển thị từ định nghĩa; mức giảm thực tế và ngân sách được chốt tại checkout.
- Cursor là continuation theo owner/filter, không phải snapshot dữ liệu xuyên trang. Ví đọc lại khi mở/focus/tải lại; trạng thái không tự đổi từng giây khi trang được giữ mở.
- Các trường hợp lỗi mạng/retry, URL filter sai và cache tách tài khoản có regression tests; không cố ý gây lỗi backend trong lượt browser live.
- Đơn `770085` còn manual review của lượt E2E trước là công việc riêng, không được sửa/ép trạng thái trong thay đổi B01 này.

## Tệp chính và chạy lại

- [WalletReadService.java](C:/Users/ASUS/MyProjects/e-commerce-microservices/java/services/promotion-service/src/main/java/com/platform/promotionservice/service/WalletReadService.java), [repository](C:/Users/ASUS/MyProjects/e-commerce-microservices/java/services/promotion-service/src/main/java/com/platform/promotionservice/infrastructure/persistence/UserCouponWalletRepository.java), [WalletTerms.java](C:/Users/ASUS/MyProjects/e-commerce-microservices/java/services/promotion-service/src/main/java/com/platform/promotionservice/service/WalletTerms.java).
- [VoucherWalletContent](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/vouchers/voucher-wallet-content.tsx), [query hook](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/hooks/use-voucher-wallet.ts), [route](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/app/(site)/(protected)/vouchers/page.tsx).
- [Backend tests](C:/Users/ASUS/MyProjects/e-commerce-microservices/java/services/promotion-service/src/test/java/com/platform/promotionservice/integration/WalletReadIntegrationTest.java), [frontend tests](C:/Users/ASUS/MyProjects/e-commerce-microservices/frontend/src/components/vouchers/__tests__/voucher-wallet.test.tsx).
- [API live checker](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/live-api-check.py) chỉ đọc API/DB; cần biến `BGAP_E2E_STATE` trỏ tới JSON token QA riêng bên ngoài repo. Không lưu token trong minh chứng. Script này không thay thế browser E2E.

[source-manifest.json](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/source-manifest.json) ghi hash file production/test/contract. [turn-only.patch](C:/Users/ASUS/MyProjects/e-commerce-microservices/docs/frontend/voucher-wallet-evidence-2026-10-20/turn-only.patch) so sánh 13 file đã có bản lưu trước khi sửa, tránh lẫn các thay đổi chưa commit trước đó. Các tài liệu cập nhật và file mới được dẫn trực tiếp; manifest ghi danh sách phạm vi đầy đủ.
