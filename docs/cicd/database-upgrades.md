# Nâng cấp dữ liệu PostgreSQL trong cùng database

GitOps chạy migration hook trước khi cập nhật các Deployment. Hãy kiểm thử SQL của
binary đang phục vụ trên schema sau migration. Dùng version mới cho mỗi thay đổi.
CI kiểm tra cài mới, nâng cấp trên fixture lịch sử và từ chối sửa hoặc xóa file
migration `up` đã tồn tại ở commit gốc.

## Xác minh database hiện hữu

Thực hiện trên bản sao có cùng role, search path và migration history với môi trường đích.

| Service | Kiểm tra | Khi cần xử lý riêng |
|---|---|---|
| Product | Đọc `version, script, checksum, success` từ `flyway_schema_history` trong schema Flyway. | Runner dừng nếu thấy `V1__initial_schema.sql`, `V2__add_outbox_partition_index.sql` hoặc `V3__add_debezium_metadata.sql`. Cần ánh xạ khóa và dữ liệu catalog cũ sang schema mới rồi đối soát trên bản sao. |
| User | Đọc `version, dirty` từ lịch sử golang-migrate. Kiểm tra `public.user_profiles`, `public.user_preferences` và `"user".user_preferences.revision`. | Runner dừng trước khi chạy migrate nếu còn bảng cũ trong `public`. Sau migrate, runner kiểm tra schema đích kể cả khi công cụ báo `no change`. Chuẩn bị và đối soát profile, địa chỉ, preferences và consent trước khi chạy binary mới. |

Lịch sử Product/User tái sử dụng số version với schema khác nhau. Lưu lại lịch sử
và snapshot để xác minh đường nâng cấp. Sửa checksum, force version hoặc reset volume
không chuyển đổi dữ liệu.

## Release còn writer dùng schema cũ

Order V2, Notification 004, Product tombstone V2 và Promotion V2 có thay đổi không
tương thích với writer cũ. Runner chặn khi gặp bảng đã tồn tại nhưng thiếu cột đánh
dấu chuyển đổi. User `0002` cũng yêu cầu dừng bản cũ nếu mặc định marketing vẫn là
`true`, vì bản cũ còn ghi `true` trực tiếp khi tạo preferences. Database cài mới và database đã qua mốc chuyển vẫn chạy bình thường.

Nếu gặp nhánh bảo trì, diễn tập trên bản sao và kiểm tra khôi phục snapshot. Dừng API,
consumer, worker và job định kỳ còn dùng schema cũ. Ngăn controller khởi chạy lại
các writer đó. Chạy một migration Job riêng với đúng image, owner, secret và TLS
của môi trường. Chỉ trên Job đó, đặt `MIGRATION_LEGACY_WRITERS_QUIESCED=true` sau khi
xác nhận mọi writer cũ đã dừng. Cờ này ghi nhận xác nhận của người vận hành.

Kiểm tra dữ liệu rồi tiếp tục full sync. Với Order V2, kiểm tra đơn `DELIVERED` lịch sử
và luồng xác nhận giao hàng mới. Với Notification, đối chiếu `notification_delivery.source`
với request và thử tạo delivery. Giữ snapshot để phục hồi và tránh chạy lại binary
không tương thích với schema đã chuyển.

## Review V6

Trigger trên outbox điền timestamp cho writer cũ trong cùng transaction với lần sửa.
Sau Flyway, Job thu thập bằng chứng, điền dữ liệu theo lô và đối soát trước Deployment
wave 0. Review đã sửa mà thiếu bằng chứng hoặc có nhiều timestamp lịch sử vẫn để
`NULL` theo hợp đồng API hiện có.

- Xem `phase`, `last_event_id`, `last_review_id`, `repaired`, `unresolved` và `conflicts`
  trong `review.content_edit_backfill_progress`. Checkpoint và dữ liệu commit cùng nhau.
- Mặc định 500 dòng mỗi lô, nghỉ 100 ms sau commit. Điều chỉnh
  `MIGRATION_REVIEW_BATCH_SIZE` và `MIGRATION_REVIEW_BATCH_DELAY_MS` theo độ trễ API,
  I/O và replica lag. Lỗi lock, deadlock hoặc timeout được thử lại với lô nhỏ hơn.
  Nếu Job hết hạn, chạy lại cùng image để tiếp tục từ checkpoint.
