# Order dispatcher: rolling claim có giới hạn — 21/10/2026

## Kết quả chính

Giữ nguyên **8 RPC slot**, bản mới tăng thông lượng khi có 1% RPC chậm từ median **54,20 lên
207,425 thao tác/s**; median tỷ lệ của bốn cặp liền nhau là **3,86 lần**. Healthy tăng khoảng
**6,4%** trong phép đo này. Ở tải mở 160 thao tác/s với straggler, p99 commit-to-ACK giảm
**56.143 → 750 ms**, backlog cuối cửa sổ **2.298 → 63**.

CSV được kiểm tra độc lập: **97.300 thao tác, 26 scenario**, tất cả row terminal sau drain,
không mất row hoặc retry trong workload thành công này. Cả hai bản không vượt **8 RPC,
100 row đã claim chưa ACK và 1 message đang bay trên mỗi target**. Những invariant này
không có nghĩa transport exactly-once; các đường mất ACK/lease được kiểm tra riêng bằng test.

## Phạm vi

Thay đổi được đo là [Order ADR-030](../order/decisions/ADR-030-bounded-rolling-workflow-dispatch.md):
dispatcher lấy thêm việc trong lúc RPC cũ còn chạy, giữ tối đa 50 row chưa ACK mỗi loại và tổng
8 RPC slot. Baseline là implementation ADR-029 hiện có **trước khi sửa**, được chụp thành
`Adr029WorkflowDispatcher` test-only (đổi package/class name, bỏ Spring component annotation).
Cả hai vẫn gọi production `TemporalWorkflowGateway`, PostgreSQL và Temporal thật.

Đây là phép đo riêng khâu DB → Temporal durable start/signal. Không đo HTTP checkout,
`PAYMENT_READY`, thực thi workflow/activity, Kafka, Inventory, Promotion hay Payment.

## Thiết kế và phương pháp

| Thành phần | Thiết lập chung |
|---|---|
| Máy | Windows 11, 16 processor; Docker Desktop; generator cùng máy |
| JVM | Java 21.0.12.1, heap 256 MiB–1 GiB |
| Order DB | PostgreSQL 16.15, Hikari 24/4, READ COMMITTED |
| Durability | `fsync`, `synchronous_commit`, `full_page_writes` đều bật; shared buffers 128 MiB |
| Temporal | Server 1.25.2, SDK 1.25.1; PostgreSQL persistence riêng; không có business worker |
| RPC | 8 platform threads; start/message chung pool, luân phiên |
| ACK / lease | 50 kết quả hoặc 20 ms; lease 30s, renew mỗi lease/3, owner/generation fencing |
| Queue | 50% start / 50% message; 100 pending target workflow chuẩn bị trước; target round-robin |
| Cách ly | Compose project/network/volume riêng; cổng loopback 25432 và 27233; runner tự dọn đúng project của nó |

Sau 500 warmup start qua bản mới, `rolling-paired` chạy **4 cặp cửa sổ 20 giây cho mỗi chế độ healthy/tail**.
Thứ tự baseline/new đảo ABBA qua các vòng trong cùng JVM, cùng Temporal và hai database.
Saturated giữ khoảng 1.000 thao tác chưa ACK. Sau đó đo tải mở healthy 160 ops/s và tail
40/80/120/160 ops/s cho cả hai bản, mỗi cửa sổ 20 giây. Producer gửi theo lịch cố định,
không đợi dispatch xong mới gửi tiếp. Tải mở chỉ có một cửa sổ/bản/mức tải.

Tail injection giữ thêm **1% gateway call**, chia đều start/message, luân phiên 1/2/3 giây,
trước lời gọi SDK thật và trong RPC slot. Mẫu theo ordinal 0 và 101 của mỗi 200 thao tác;
CSV giữ thời gian inject từng row. Đây là mô hình straggler có kiểm soát; không phải số đo
tần suất lỗi/độ trễ production, không tiêm lỗi mạng, và không mô phỏng toàn bộ Temporal cùng treo.

