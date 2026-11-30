# Đề xuất: Purchase Core cho đường Checkout → PAID

Ngày: 24/10/2026, Asia/Bangkok. Trạng thái: **Proposed — chưa chấp nhận ADR, chưa triển khai, chưa có benchmark trước/sau**.

## Quyết định được đề xuất

Đổi ranh giới giao dịch mua hàng: tập trung order tối thiểu, quyền bán/tồn bán được và quyền sử dụng voucher vào một **Purchase Core**, với các module và một ranh giới transaction cục bộ. Tách việc quản trị, đọc hiển thị và thực hiện đơn khỏi quyết định chốt mua.

Đây là đề xuất thiết kế cho repository này, tổng hợp từ các nguyên tắc công khai bên dưới; không phải mô tả nguyên xi kiến trúc của Shopify, eBay hay Alibaba. Không có bằng chứng rằng chỉ áp dụng thiết kế này là đạt 10.000 CCU.

Phòng chờ vẫn có thể là lớp bảo vệ khi vượt capacity, nhưng không được tính vào 10.000 người đã ở trong Checkout. Đưa các RPC cũ vào queue mà giữ nguyên lượng công việc cũng chưa phải kết quả mong muốn.

## Hiện trạng đã đối chiếu

- [Checkout architecture](../checkout/architecture.md): Preview gọi Cart, User, Product, Inventory và Promotion theo các wave; Submit revalidate Cart/Product rồi Promotion.
- [PreviewService](../../java/services/checkout-service/src/main/java/com/ecommerce/checkout/service/PreviewService.java) và [Revalidator](../../java/services/checkout-service/src/main/java/com/ecommerce/checkout/service/Revalidator.java) thực thi chuỗi trên. Một số lời gọi đã song song; không nên mô tả toàn bộ chuỗi là tuần tự.
- [CheckoutWorkflowImpl](../../java/services/order-service/src/main/java/com/ecommerce/order/workflow/CheckoutWorkflowImpl.java): durable preparation rồi reserve Inventory, reserve Promotion, initiate Payment và mark PAYMENT_READY.
- [CheckoutSaga](../../java/services/order-service/src/main/java/com/ecommerce/order/service/CheckoutSaga.java): capture fact hợp lệ mới chuyển Order sang PAID; Commit Inventory/Confirm Promotion đã có đường xử lý sau PAID.
- [Inventory architecture](../inventory/architecture.md): reserve đã là transaction ACID trong một PostgreSQL primary. Đề xuất không giả định rằng Inventory hiện thiếu ACID hoặc cần đổi sang Redis.

Hệ thống đã có Temporal, inbox/outbox, idempotency và phần việc bất đồng bộ. Thay đổi cần kiểm chứng là giảm số lần đọc lại, số lần commit và số ranh giới phải phối hợp trên happy path. Số service tự nó không chứng minh nguyên nhân nghẽn; [baseline](checkout-payment-baseline-2026-10-24.md) còn có giới hạn RAM, một IP nguồn và generator chung host.

## Các thiết kế công khai đã tham khảo

