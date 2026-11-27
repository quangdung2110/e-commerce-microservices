---
doc_id: inventory-adr-035
service: inventory
status: accepted
date: 2026-11-27
decision_owners:
  - Inventory Service team
supersedes: null
evidence:
  - docs/performance/outbox-relay-wal-baseline-2026-11-27.md
  - infra/observability/rules.yml
  - infra/observability/rules-test.yml
  - infra/observability/postgres-queries.yaml
---

# ADR-035 — Hạn mức WAL cho CDC slot, byte limit cho queue Debezium, và guard retention

## Status

`Accepted`. Đổi cấu hình connector của cả 6 outbox (Inventory, Order, Payment, Product, Promotion, Review), tham số
PostgreSQL dùng chung, heap Kafka Connect; thêm 7 alert + 1 dashboard row; thêm guard retention và WAL guard opt-in
trong Inventory. Không đổi contract HTTP/event, không đổi schema.

## Context

Một phát hiện P2 khi review vận hành nói: *"Debezium giới hạn queue theo số record, còn backlog có thể dồn sang
PostgreSQL"*. Kiểm tra ngày 10/11/2026 xác nhận đúng ở mức cấu hình:

- Cả 6 connector chỉ đặt `max.queue.size=8192`, **không** đặt `max.queue.size.in.bytes` → giới hạn theo số record,
  không theo byte; Review còn không đặt gì (dùng default).
- PostgreSQL dùng chung (`deploy/k8s/infra/postgres.yaml`, PVC **10 GiB**) để `max_slot_wal_keep_size=-1`: slot giữ WAL
  không trần, `pg_wal` nằm trong cùng volume với data của 6 service + Temporal.
- Cả 6 connector dùng chung **một** Kafka Connect worker. Compose đặt `CONNECT_HEAP_MAX_SIZE: 512m` — biến này
  **không được image `debezium/connect` đọc** (entrypoint chỉ đọc `HEAP_OPTS`), nên heap thực tế chưa từng được đặt.
- `infra/observability/rules.yml` chỉ có `KafkaConsumerLag`; **không có** tín hiệu nào cho WAL bị slot giữ, slot chết,
  hoặc tuổi backlog trước relay.

Hai tính chất làm hậu quả nặng hơn phạm vi một service:

1. WAL bị giữ là **cluster-wide**. Lượng WAL không thu hồi được tính từ `restart_lsn` của slot tụt xa nhất, không phải
   tổng của 6 slot. Một connector chết một mình có thể làm đầy volume và khiến mọi database trên instance ngừng ghi.
2. Năm connector chạy `snapshot.mode=no_data`, tức không bao giờ đọc lại bảng. Khi slot bị vô hiệu hoá (hoặc bị xoá
   tay), event chỉ có thể phát lại từ `published_event`.

[Baseline đo 27/11/2026](../../performance/outbox-relay-wal-baseline-2026-11-27.md): một transaction một event ~1 KiB sinh
**≈ 1 434 B WAL**, event ~8 KiB sinh **≈ 9 082 B** (khuếch đại 1,1–1,4×); slot inactive + `CHECKPOINT` vẫn giữ WAL,
`wal_status=reserved`; `pg_wal` tăng đúng theo phần WAL bị giữ (48 MB → 80 MB khi giữ 64 MB). Với
[250 Reserve/s đạt SLO](../../performance/inventory-reserve-hot-sku-baseline-2026-10-19.md) và 600/s ở SKU nguội, nhịp
sinh WAL ước tính **0,75–3,0 MiB/s**.

## Decision

**D1. Giới hạn queue theo byte, và đặt heap đúng biến.** Cả 6 artifact connector thêm
`"max.queue.size.in.bytes": "16777216"` (16 MiB) bên cạnh `max.batch.size=2048` / `max.queue.size=8192`. Byte limit
được Debezium kiểm tra song song với record limit, nên queue có trần bộ nhớ xác định. Kafka Connect dùng
`HEAP_OPTS: -Xms512m -Xmx1g` (compose và k8s); 6 × 16 MiB queue + 6 × 32 MiB producer buffer cần headroom này.

**D2. Đặt trần WAL hữu hạn.** `max_slot_wal_keep_size=3GB` trong `deploy/k8s/infra/postgres.yaml` và
`docker-compose.yml`. Công thức chọn: `min(0,4 × thể tích, R × T × 1,5)` với `T` = cửa sổ chịu lỗi CDC. Trên PVC
10 GiB, 3 GiB cho `T ≈ 50 phút` ở 1 MiB/s và `≈ 20 phút` ở 2,5 MiB/s. Giá trị 3 GiB là mức vận hành của môi trường
này, không phải hằng số của code.