Thông lượng chỉ đếm ACK nằm trong cửa sổ; drain nằm ngoài cửa sổ, tối đa 600s. Percentile
của cohort gồm **mọi row, kể cả drain**, dùng nearest rank, tránh loại request chậm khỏi thống kê.
Đồng thời tách percentile của row không được inject để thấy ảnh hưởng lan sang công việc độc lập.
Producer elapsed/enqueue lateness và committed/s được giữ để phát hiện generator không theo kịp.

Harness dừng dispatcher sau drain rồi mới chụp summary/CSV, để empty poll không làm lệch tổng
transaction trong lúc xuất. `analyze.py` kiểm độc lập count/percentile/window/backlog, timestamp,
concurrency, lane, batch ACK, peak row đã claim và slot utilization từ CSV. `rolling_compare.py`
tích phân thời gian có row đã commit nhưng chưa bắt đầu RPC trong lúc slot còn rảnh; metric này
gồm cả SQL/lane/scheduling wait, không quy mọi thời gian rảnh cho riêng batch barrier.

## 1. Bốn cặp khi luôn có backlog

Tất cả cửa sổ 20 giây. Các cột trước/sau là ACK/s; tỷ lệ được tính theo từng cặp, không lấy
hai lượt riêng ở thời điểm khác nhau chia cho nhau.

| Vòng | Healthy trước → sau | Tỷ lệ | Có straggler trước → sau | Tỷ lệ |
|---:|---:|---:|---:|---:|
| 1 | 212,30 → 236,85 | 1,116 | 53,60 → 210,55 | 3,928 |
| 2 | 234,40 → 245,05 | 1,045 | 50,80 → 206,95 | 4,074 |
| 3 | 221,70 → 240,10 | 1,083 | 54,80 → 207,90 | 3,794 |
| 4 | 238,00 → 246,30 | 1,035 | 54,95 → 190,25 | 3,462 |
| **Median** | **228,05 → 242,575** | **1,064** | **54,20 → 207,425** | **3,861** |

Nếu bỏ cặp healthy đầu để giảm ảnh hưởng warmup không cân bằng, median tỷ lệ ba cặp còn
lại là **1,045**, vẫn cùng chiều nhưng nhỏ hơn. Không xem mức tăng healthy là bảo đảm cố định.
Cả bốn cặp tail đều tăng 3,46–4,07 lần. Bản mới giữ khoảng 85,5% median công suất healthy
trong mô hình straggler này; bản cũ giữ khoảng 23,8%.

| Chỉ số median khi có straggler | ADR-029 | ADR-030 |
|---|---:|---:|
| Tỷ lệ thời gian RPC slot bận trong cửa sổ | 31,9% | **92,1%** |
| Slot-giây rảnh trong lúc vẫn có việc chưa bắt đầu RPC | 109,00 | **12,67** |

Một cửa sổ có 8 × 20 = 160 slot-giây. Kết quả phù hợp với cơ chế dự kiến: RPC chậm vẫn
chiếm slot của nó, nhưng các slot còn lại được bổ sung công việc. Không tăng thread để đạt số này.

## 2. Tải mở và độ trễ lan sang request khác

Latency dưới đây là **toàn bộ cohort, kể cả drain**, theo ms. Backlog là số row đã commit nhưng
chưa ACK tại cuối cửa sổ 20 giây, không phải số lỗi hay số row mất.

| Chế độ / đầu vào mục tiêu | ACK/s trước → sau | p95 trước → sau | p99 trước → sau | Backlog trước → sau |
|---|---:|---:|---:|---:|
| Healthy / 160 | 159,25 → 159,10 | 160 → 179 | 209 → 225 | 14 → 16 |
| Straggler / 40 | 39,95 → 39,90 | 3.231 → 362 | 3.995 → 533 | 1 → 2 |
| Straggler / 120 | 49,50 → 117,85 | 30.811 → 443 | 32.977 → 511 | 1.399 → 41 |
| Straggler / 160 | 45,05 → 156,80 | 55.234 → 515 | 56.143 → 750 | 2.298 → 63 |

Ở healthy 160, cả hai nhận gần 160 commit/s; latency bản mới cao hơn nhẹ trong một cửa sổ
(p99 +16 ms). Phép đo này chưa chứng minh giảm latency healthy. Khi có straggler, ngay cả
ở mức 40/s mà cả hai theo kịp, p99 giảm từ khoảng 4 giây còn 0,53 giây.

