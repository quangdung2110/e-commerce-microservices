# Inventory outbox verification — 30/11/2026

Nhánh triển khai `codex/inventory-incremental-verification` thay kiểm chứng quét lại Kafka mỗi batch bằng
consumer liên tục với checkpoint và bằng chứng bền vững. Một triệu event được kiểm chứng trong
250.38 giây; restart chỉ đọc 1.000 record mới. Kết quả local này xác nhận hành vi tiếp tục từ
checkpoint, không xác lập công suất production hay thời gian hoàn thành nghiệp vụ của Order/Search.

## Cách đo

```bash
python scripts/ops/tests/verify_incremental_outbox.py --million --suite
```

Runner tạo PostgreSQL 16.15 (`postgres:16-alpine`) và Kafka (`confluentinc/cp-kafka:7.5.0`) riêng, port chỉ bind
loopback, không dùng Compose/kind đang chạy; tự dọn container và anonymous volume sau kiểm tra. JDK 21.0.12.1,
Spring Boot 4.0.9 và kafka-clients 4.1.2. Maven test JVM giới hạn heap 512 MiB; Kafka container 1 GiB/heap 512 MiB,
PostgreSQL container 768 MiB. Không giới hạn CPU riêng, các tiến trình chia sẻ máy Windows/Docker Desktop.

Fixture ghi một triệu source row rồi produce Kafka bằng producer riêng, payload JSON nhỏ gồm ID, type, sequence,
data. Topic stock có 4 partition có tải; topic order có 4 partition rỗng. Verifier assign tổng cộng 8 partition.
Đồng hồ bắt đầu trước khi khởi động verifier, kết thúc sau khi bắt kịp và shutdown; không tính tạo fixture, nạp source
hay produce ban đầu. Không chạy API/Order/Search đồng thời trong khoảng đo. Benchmark này không đi qua Debezium;
drill sáu connector riêng kiểm tra đường Debezium thực.

## Kết quả

| Chỉ số | Giá trị |
|---|---:|
| Event bootstrap được đọc và kiểm chứng | 1,000,000 |
| Thời gian bootstrap | 250.38 s |
| Tốc độ trung bình trong fixture | 3994.00 event/s |
| Record đọc sau restart khi chỉ bổ sung 1.000 event | 1,000 |
| Evidence row còn lại khi bootstrap bắt kịp | 0 |
| Heap JVM test cao nhất lấy mẫu mỗi 100 ms trong bootstrap | 102.40 MiB |
| Heap JVM test tại cuối các kịch bản phục hồi | 55.79 MiB |
| WAL toàn PostgreSQL fixture phát sinh trong khoảng kiểm chứng | 681.37 MiB |
| Chênh lệch xact_commit của database trong khoảng kiểm chứng | 3,322 |

[Số liệu JSON gốc](inventory-outbox-verification-2026-11-30.json). Heap là toàn bộ JVM test, không phải RSS, native
memory hay RAM của riêng verifier. xact_commit là số liệu PostgreSQL thống kê gần đúng, gồm các truy vấn kiểm tra
và công việc nền. WAL lấy bằng chênh lệch pg_current_wal_insert_lsn trước/sau bootstrap, có thể gồm autovacuum và
full-page images; không bao gồm nạp source ban đầu. Không suy ra WAL/event cố định từ một lượt đo này.

Một snapshot `docker stats` tại watermark 460.001 ghi nhận PostgreSQL khoảng 72% CPU và 499 MiB RAM
trong limit 768 MiB; Kafka khoảng 3% CPU và 449 MiB RAM trong limit 1 GiB. Đây là mẫu tại một thời điểm,
không phải CPU trung bình/đỉnh của cả lượt đo hay bằng chứng về dư địa khi có tải nghiệp vụ.

## Tính đúng và kiểm tra lỗi

Bộ Maven đầy đủ: **98 test, 0 failure, 0 error, 0 skipped**, có PostgreSQL và Kafka thật. Các assertion bao gồm:

- Đọc đúng một triệu record, watermark bắt kịp và evidence đã gộp được thu gọn.
- Restart từ checkpoint; thêm 1.000 event thì chỉ đọc 1.000 record.
- Thiếu event ở giữa giữ watermark, evidence phía sau còn bền vững; replay gửi đúng một event thiếu, retry không gửi lại.
- CLI từ chối replay khi thiếu xác nhận phối hợp và từ chối reset checkpoint khi lease còn hiệu lực.
- Kafka retention vượt checkpoint làm verifier dừng và giữ checkpoint; xác nhận mất lịch sử không đổi watermark,
  sau đó verifier bắt kịp và replay bù được source chưa xác minh.
