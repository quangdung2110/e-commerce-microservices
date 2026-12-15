# Phục hồi outbox sau sự cố CDC

| Service / database | Bảng nguồn | Kafka topic | Group ghi receipt |
|---|---|---|---|
| Payment / `payment_service` | `outbox_events` | `t.payment.events.v2` | `payment-outbox-receipts` |
| Promotion / `promotion_service` | `promotion_outbox_events` | `t.promotion.markdown.events` | `promotion-outbox-receipts` |
| Product / `product_service` | `public.product_outbox_events` | `t.product.events`, `t.category.events`, `t.catalog.control.events` | `product-outbox-receipts` |
| Review / `review_service` | `review.review_outbox` | `t.review.events` | `review-outbox-receipts` |
| Order / `order_service` | `public.outbox_events` | `t.order.events`, `t.notification.transactional.v1` | `order-outbox-receipt-observer` |

Consumer đọc record đã commit trên topic Kafka của service. Nó đối chiếu event ID, partition key và payload với outbox rồi lưu `outbox_delivery_receipts` gồm topic, partition, offset và thời điểm quan sát. Các trường object null được chuẩn hóa vì Debezium EventRouter có thể bỏ chúng trên wire. Batch chỉ tiến offset sau khi giao dịch ghi receipt hoàn tất. Receipt chứng minh event đã tới Kafka. Kiểm tra riêng kết quả xử lý ở consumer nghiệp vụ.

Trigger giữ các bản ghi chưa có receipt khi cleanup chạy DELETE. Khi rollout, áp dụng migration của service, cấp quyền đọc đúng topic và group rồi xác minh consumer có assignment. Local Compose và Kubernetes dùng [ACL chung](../../infra/kafka/acls.txt). Staging và production cần áp cùng quyền trên broker thực tế. Quyền ghi topic nghiệp vụ thuộc Debezium.

## Xác định phạm vi thiếu event