Tại 160/s có straggler, producer của cả hai commit **159,95/s**, elapsed khoảng 20,00s,
nên chênh lệch không đến từ việc bản mới được đưa ít tải hơn. p99 của **row không inject**
giảm **56.144 → 634 ms**. Tại 40/s, p99 của nhóm này là **3.995 → 395 ms**: lợi ích có ở
công việc độc lập, không chỉ ở chính lời gọi được giữ. Đúng 1% hold có thể nằm trên p99
nearest-rank; các hold 1–3 giây và giá trị max vẫn được giữ trong CSV/summary.

**Cửa sổ 80/s của bản mới không đạt đầu vào dự kiến:** chỉ 65,45 commit/s trong cửa sổ,
producer cần 23,37s để gửi đủ 1.600 row, enqueue lateness p99 khoảng 5,20s. ACK/s là 64,65,
nhưng không dùng số đó để kết luận công suất ở 80/s hoặc tính tỷ lệ so với baseline 80/s.
Không xác định được nguyên nhân host/DB/generator từ phép đo này. Giữ nguyên dữ liệu của
cả hai bản trong evidence; bảng so sánh trên dùng các cửa sổ có đầu vào theo kịp mục tiêu.
Hai cửa sổ 120/s commit lần lượt 119,45 và 119,90/s.

## 3. Chi phí và thay đổi implementation

| Transaction dispatcher / thao tác, median trên toàn cohort kể cả drain | ADR-029 | ADR-030 | Thay đổi |
|---|---:|---:|---:|
| Healthy | 0,1426 | 0,1547 | **+8,5%** |
| Straggler | 0,1579 | 0,2093 | **+32,6%** |

Rolling refill có thêm claim nhỏ và SQL exclusion. ACK transaction/thao tác ở healthy giảm
0,1325 → 0,1191; ở tail gần như không đổi (0,1474 → 0,1462), nhưng tổng transaction/thao tác
tăng như bảng. Cần dự trù năng lực PostgreSQL khi tăng replica; không suy ra rằng tối ưu này
giảm mọi loại tải DB. Chi phí này đổi lấy khả năng sử dụng công suất RPC trong tình huống đo.

Production chỉ thay hai file:

- `WorkflowDispatcher`: hai cửa sổ giới hạn; refill ở nửa dung lượng; poll partial/empty theo
  interval; luân phiên start/message; giữ target retry qua idle pass; theo dõi cả RPC mất lease
  cho tới khi trả; gauge `order.workflow.dispatch.claimed`.
- `WorkflowOutboxStore`: overload claim có exclusion cho dispatch ID/target đang theo dõi.
  ACK/renew vẫn cùng SQL fencing owner + attempts; caller ba tham số giữ semantics cũ.

Pool vẫn 8, ACK 50/20ms, lease 30s; không đổi schema, contract, workflow, dependency hay
business idempotency. Xem [diff production](./order-dispatcher-rolling-evidence-2026-10-21/production-change.diff)
và [ADR-030](../order/decisions/ADR-030-bounded-rolling-workflow-dispatch.md).

## 4. Kiểm chứng chức năng và nguồn dữ liệu

- Suite Order cuối: **131 test, 0 failure, 0 error, 1 benchmark opt-in skip**; benchmark
  riêng chạy thành công, không skip. PostgreSQL test dùng DB riêng.
- 7 test mới: 5 rolling scheduler test và 2 SQL exclusion test. Giữ toàn bộ test cũ về
  ACK batching, retry, hai owner, rollback/reclaim, stale generation, renewal và shutdown.
- Một lần chạy suite đã bắt race shutdown: completion bị ngắt có thể bị phân loại thành
  retry trong lúc shutdown. Đã thêm kiểm tra interruption khi thu completion; kết quả chưa
  rõ giữ lease để replay. Suite cuối và 18 dispatcher unit test đều xanh.
- Source hash của **9 file benchmark ghi nhận** khớp file hiện tại. Fixture đảo lại đúng các
  thay đổi tên/package/annotation cho hash dispatcher trước sửa `E43325DE…ECC3B5`; store
  trước sửa `894B5DB0…ADAED7`. [Proof và source gốc](./order-dispatcher-rolling-evidence-2026-10-21/baseline-proof.json).