**D3. Cảnh báo trước khi trần bị chạm.** postgres-exporter v0.20.1 đã có `pg_wal_size_bytes`,
`pg_replication_slots_pg_wal_lsn_diff`, `_active`, `wal_status`, `pg_settings_max_slot_wal_keep_size_bytes`; file
[`postgres-queries.yaml`](../../../infra/observability/postgres-queries.yaml) bổ sung đúng hai thứ còn thiếu
(`unconfirmed_bytes`, `safe_bytes`). `rules.yml` thêm group `outbox-relay-recording`/`-alerts` với 7 alert:
slot inactive, **không còn slot nào**, retained > 60% / > 80%, dự báo đầy đĩa 30 phút, tuổi backlog > 30 s (trigger đã
có trong operations.md §2 nhưng chưa từng được implement), và retention bị tạm dừng. `rules-test.yml` có case promtool
cho cả nhánh kêu và nhánh không kêu. Budget là trần đang cấu hình **kể cả khi nó thấp hơn 3 GiB**
(`max(setting > 0) or vector(3GiB)`); bản đầu dùng `clamp_min` đã bỏ qua trần hạ thấp và làm ngưỡng 60%/80% không bao
giờ chạm tới — phát hiện trong drill ngày 27/11 và sửa trước khi commit.

**D4. Retention nhường relay.** `Reconciliation.applyRetention()` dừng xoá `published_event` khi slot tồn tại nhưng
không có consumer, hoặc `confirmed_flush_lsn` tụt hơn `inventory.outbox.retention-pause-above-bytes` (mặc định
256 MiB), và phát `inventory_retention_paused`. Ba trạng thái được phân biệt rõ: slot **tồn tại nhưng chết/quá tụt** →
dừng purge; **không có slot** (connector chưa từng đăng ký, hoặc slot đã bị bỏ có chủ đích) → không có WAL bị giữ, purge
như trước, và `OutboxRelaySlotsMissing` bắt trường hợp không còn slot nào; **probe lỗi** (thiếu quyền/không kết nối được)
→ trạng thái unknown, dừng purge. Service đọc được slot nhờ `GRANT pg_monitor` trong
`infra/postgres/service-roles.sh` (chỉ `pg_read_all_settings`/`pg_read_all_stats`/`pg_stat_scan_tables`, không mở
quyền đọc dữ liệu).

**D5. WAL guard là opt-in.** `inventory.wal-guard.enabled=false` mặc định; khi bật, mutation fail closed với `503` nếu
`retained > freeze-at-bytes` (mặc định 80% của 3 GiB). Mặc định tắt vì tự động chặn ghi biến một sự cố hạ tầng thành lỗi
cho Checkout/Order ngay lập tức; chỉ bật sau khi đã chạy drill và có quy trình mở lại.

## Phương án bị loại

- **Chỉ tăng dung lượng đĩa.** Không sửa được nguyên nhân: một connector chết sẽ lấp đầy bất kỳ thể tích nào.
- **Giữ `max_slot_wal_keep_size=-1` và chỉ alert.** Alert không ngăn được `pg_wal` chiếm hết volume; outlet duy nhất còn
  lại là freeze muộn, khi đã cạn đĩa.
- **Đặt trần thật thấp (≤1 GiB).** Ở tải cao, cửa sổ còn dưới 10 phút; một lần restart Connect là đủ để vô hiệu hoá slot
  và mất khả năng relay liên tục.
- **Xoá connector/slot khi tắc.** Slot bị xoá là mất mốc replay; với `snapshot.mode=no_data` connector không đọc lại
  bảng, nên phải phát lại thủ công toàn bộ khoảng mất.
- **Đặt byte limit theo kiểu 32 MiB/connector.** 6 × 32 MiB queue + buffer producer vượt heap 512 MiB hiện tại, đổi sự
  cố WAL thành `OutOfMemoryError` của worker.

## Hệ quả và giới hạn

- Khi trần bị chạm, PostgreSQL **vô hiệu hoá slot** tại checkpoint kế tiếp. Connector `FAILED`; Inventory phải phát lại
  từ `published_event` (còn trong 30 ngày), Review tự snapshot lại được (default `initial`).
- Cửa sổ chịu lỗi ở tải cao nhất (600/s SKU nguội + các service khác) chỉ còn ~20 phút. Muốn dài hơn phải tăng PVC lên
  20 GiB và đặt lại trần; đó là quyết định dung lượng, không phải config.
- **Chưa có tool phát lại.** ADR này bảo toàn nguồn dữ liệu (retention pause) nhưng quy trình phát lại vẫn là thao tác
  vận hành thủ công: xác định khoảng thiếu từ mốc sequence, đọc `published_event`, phát lại đúng key/payload, xử lý trùng.
