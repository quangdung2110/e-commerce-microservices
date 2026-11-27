# Outbox → Kafka relay: hạn mức WAL — baseline đo 27/11/2026

> Phép đo **trước khi sửa** cho phát hiện P2 "Debezium giới hạn queue theo số record, backlog dồn sang PostgreSQL".
> Dùng để chọn `max_slot_wal_keep_size` và các ngưỡng alert trong
> [`infra/observability/rules.yml`](../../infra/observability/rules.yml) (ADR-035).

## Cách đo

- PostgreSQL 16.15 (`postgres:16-alpine`), `wal_level=logical`, đúng bộ tham số của
  `docker-compose.yml` / [`deploy/k8s/infra/postgres.yaml`](../../deploy/k8s/infra/postgres.yaml).
- Bảng `published_event_bench` có shape giống `published_event` của Inventory; payload JSON ~1 KiB và ~8 KiB
  sinh bằng `md5` khác nhau từng khối để `pglz` không nén được (lần đo đầu dùng ký tự lặp và **bị nén 30 lần**,
  số liệu đó đã bỏ).
- Mỗi lần ghi là **một transaction riêng** (`\gexec`), tương đương một lệnh nghiệp vụ phát một outbox event.
- Có **một logical slot `p0_slot` không có consumer**, tức trường hợp xấu nhất: WAL không được tái sử dụng.
- `pg_stat_wal.wal_bytes` (cluster-wide) lấy trước/sau mỗi lô; thời gian đo bằng đồng hồ ngoài.

## Kết quả

| Phép đo | Kết quả |
|---|---:|
| WAL mỗi transaction, payload JSON 1 005 B | **≈ 1 434 B** (lô đầu, có page image) |
| WAL mỗi transaction, payload JSON 8 124 B (stored 8 136 B) | **≈ 9 082 B** |
| Hệ số khuếch đại WAL / kích thước event | **1,1× – 1,4×** |
| `pg_wal` sau khi giữ 12 MB (slot inactive, đã `CHECKPOINT`) | 48 MB (chưa cần thêm segment) |
| `pg_wal` sau khi giữ 64 MB | **80 MB** — thư mục tăng đúng theo phần WAL bị giữ |
| `wal_status` | `reserved`; checkpoint **không** thu hồi WAL của slot |
| `safe_wal_size` khi `max_slot_wal_keep_size=-1` | **NULL** (không có trần) |
| PGDATA trên máy đo | 243,6 MB, trong đó `pg_wal` 80 MB |

## Suy ra tải WAL của hệ thống

Inventory đạt SLO Reserve ở **250/s** trên một SKU nóng và trần khoảng 285–290 RESERVED/s
([baseline Reserve](./inventory-reserve-hot-sku-baseline-2026-10-19.md)); SKU nguội đạt 600/s. Mỗi lệnh ghi
`stock_position` + command receipt/audit + outbox event, ước lượng **3–4 KiB WAL/lệnh** sau khi cộng phần ngoài outbox.

| Kịch bản | Nhịp sinh WAL (R) |
|---|---:|
| 250 Reserve/s (SLO một SKU nóng) | **≈ 0,75–1,0 MiB/s** |
| 285–290/s (trần) | ≈ 0,85–1,15 MiB/s |
| 600/s SKU nguội + các service khác cùng ghi | **≈ 2,2–3,0 MiB/s** |

Đây là **ước lượng từ hai phép đo** (WAL/event ở trên và throughput đã benchmark), không phải số đo đồng thời
trên stack đầy đủ. Lần chạy drill đầu tiên trên stack thật phải thay bảng này bằng số đo trực tiếp.

## Hệ quả cho hạn mức

Thể tích PVC của PostgreSQL trên k8s là **10 GiB** (`deploy/k8s/infra/postgres.yaml`), và `pg_wal` nằm trong PGDATA,
dùng chung chỗ với data của 6 service + Temporal.

- Trần **3 GiB** (30% thể tích) cho cửa sổ chịu lỗi CDC:
  - **≈ 50 phút** ở 1 MiB/s,
  - **≈ 17–22 phút** ở 2,4–3,0 MiB/s.
- Trần 4 GiB chỉ nên dùng nếu tăng PVC lên 20 GiB; trần 2 GiB cho cửa sổ quá ngắn ở mức tải cao nhất.

Alert đặt ở **60%** (1,8 GiB, chờ 1 phút) và **80%** (2,4 GiB, chờ 30 s) của 3 GiB.
Follow-up dùng `safe_wal_size / rate(WAL)` để cảnh báo còn dưới 10 phút, và dự báo đầy đĩa từ dung lượng filesystem
khả dụng thực bằng `predict_linear`. Bảng dữ liệu và index cũng chiếm cùng filesystem.

## Tái hiện

```sql
CREATE TABLE published_event_bench (
    sequence bigserial PRIMARY KEY, event_id uuid NOT NULL, message_key text NOT NULL,
    event_type text NOT NULL, payload jsonb NOT NULL, created_at timestamptz NOT NULL DEFAULT now());
SELECT pg_create_logical_replication_slot('p0_slot', 'pgoutput');   -- không consumer = trường hợp xấu nhất

-- Mỗi dòng là một transaction (psql \gexec). Payload dùng md5 khác nhau để pglz không nén được.
SELECT format('INSERT INTO published_event_bench (event_id, message_key, event_type, payload) '
              'VALUES (gen_random_uuid(), %L, %L, %L::jsonb)',
              'big-' || lpad(i::text, 5, '0'), 'com.ecommerce.inventory.sku-availability.changed.v1',
              json_build_object('pad',
                  (SELECT string_agg(md5(i::text || ':' || j::text), '') FROM generate_series(1, 250) AS j))::text)
FROM generate_series(1, 1000) AS i \gexec

SELECT wal_bytes FROM pg_stat_wal;   -- lấy trước/sau mỗi lô; chênh lệch chia số transaction
CHECKPOINT;                          -- xác nhận WAL của slot không bị thu hồi
SELECT slot_name, wal_status, pg_size_pretty(pg_wal_lsn_diff(pg_current_wal_lsn(), restart_lsn)),
       pg_size_pretty(safe_wal_size) FROM pg_replication_slots;
SELECT pg_size_pretty(sum(size)) FROM pg_ls_waldir();
```