Lượt chính: `20261021-194540`, đo ngày 21/10/2026 Asia/Bangkok, Maven hoàn tất 20:02.
[Evidence](./order-dispatcher-rolling-evidence-2026-10-21/README.md) gồm:

- [Summary 26 scenario](./order-dispatcher-rolling-evidence-2026-10-21/paired/summary.json),
  [so sánh tính từ CSV](./order-dispatcher-rolling-evidence-2026-10-21/paired/rolling-comparison.json),
  [verification 97.300 thao tác](./order-dispatcher-rolling-evidence-2026-10-21/verification.txt).
- CSV `.gz` từng row/transaction, metadata môi trường/image/source hash, resource samples,
  log Maven/container, snapshot source và [log suite cuối](./order-dispatcher-rolling-evidence-2026-10-21/validation/order-suite-final.txt).

Hai pilot được giữ riêng và **không gộp vào các số so sánh trên**:

1. `20261021-192612`: đo source hiện tại trước sửa, cửa sổ 30s. Healthy saturation 206,93/s,
   tail 50/s; healthy 160 đạt 158,83 ACK/s, tail 160 chỉ 40,03 ACK/s. Dừng sau bốn scenario
   hoàn tất để đổi mức tải và tăng drain allowance từ 120 lên 600s; không chờ mức 240/320
   tạo queue dài vượt giới hạn drain cũ.
2. `20261021-194048`: dừng khi independent verifier phát hiện transaction list tiếp tục
   nhận empty poll trong lúc xuất CSV. Sửa harness bằng stop/join dispatcher sau drain
   trước snapshot, rồi chạy lại toàn bộ lượt chính. Không chỉnh số raw để che mismatch.

## Tái hiện

```powershell
./scripts/ci/order-dispatch-bench.ps1 -Seconds 20 -Variant parallel -Profile rolling-paired
py loadtest/order-dispatch-bench/analyze.py loadtest/order-dispatch-bench/results/<timestamp>
py loadtest/order-dispatch-bench/rolling_compare.py loadtest/order-dispatch-bench/results/<timestamp>
```

Xem thêm [harness README](../../loadtest/order-dispatch-bench/README.md). Variant `parallel` là
production hiện tại; `adr029` là fixture đóng băng. `environment.variant` ghi CLI selection ban
đầu, còn `summary[].variant` ghi implementation thực sự dùng trong từng cửa sổ.

## Giới hạn khi diễn giải

- Một máy và một dispatcher; cửa sổ 20 giây có nhiễu host/Temporal. Số chính là tỷ lệ từng cặp
  liền nhau và median của bốn cặp; chưa có soak test hoặc benchmark nhiều replica.
- Warmup 500 start chạy bản mới, nên JIT giữa hai dispatcher chưa được warm cân bằng trước cặp
  healthy đầu. Báo cáo giữ cả bốn cặp và đối chiếu thêm khi bỏ cặp đầu; không xem chênh lệch
  healthy nhỏ là một bảo đảm cố định. Các cặp sau đã chạy cả hai implementation.
- Saturated cố tình giữ backlog khoảng 1.000, nên latency lớn ở đó có cả thời gian chờ queue.
  Dùng tải mở để đánh giá khả năng theo kịp một mức đầu vào và độ trễ của request thông thường.
- API/schema/workflow/business idempotency không đổi. Không chứng minh exactly-once transport;
  mất ACK/lease vẫn có thể replay. Ordering vẫn theo coordinator, không là global guarantee.
- Coordinator vẫn có thể chậm ở DB/closed-target resolver; một target nóng vẫn tuần tự và có
  thể chiếm buffer. Tất cả 8 RPC cùng chậm thì scheduler không tạo thêm công suất phía Temporal.
- Claim thường xuyên hơn và SQL exclusion có thể tăng transaction/thao tác. Kết quả là hiệu
  quả gộp của scheduler, bounded refill và exclusion, chưa có ablation từng thành phần.
- Không chuyển ops/s này thành đơn/s hoặc dùng làm cam kết dung lượng production.