- Nếu `conflicts > 0`, đối chiếu `review.content_edit_backfill_evidence` với
  `review.reviews` theo review ID. Sau khi xử lý dữ liệu dựa trên bằng chứng, dừng
  các Job migration của Review. Trong một transaction, truncate evidence và
  thay dòng progress bằng dòng mặc định của V6. Chạy lại runner để đối soát.
- Database chưa qua V4 vẫn phải chạy backfill lịch sử của V4 trong một transaction.
  Runner giới hạn thời gian chờ khóa cho Flyway của Review. Đo lock và thời gian V4
  trên bản sao trước khi chuyển database đó.

## Kiểm chứng release

Chạy `python scripts/cd/test_migrations.py --image <candidate> --previous-image <previous>`.
Cờ `--compatibility-only` chạy riêng fixture nâng cấp. Trên staging, kiểm tra writer cũ
và reader mới trong cùng đợt rollout. Khi thay đổi cần backfill, đối soát trước khi bật
reader mới. Tiếp tục giữ cột cũ đồng bộ trong khoảng rollback rồi mới dừng ghi và xóa
nó ở release sau.

## Ma trận kiểm thử nâng cấp trong CI

Mỗi service có migration PostgreSQL trong GitOps catalog phải có một fixture.
Fixture tạo schema ở mốc bắt đầu, nạp dữ liệu mẫu, rồi chạy image migration
ứng viên bằng role chủ database không có quyền superuser. Báo cáo
`migration-tests.json` ghi mốc đầu, mốc đích và loại kiểm thử cho từng service.

| Service | Mốc kiểm thử | Điều được kiểm tra |
|---|---|---|
| Auth | 0001 → 0001 | Chạy lại trên database đã có tài khoản và role. Tài khoản vẫn đọc và cập nhật được. Hiện chỉ có migration baseline. |
| Inventory | V6 → V9 | Giữ dữ liệu đăng ký, thu hồi và tác vụ readiness cũ. Tác vụ hiện có chưa có claim và index mới sẵn sàng. |
| Notification | 003 → 006 | Chặn khi chưa xác nhận dừng writer cũ. Giữ nguồn của delivery, hàng rào phiên bản marketing và sự kiện outbox cũ. |
| Order | V1 → V8 | Chặn khi chưa xác nhận dừng writer cũ. Giữ thời điểm và tham chiếu giao hàng, đồng thời đánh dấu bản ghi lịch sử. |
| Payment | V2 → V5 | Giữ tổng đối soát dương, chấp nhận tiền hoàn hoặc phí âm và replay được sự kiện outbox cũ bằng quyền chủ database. |
| Product | V1 catalog → V4 | Chặn khi chưa xác nhận dừng writer cũ. Chuyển markdown hết hạn thành tombstone và giữ rule còn hoạt động. |
| Promotion | V1 → V6 | Chặn khi chưa xác nhận dừng writer cũ. Receipt cũ vẫn cập nhật được, receipt mới cần bằng chứng hợp lệ và sự kiện outbox cũ có thể replay. |
| Review | V5 → V6 | Câu SQL của writer cũ vẫn điền được timestamp qua outbox. Backfill tiếp tục sau rollback và đối soát trước rollout. |
| User | 0001 → 0003 | Chặn khi chưa xác nhận dừng writer cũ. Tắt marketing khi dữ liệu cho thấy giá trị mặc định cũ, giữ hàng đã được cập nhật và kiểm tra revision. |

CI còn kiểm tra các đường phải dừng của Product/User lịch sử, lock timeout và
xung đột backfill của Review. Ma trận ghi các mốc có fixture đại diện. Những hàng
kiểm tra rolling dùng câu SQL đại diện của writer hoặc reader. Xác minh hai
phiên bản ứng dụng chạy song song trên staging trước khi rollout thật.

Khi thêm migration, cập nhật fixture của service trong
`scripts/cd/migration_compatibility.py` để kiểm tra dữ liệu liên quan và nâng
mốc đích. Suite thất bại nếu service trong catalog thiếu fixture hoặc migration
trên fixture không đạt mốc đích đã khai báo. Khi thêm service có migration,
đăng ký cả GitOps catalog, migration runner và fixture. Với thay đổi không tương
thích, fixture phải kiểm tra lệnh nâng cấp bị chặn trước khi xác nhận dừng writer.