1. Kiểm tra trạng thái task Connect, replication slot và lịch sử offset trước khi đổi cấu hình. Sau khi phục hồi CDC, xác nhận một event mới đi tới Kafka và có receipt. `confirmed_flush_lsn` giúp chẩn đoán tiến độ WAL. Tạo lại slot có thể để lại bản ghi nguồn chưa từng xuất hiện trên Kafka. [Debezium PostgreSQL 3.0 và chế độ `no_data`](https://debezium.io/documentation/reference/3.0/connectors/postgresql.html#postgresql-snapshots)
2. Kiểm tra lag của group ghi receipt theo từng partition. Đối chiếu các event trong khoảng bị ảnh hưởng với receipt và lịch sử Kafka còn đọc được. Thiếu receipt có thể do group chưa bắt kịp, ACL sai hoặc lịch sử đã hết retention.
3. Xác nhận event thiếu bằng bằng chứng nằm trong khoảng lịch sử còn đầy đủ hoặc từ sự cố nguồn có thể đối soát. Với event có lịch sử không đầy đủ, giữ outbox và đối soát với trạng thái nghiệp vụ trước khi quyết định phục hồi. Cảnh báo `Outbox retention is holding unobserved events` ghi thời điểm tạo của bản ghi quá hạn cũ nhất còn thiếu receipt.

Để xem tuổi event cũ nhất đang chờ receipt, chạy truy vấn sau trên Payment.
Với Promotion dùng `public.promotion_outbox_events`. Với Product dùng
`public.product_outbox_events`.

```sql
SELECT o.event_id, o.created_at, now() - o.created_at AS pending_age
FROM public.outbox_events o
WHERE NOT EXISTS (SELECT 1 FROM public.outbox_delivery_receipts r WHERE r.event_id = o.event_id)
ORDER BY o.created_at
LIMIT 1;
```

## Phát lại đúng event đã xác nhận thiếu

Chạy trong đúng database bằng vai trò sở hữu hàm hoặc có quyền thực thi được cấp. Hàm `public.request_outbox_replay(event_id, request_id[, previous_request_id])` khóa bản ghi nguồn, kiểm tra receipt và yêu cầu đã ghi, rồi tạo một INSERT mới cho Debezium trong cùng giao dịch. ID, key, payload, metadata nghiệp vụ và `created_at` giữ nguyên. Dùng thứ tự nghiệp vụ đã xác định khi phục hồi nhiều event cùng aggregate. Order và Product vẫn áp dụng các kiểm tra về dedup, phiên bản, và thứ tự của chúng.

```sql
-- Cấp một UUID cho yêu cầu và dùng lại UUID đó khi retry cùng thao tác.
SELECT public.request_outbox_replay(
  '00000000-0000-4000-8000-000000000901'::uuid,
  '00000000-0000-4000-8000-000000000902'::uuid
);
```

| Kết quả | Ý nghĩa |
|---|---|
| `requested` | Giao dịch đã lên lịch một INSERT để Debezium phát. Xác nhận Kafka và consumer sau đó. |
| `already_requested` | Cùng UUID yêu cầu đã được lưu. Kiểm tra tiến độ của yêu cầu đó. |
| `already_observed` | Database có receipt cho event. |
| `request_changed` | Request đang lưu khác request mà thao tác này dự kiến thay thế. Đọc lại trạng thái đang lưu. |
| `not_found` | Outbox không còn row cho ID này. Tra Kafka và bằng chứng nghiệp vụ để xác nhận trạng thái. |

Chỉ khi có bằng chứng yêu cầu trước cũng bị mất qua sự cố CDC mới dùng UUID yêu cầu mới và truyền UUID cũ vào `previous_request_id`. Kiểm tra event ID, key và offset tại Kafka rồi đối soát tác động ở consumer đích. Order lưu receipt theo chính sách hiện có sau khi dọn row nguồn. Các service còn lại dọn receipt cùng bản ghi outbox, nên khi cần hãy dùng bằng chứng từ Kafka và consumer.

## Order

Trong `order_service`, xác định các event thiếu receipt theo đúng đích gửi.

```sql
SELECT o.event_id, o.destination_topic, o.aggregate_id, o.created_at
FROM public.outbox_events o
WHERE NOT EXISTS (
    SELECT 1 FROM public.outbox_delivery_receipts r
    WHERE r.event_id = o.event_id AND r.destination_topic = o.destination_topic
)
ORDER BY o.created_at, o.event_id
LIMIT 100;
```

Sau khi xác nhận event thiếu, gọi `public.request_outbox_replay` như ví dụ ở trên.
Hàm phát lại row với đích Kafka, sequence và dedup key gốc. Với command Notification,
đối soát riêng inbox hoặc kết quả gửi thông báo. Thời hạn xử lý trong payload vẫn
tính theo command gốc.

## Product và Review

Product dùng `public.request_outbox_replay` với chữ ký ở trên trong `product_service`.
Đối soát cả ba topic đích của Product. Trước khi dọn outbox, chạy DELETE
theo cửa sổ lưu trữ qua quy trình Platform để trigger kiểm tra receipt.

Review dùng `event_id` và `created_at` để xác định chính xác row nguồn trong
`review_service`. Đối chiếu cả hai cột khi xác định event còn thiếu receipt.
Giữ Connect offset khi thay slot. Nếu offset cũng mất, xác định phạm vi snapshot
của connector Review trước khi phát lại để tránh gửi lại cả lịch sử outbox.

```sql
SELECT o.event_id, o.created_at
FROM review.review_outbox o
WHERE NOT EXISTS (
    SELECT 1 FROM review.outbox_delivery_receipts r
    WHERE r.event_id = o.event_id AND r.created_at = o.created_at
)
ORDER BY o.created_at
LIMIT 100;
```

```sql
SELECT review.request_outbox_replay(
    '<event_id>'::uuid, '<created_at>'::timestamptz, '<request_id>'::uuid
);
```

Các kết quả trả về và quy tắc retry ở trên cũng áp dụng cho Review. Khi đã qua
cửa sổ lưu trữ, dùng `review.drop_verified_outbox_partition(DATE 'YYYY-MM-01')`
để dọn một tháng UTC đã đóng. Nếu trả về `unobserved_events`, giữ nguyên partition
và đối soát các row còn thiếu receipt. Với dữ liệu có trước migration và lịch sử
Kafka đã hết hạn, cần đối soát nghiệp vụ trước khi replay hoặc quyết định lưu trữ.

## Kiểm tra cô lập

Build JAR của các service trong bài thử rồi chạy từ root repo.

```powershell
py scripts/ops/tests/verify_outbox_retention.py
py scripts/ops/tests/verify_catalog_outbox_recovery.py
py scripts/ops/tests/verify_order_outbox_recovery.py
```

Các bài thử dùng PostgreSQL, Kafka, Connect và service thật trong mạng Docker riêng.
Bài thử giữ event được tạo khi CDC dừng, tạo lại slot, kiểm tra marker mới,
thử cleanup và đối chiếu bản replay với event gốc. Bài Product/Review còn kiểm
tra receipt của Product đúng topic và Review chỉ dọn partition đã có đủ receipt.
Bài Order kiểm tra cả hai topic, receipt sai đích, cleanup và ledger Notification.
Các bài thử Product, Review và Order cũng cho hai phiên yêu cầu replay đồng thời
để kiểm tra việc retry cùng request ID.