- **Heap Kafka Connect chưa có metric.** Image có sẵn JMX Prometheus agent (`ENABLE_JMX_EXPORTER=true`, cổng 9404) nhưng
  việc mở listener + scrape là thay đổi riêng, chưa làm trong lượt này; drill dùng `jcmd <pid> GC.heap_info`.
- Số đo baseline là **ước lượng từ hai phép đo** (WAL/event đo trực tiếp, throughput lấy từ benchmark cũ), không phải
  phép đo đồng thời trên stack đầy đủ. Drill đầu tiên trên stack thật phải xác nhận lại R trước khi tin cửa sổ 20–50 phút.

## Drill trên stack thật (2026-11-27)

Chạy trên stack tối thiểu nhưng thật (`postgres`, `kafka`, `zookeeper`, `kafka-connect`, `inventory-service` build từ
Dockerfile, `postgres-exporter`, `prometheus`); máy chỉ còn 6,1 GB RAM nên không bật đủ 41 container, chỉ có 1 trong 6
slot và không có consumer nghiệp vụ. Override của drill (retention `PT30S`, pause threshold `1 MB`, worker interval
`PT10S`, trần WAL của instance `1 GB`) chỉ nằm trong `.tmp`, không commit.

| Bước | Kết quả |
|---|---|
| Connector nhận cấu hình | `max.queue.size.in.bytes=16777216`, batch 2048, queue 8192, `snapshot.mode=no_data` |
| Dừng Connect | slot `active=false`; 20 event thật chờ trong outbox |
| Sinh WAL (bảng scratch ngoài publication) | retained **690 MB**, `safe_wal_size` **384 MB**, `wal_status=reserved` |
| Alert | `OutboxRelaySlotInactive` firing sau 5 m; `OutboxWalRetainedWarning` firing sau 10 m (ngưỡng đọc budget 1 GiB vừa hạ) |
| Retention guard | `inventory_retention_paused=1`, log mỗi 10 s; 20 event đã quá retention vẫn còn |
| Resume | connector `RUNNING`; Kafka offset **50 → 70**; `unconfirmed` → **0** sau khi phát thêm 3 event thật |
| Checkpoint | retained **690 MB → 234 kB**, `pg_wal` 721 → 96 MB; cả 7 alert resolve |
| Retention chạy lại | "retention removed 21 published facts"; mọi row drill bị xoá |

Ba điều rút ra, đã ghi vào [runbook](../../observability/runbook.md):

1. **Connector `PAUSED` giữ kết nối replication**, nên `pg_replication_slots.active` vẫn `true` dù không đọc record nào
   → `OutboxRelaySlotInactive` chỉ bắt consumer chết. Trong drill (retention 30 s) điều này khiến 50 event chưa relay bị
   purge trước khi guard kịp bật, vì `active` trông vẫn khỏe và `unconfirmed` còn dưới ngưỡng. Với retention 30 ngày
   của production, backlog chưa relay 30 ngày sẽ vượt `unconfirmed` 256 MiB và guard chặn — nhưng không được dùng
   `active` để kết luận "đang relay".
2. **WAL của bảng ngoài publication không đẩy `confirmed_flush_lsn`.** Debezium chỉ confirm theo record đã xử lý, nên một
   outbox im ắng giữ WAL lại dù connector khoẻ; drill phải phát thêm event thật thì slot mới confirm và nhả WAL.
3. **Bug rule budget** (xem D3) được tìm thấy ở đây và sửa trước khi đóng.

## Việc còn lại trước khi coi là đóng

1. Drill đầy đủ: 6 slot dùng chung + consumer thật (Order/Search), trên máy đủ RAM; xác nhận hành vi khi nhiều slot cùng
   giữ WAL. Drill tối thiểu ngày 27/11 đã xong và pass.
2. Viết quy trình phát lại từ `published_event` (kèm kiểm tra trùng).
3. Đo lại R trên stack thật và thay bảng ước lượng trong baseline (drill vừa rồi dùng nguồn WAL tổng hợp, không đo R).
4. Quyết định một tín hiệu cho hai trạng thái mà `active` bỏ sót: connector **pause** và outbox **idle** (ví dụ đọc trạng
   thái connector qua Connect REST/JMX, hoặc `heartbeat.action.query` để tạo mốc confirm khi idle). Chưa làm trong lượt này.
5. Metric heap Kafka Connect (`ENABLE_JMX_EXPORTER=true`, cổng 9404) nếu muốn giám sát liên tục thay vì `jcmd` khi drill.