- Topic bị tạo lại bị phát hiện qua identity, không tự reset offset.
- Lease takeover và reacquire cùng owner đều fencing token cũ; conflict hoặc lỗi database cuối batch rollback
  bằng chứng, watermark và checkpoint cùng nhau.
- Prefix lớn được gộp tối đa 10.000 source row mỗi transaction; khoảng trống sequence hợp lệ không làm kẹt watermark.
- Cảnh báo thiếu lịch sử bootstrap kết thúc khi phạm vi bootstrap đã xác minh, không bật lại vì event mới thông thường.
- Cấu hình SASL của Compose được đọc đúng; mounted TLS properties được ưu tiên, auto-commit luôn bị tắt.

Drill `verify_outbox_relay.py` với jar hiện tại và sáu connector Debezium 3.0.0.Final cũng qua:
heartbeat xác nhận WAL khi outbox idle, replay phần thiếu/retry an toàn, header của CDC gốc khớp và
payload xung đột giữ nguyên watermark. Fixture dọn cả container, anonymous volume và network.

Prometheus rule tests, 12 operations tests, Compose config, generator consistency và render Kustomize services/infra
đều qua. Kustomize dùng `--load-restrictor=LoadRestrictionsNone` vì repo lấy file cấu hình từ ngoài thư mục kustomization.

## Chi phí vận hành và rollout

Giữ batch mặc định 500 record, fetch budget 8 MiB, source payload tối đa 16 MiB/transaction. Không tăng batch chỉ để
làm đẹp benchmark. Lease 30 giây, idle heartbeat/commit tối đa mỗi 5 giây; metadata refresh 20 giây, giữ kết nối Kafka
liên tục. Một owner assign mọi partition; các replica khác standby, không tăng throughput bằng thêm replica hiện tại.

Ghi bằng chứng/checkpoint tạo thêm WAL đáng kể (681 MiB trong lượt bootstrap này).
Trước rollout thực, cần đo tốc độ WAL cùng tải nghiệp vụ và các database khác, kiểm tra CPU/database pool, dung lượng
cho source/evidence và headroom slot; không coi checkpoint là thao tác miễn phí. Giới hạn WAL, write guard và
điều kiện retention cũ được giữ nguyên. Evidence chứa sequence/ID, không sao chép payload; DELETE thu gọn không
đồng nghĩa PostgreSQL lập tức trả toàn bộ dung lượng file về filesystem.

Áp dụng migration V6 và quyền Kafka trước, rollout verifier, theo dõi bootstrap đến khi bắt kịp rồi mới dựa vào
cleanup. Alertmanager local vẫn cần receiver vận hành phù hợp nếu muốn paging bên ngoài. Mã/config đã được kiểm
tra trong fixture; chưa rollout stack chính hoặc staging. Chưa đo payload lớn, sustained live traffic hoặc nghiệp vụ
Order/Search đồng thời. Watermark chỉ chứng minh event đã được quan sát trên Kafka, không chứng minh nghiệp vụ
hoàn tất và không bảo đảm Kafka giữ record mãi. Consumer vẫn phải dedup khi replay.

Lệnh vận hành, xử lý lịch sử mất và giới hạn rebuild được mô tả trong
[runbook](../observability/runbook.md#inventory-outbox-verification-and-replay).


## Kiểm chứng dependency ngày 01/12/2026

Image scan trên PR phát hiện các phiên bản codec kéo theo Kafka client còn cũ. Inventory được ghim
`at.yawk.lz4:lz4-java:1.11.4` và `org.xerial.snappy:snappy-java:1.1.10.9`, đồng bộ với các service Kafka khác.
Chạy lại `verify_incremental_outbox.py --suite` đạt 98/98 test: fixture 5.000 record bootstrap dùng LZ4,
1.000 record bổ sung sau restart dùng Snappy; các kịch bản replay và mất lịch sử vẫn qua.
Số liệu một triệu event ở trên thuộc lượt đo ngày 30/11 với compression mặc định; không chạy lại benchmark
một triệu event trong bản cập nhật dependency này. Runner hiện tại dùng LZ4/Snappy để kiểm tra tương thích codec.