| Nguồn chính thức | Điều rút ra, trong phạm vi bài viết |
|---|---|
| [Shopify — A Packwerk Retrospective, 2024](https://shopify.engineering/a-packwerk-retrospective) | Ranh giới domain theo tên gọi có thể không khớp chức năng chạy thực tế; checkout flow là một ví dụ được nêu. |
| [Shopify — Scaling inventory reservations, 2026](https://shopify.engineering/scaling-inventory-reservations) | Reservation và ledger cùng MySQL cho phép ACID; pool unit có giới hạn tránh dồn mọi reserve lên một counter row. Đây không phải chỉ dẫn đổi repository này sang MySQL. |
| [eBay — Engineering Behind Coded Coupons](https://innovation.ebayinc.com/stories/the-engineering-behind-coded-coupons-ebays-new-seller-tool/) | Read model phục vụ hiển thị lớn; Cart/Checkout vẫn dùng nguồn có bảo đảm transaction. Không lấy cache hiển thị làm authority cho quyền lợi. |
| [Shopify — Faster checkout during flash sales, 2018](https://changelog.shopify.com/posts/faster-checkout-for-customers-during-flash-sales) | Payment được tách khỏi việc tạo đơn phía admin và gửi email khi tải cao. Bài viết không nói bỏ bản ghi giao dịch bền vững trước khi thu tiền. |
| [Alibaba — A Decade of Evolution of Alibaba's Databases, 2019](https://www.alibabacloud.com/blog/594444) | Nhiều thread cùng cập nhật một inventory row có thể làm throughput giảm; hotspot và full-link testing phải được xử lý riêng. |
| [Shopify — Resilient Payment Systems, 2022](https://shopify.engineering/building-resilient-payment-systems) | Payment vẫn cần idempotency, reconciliation và load test với provider mô phỏng phù hợp. |

Các bài trên công bố từng phạm vi của hệ thống tại thời điểm viết, không phải bản thiết kế đầy đủ hoặc bảo đảm về kiến trúc hiện tại của toàn công ty.

## Ranh giới mới

```mermaid
flowchart LR
  Sources[Cart / User / Product / Promotion admin] -.->|snapshot và version| Core[Purchase Core]
  Buyer[Buyer qua Gateway] --> Core
  Core -->|transaction cục bộ| DB[(Draft / Quote / Order / Sales inventory / Voucher redemption / Inbox-Outbox)]
  Core -->|idempotent, ngoài DB transaction| Payment[Payment + Provider]
  Payment -->|payment fact đã xác minh| Core
  DB -.->|outbox| Events[Event backbone]
  Events --> Downstream[Order management / Fulfillment / Search / Email]
```

Purchase Core có thể bắt đầu bằng việc mở rộng Order thành một runtime gồm các module riêng, không bắt buộc tạo thêm một BFF. Một wrapper mới vẫn gọi lại đầy đủ các owner cũ sẽ không đạt mục tiêu thiết kế.

| Dữ liệu/quyết định | Authority sau thay đổi |
|---|---|
| Sản phẩm, cấu hình giá/khuyến mãi, quản trị campaign | Owner tương ứng phát hành version/offer hợp lệ; Core dùng contract giá có hiệu lực rõ ràng. |
| Draft, quote đã chấp nhận, order tối thiểu, payment attempt binding | Purchase Core. Order ID được cấp trước khi mở payment. |
| Sales inventory, hold, consume/release quyền bán | Module trong cùng transaction boundary của Core. Không tồn tại hai writer độc lập cho cùng quyền bán. |
| Voucher single-use, redeem và budget tiêu dùng | Ledger có authority trong Core; không chỉ là bản sao của wallet/budget ở Promotion. |
| Giao dịch tiền, provider reference, financial journal | Payment giữ ownership; Core chỉ áp dụng fact đúng binding. |
| Kho vật lý, fulfillment, hoàn hàng, thông báo, read model admin | Các domain/module chuyên trách, kết nối qua contract mới. |

**Đây là thay đổi ownership thật.** Cách triển khai đầu tiên cần một writer cho sales ledger. Nếu Inventory/Promotion vẫn giữ authority gốc, họ phải cấp quota/quyền sử dụng độc quyền, bền vững và có fencing cho Core. Khi cấp, quyền đó phải bị trừ khỏi phần owner có thể cấp cho kênh khác; tổng quyền được cấp không vượt tài nguyên thực. Copy số lượng/budget bằng CDC rồi bán đồng thời ở hai nơi sẽ gây oversell hoặc vượt budget.

Ưu tiên prototype một transaction boundary trước. Chia nhiều cell/shard và chuyển quota giữa cell là bước sau khi có bằng chứng cần thiết. Multi-item/multi-warehouse của một đơn phải còn atomic trong boundary đó; hash đơn giản theo SKU không giải quyết giỏ nhiều SKU.

## Một phiên mua hàng mới

### 1. Chuẩn bị draft và quote

Import giỏ/địa chỉ một lần vào draft được xác thực. Thay đổi giỏ, địa chỉ, voucher làm tăng draft version. Dữ liệu catalog và rule ổn định được chuẩn bị gần Core theo version; không gọi lại Product/Promotion cho mỗi lần Submit hoặc status poll.

Quote chứa user, line/quantity, giá/discount/currency, address snapshot, rule/offer version và thời hạn. Client không được tự khai giá hoặc quyền lợi. Chưa reserve hàng chỉ vì user xem Preview; quote giá và cam kết có hàng là hai trạng thái khác nhau.

Điểm thay đổi nghiệp vụ: giá của offer/quote được owner cho phép giữ trong một khoảng ngắn, thay vì buộc Submit khớp giá hiện tại từng thời điểm. Hết hạn hoặc buyer sửa nội dung thì quote lại. Product stop-sale và thu hồi quyền phải có cơ chế revocation/fence; nếu yêu cầu mọi thay đổi có hiệu lực tức thì ở mọi nơi, phải trả chi phí đồng bộ tương ứng. Không được tự bỏ revalidation chỉ vì đã có cache.

Snapshot Cart/User vẫn có thể cần RPC lúc tạo draft. Mục tiêu là nhập một lần và loại chúng khỏi commit/recovery, không tuyên bố toàn bộ hành trình có zero network call.

### 2. Submit chốt nguồn lực bằng transaction ngắn

Trong cùng database transaction:

1. Kiểm tra owner, quote/draft version, expiry, revocation và idempotency.
2. Claim đủ quyền bán của mọi dòng và đúng kho.
3. Giữ quyền voucher và budget đúng user/campaign.
4. Tạo order tối thiểu PENDING_PAYMENT, gắn hold với order/attempt.
5. Ghi command result và outbox.

Một dòng thiếu hàng/voucher không hợp lệ thì rollback toàn bộ. Không giữ SQL transaction, row lock hoặc DB connection trong thời gian gọi Payment, chờ provider hay người mua nhập thẻ.

Sau commit mới initiate Payment với key bền vững. Timeout tạo intent phải query/retry đúng attempt, không tạo order/capture mới. Result unknown có thể trả trạng thái pending thật, không được hiển thị PAID.

### 3. Payment xác nhận và Core ghi PAID

Payment dùng SDK/provider như hiện tại. Webhook/reconciliation xác nhận capture và Payment persist financial fact trước khi Core áp dụng nó. Có thể giữ transport inbox/outbox/Kafka/CDC hiện có; mục tiêu là không cần workflow/activity orchestration cho từng bước local của happy path.

Core consume fact idempotently, kiểm tra user/order/attempt/amount/currency/provider identity, rồi trong một transaction chuyển order sang PAID, hold sang sold, voucher/budget sang used và ghi outbox. API Order status của buyer đọc authority này; không chờ read model admin và không thay định nghĩa PAID bằng event accepted.

Temporal vẫn hữu ích cho fulfillment, timeout/recovery phức tạp, refund hoặc manual reconciliation. Chuyển HTTP thành async mà giữ nguyên mọi activity cũ không phải lợi ích được đề xuất.

### 4. Các hệ thống khác nhận sự kiện

Order management, kho/fulfillment, email, Search và analytics cập nhật bằng sự kiện có idempotency/version. Các bước này có thể trễ, nhưng phải đo backlog và nghĩa vụ chưa xử lý. Core đã chốt quyền bán/giá/tiền; downstream không được tính lại để tự phủ quyết một giao dịch hợp lệ đã cam kết.

## Hot SKU và giới hạn scale

Gom transaction không tự giải quyết một counter row bị tranh chấp. Thiết kế sales inventory cần thử pool unit/bucket độc lập có giới hạn: mỗi đơn claim phần quyền khác nhau, thay vì mọi đơn cùng update một tổng counter. Refill/transfer phải bảo toàn tổng quyền; không tạo một dòng cho mọi đơn vị của SKU có tồn hàng tỷ.

Nếu dùng SKIP LOCKED, không lấy việc không chọn được row do lock/pool tạm cạn làm kết luận hết hàng thật. Reserve nhiều dòng vẫn all-or-nothing, có lock order và bounded retry. Đây là hướng prototype; chi tiết khóa/refill phải đo trên PostgreSQL của dự án, không sao chép giả định InnoDB.

Scale ngang API giúp phục vụ session/read, còn writer/partition/quyền bán quyết định throughput commit. Mỗi số liệu capacity phải ghi rõ chiều nào đã tăng.

## Bất biến bắt buộc

- Một logical purchase cho cùng idempotency key; mọi retry/recovery trả cùng kết quả hoặc trạng thái chưa rõ.
- Tổng quyền bán được cấp/giữ/tiêu dùng không vượt nguồn cung; voucher không dùng lại giữa kênh hoặc cell.
- Không giải phóng hàng chỉ vì client timeout hoặc TTL trong lúc kết quả capture chưa rõ. Expiry/cancel và captured payment phải có fencing; late capture phải được resolve hoặc refund/reconcile theo policy.
- Payment và Core không có distributed ACID. Inbox/outbox, command identity, binding và reconciliation tiếp tục bảo vệ khoảng không rõ kết quả.
- PAID chỉ sau financial fact hợp lệ được persist tại Core; email/admin projection/HTTP 202 không thay mốc đó.
- Không có direct dual-write độc lập từ code cũ và mới vào cùng sales resources. Migration phải drain/route toàn bộ lifecycle của một cohort về một authority.
- Refund, stock loss/outage, stop-sale khẩn cấp và voucher lifecycle phải có contract rõ; đây không chỉ là tối ưu một endpoint.

## Vì sao kỳ vọng tăng capacity

| Phần việc | Hiện tại | Mục tiêu của Core |
|---|---|---|
| Đọc chuẩn bị | Fan-out nhiều owner mỗi Preview | Draft + dữ liệu version gần Core, snapshot nhập một lần. |
| Submit | Revalidation qua RPC, durable workflow, nhiều remote reservation | Một local transaction cho order + sales resource; Payment vẫn remote. |
| Recovery/status | Có thể gọi lại Order và replay phần việc | Đọc durable command/order của Core; không chạy lại calculation đã chốt. |
| PAID | Financial event đi qua Order workflow để áp dụng | Financial fact vào local handler, atomic PAID và consume quyền. |
| Công việc ngoài giao dịch mua | Một phần đã async | Tiếp tục async; không tính phần vốn đã async là lợi ích mới. |

Lợi ích cần đo là **ít công việc hơn cho mỗi đơn thành công**: số RPC, DB transaction, query, workflow task và lần giữ connection. Không lấy HTTP trả nhanh hoặc queue dài hơn làm bằng chứng tăng throughput hoàn tất.

## Cách chứng minh trước khi đầu tư migration

1. Prototype Core cho một cohort có một kho và promotion xác định, với owner/quyền bán đúng; có giỏ nhiều dòng và SKU nóng, không chỉ endpoint ghi order giả.
2. Replay cùng workload, provider profile và resource envelope với baseline hiện tại. Đo thêm breakdown service/DB/workflow cost trên mỗi client-visible PAID.
3. Chạy correctness ở thiếu hàng/budget, duplicate, reordered event, crash sau commit, webhook mất/trùng, capture cạnh tranh expiry và provider unknown.
4. Giữ các gate [10.000 phiên Checkout → PAID](checkout-payment-10000-workload.md), bao gồm steady 30 phút và drain; bộ sinh tải tách host/nhiều IP.
5. Tách steady và burst. Nếu mean journey 45s thì 10.000 concurrency tương ứng khoảng 222 completion/s steady; 10.000 Submit trong 5s là khoảng 2.000 Submit/s trong cửa sổ burst, một bài khác. Provider capacity/latency cũng phải nằm trong kế hoạch.
6. Chỉ migrate khi chứng minh lợi ích và bất biến trên cùng điều kiện; chạy shadow calculation/read comparison, không để shadow tạo reservation/capture có authority thứ hai. Drain giao dịch cũ trước khi chuyển writer.

Chi phí chính là đổi data ownership và semantics quote/stock/voucher, migration consumer/fulfillment/refund và vận hành một write boundary quan trọng. Một database lớn hơn cũng có thể thành nút thắt chung. Cần giới hạn transaction, index, pool, workload isolation và đo lại; thiết kế này không thay thế capacity planning.

## Phạm vi của tài liệu này

Chỉ đề xuất kiến trúc. Chưa sửa source service, public contract, ADR accepted, database hay cấu hình runtime. Bước tiếp theo phù hợp là design review ranh giới ownership và prototype so sánh, chưa phải triển khai lại toàn hệ thống.
