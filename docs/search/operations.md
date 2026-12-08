---
doc_id: search-operations
service: search
scope: current
status: implemented
owners:
  - Search Service team
evidence:
  - java/services/search-service/src/main/resources/application.yml
  - java/services/search-service/src/main/java/com/ecommerce/search/common/SearchMetrics.java
  - java/services/search-service/src/main/java/com/ecommerce/search/worker
---

# Search Service — Vận hành

## Chính sách bộ lọc/discovery storefront (17/10/2026)

[ADR-028](./decisions/ADR-028-storefront-facet-discovery-policy.md) bổ sung `search.storefront` trong `application.yml`:

```yaml
search:
  storefront:
    common-facets: [thuong-hieu, mau-sac]
    category-facets:
      laptop: [ram, o-cung]
      nha-thong-minh: [do-phan-giai, dung-luong-luu-tru, cong-suat, anh-sang, tram-sac]
    excluded-product-ids: []
    excluded-category-ids: []
```

Đây là đoạn cấu hình minh họa; file runtime có đủ 8 nhóm danh mục. Common đứng trước, rồi các mã riêng theo đúng thứ tự. Category con thừa kế policy tổ tiên gần nhất nếu chưa có cấu hình riêng. Category lookup lỗi chỉ trả facet chung. Việc không quảng bá một facet không chặn opaque token hợp lệ từ URL cũ.

Hai biến `SEARCH_STOREFRONT_EXCLUDED_PRODUCT_IDS` / `SEARCH_STOREFRONT_EXCLUDED_CATEGORY_IDS` nhận danh sách ID cách nhau bằng dấu phẩy. Service mặc định không loại ID nào; compose local khai báo các fixture đã kiểm chứng của workspace này. Với catalog mới phải cập nhật ID của môi trường, không sao chép ID local sang production. Fixture mới phải được đăng ký tường minh. Muốn thử discovery QA, dùng compose override đặt hai biến thành chuỗi trống; không sửa/xóa fixture. Đây không phải hàng rào phân quyền: chi tiết trực tiếp/admin/gRPC/history vẫn đọc canonical data.

Rollout cấu hình cùng giá trị trên mọi replica, bắt đầu lượt tìm kiếm mới. Không cần migration hay reindex cho policy. Category count hội tụ ở lần job tiếp theo; nguồn Product của suggestion rebuild dùng cùng visibility filters, và đọc suggestion đã có cũng loại ID nguồn trước limit. Khi loại cả nhánh category, thêm cả ID category con vào danh sách để loại category suggestion đã build từ trước. Thay thông số seed dùng Product API/ETag/CDC theo [runbook](../frontend/catalog-filter-fix-2026-10-17.md#chạy-lại-và-hoàn-nguyên).

> File này trả lời: “Search hỏng thì phát hiện và xử lý thế nào?”

## 1. SLO và SLI

| SLI | Cách đo | Mục tiêu |
|---|---|---|
| Availability của API đọc | Tỉ lệ response không phải 5xx | TBD |
| Latency search | Phân vị của `http_server_requests_seconds` theo endpoint | TBD |
| Latency suggest | Như trên, tách riêng vì ngân sách chặt hơn nhiều | TBD |
| Freshness catalog | `catalog_indexed_at` trừ CloudEvent `time` | TBD |
| Freshness availability | `availability_indexed_at` trừ `availability_observed_at` | TBD |
| Consumer lag | Lag theo topic và partition | TBD |
| Tỉ lệ lỗi indexing | `search_indexing_total{status="fail"}` chia tổng | TBD |

Ngưỡng cụ thể và error budget để `TBD` cho tới khi có số liệu production. Không
mô tả service là “nhanh” hay “sẵn sàng cao” khi chưa có số đo.

Yêu cầu định lượng duy nhất đã chốt ở mức thiết kế là ngân sách timeout phía
client của Search: 5s cho truy vấn sản phẩm, 2s cho suggest, và mức dài hơn cho
`_update_by_query` diện rộng vì đó là thao tác batch.

## 2. Health endpoints

- **Liveness:** tiến trình còn sống. Không kiểm tra dependency, để một sự cố
  Elasticsearch không gây restart hàng loạt.
- **Readiness:** chỉ `UP` khi Elasticsearch dùng được, Kafka listener đang chạy và `product_cards` khớp SKU generation (ADR-029). Elasticsearch không dùng được nghĩa là instance không phục vụ
  được truy vấn nào, nên phải bị rút khỏi traffic.
- **Startup:** cho phép thời gian khởi động dài hơn khi cluster đang khởi động
  cùng lúc.

Instance phải bị rút khỏi traffic khi mất kết nối Elasticsearch kéo dài, không
phải khi consumer lag cao — lag không ảnh hưởng khả năng phục vụ đọc.

## 3. Configuration

`spring.kafka.listener.concurrency` đặt số consumer cho mỗi listener trong một replica Search. Khi kiểm tra hiệu lực, xem assignment theo topic và partition của group `search-indexer`. Mỗi partition chỉ được một consumer trong group xử lý, nên topic một partition chỉ dùng được một consumer. Khi một batch gọi `nack`, các partition cùng được gán cho consumer đó chờ qua lần retry. [Kết quả kiểm chứng Search](../performance/search-kafka-concurrency-2026-12-03.md)

| Nhóm | Nội dung | Bắt buộc | Secret | Cần restart |
|---|---|---|---|---|
| Elasticsearch | URI cluster, credential, connection/socket timeout | Có | Credential: có | Có |
| Kafka | Bootstrap server, credential, `group.id`, `auto.offset.reset`, `max.poll.records`, concurrency, stock-v1 topic | Có | Credential: có | Có |
| Alias | Tên read/write alias cho ba index | Có | Không | Có |
| Ngân sách truy vấn | Timeout cho search, suggest và `_update_by_query` | Có | Không | Không, nếu cấu hình động |
| Bulk và throttle | `bulk_max_actions`, `bulk_max_bytes`, `bulk_max_in_flight`, `bulk_requests_per_second`, policy backoff/jitter và ngưỡng hạ/tăng tốc cho job `_bulk`; `requests_per_second` cho ES task API diện rộng như `_update_by_query`/`_delete_by_query` | Có | Không | Không, nếu cấu hình động |
| Pagination | `size` mặc định và tối đa | Có | Không | Không |
| Lịch job | Cron cho rebuild suggestion, recompute count, purge tombstone | Có | Không | Có |
| Suggestion rebuild | `suggestion_min_docs`, ratio tối thiểu với version trước (`0.80`), hot prefix, PIT keep-alive, lease/renewal và retention rollback | Có | Không | Không, nếu cấu hình động |
| Cửa sổ tombstone | `search.tombstone.protection-window`, mặc định `45d`: thời gian giữ tombstone trước khi purge. Phải lớn hơn thời gian dài nhất một record đã consume còn nằm trên broker = retention dài nhất (30 ngày, `t.inventory.stock.events.v1`) + `segment.ms` (mặc định 7 ngày) + biên; khi retention hoặc `segment.ms` của topic đổi phải nâng cửa sổ cùng lúc ([ADR-022](./decisions/ADR-022-post-implementation-audit-corrections.md)) | Có | Không | Không |
| Thumbnail | CDN base URL (`CDN_BASE_URL`, mặc định `https://cdn.local`) và URL placeholder (`THUMBNAIL_PLACEHOLDER_URL`) dùng để dựng `thumbnail_url` = base + `/` + `thumbnail_storage_key` percent-encode từng segment. Base phải là URL http(s) tuyệt đối **không có `/` cuối** — service không khởi động nếu sai — và bằng `PDP_MEDIA_CDN_BASE_URL`/`CART_MEDIA_CDN_BASE_URL`/`CHECKOUT_MEDIA_CDN_BASE_URL`, vốn dựng URL cùng cách, để thẻ sản phẩm, PDP, giỏ hàng và checkout trỏ cùng file; local là bucket MinIO `product-media` qua `http://localhost:8088/media` | Có | Không | Có |
| Consumer retry | `search.consumer.retry-backoff` (5s): nghỉ trước khi giao lại một batch bị `nack` | Có | Không | Không |
| Vòng đời reindex | `search.lifecycle.*`: `lease-duration` 2m, `lease-renew-interval` 30s, `watchdog-interval` 30s, `max-resume-attempts` 3, `control-debounce` 2m, `control-auto-start` true, `precondition-enabled` true, `min-free-disk-ratio` 1.5, `old-index-retention` 24h, `cleanup-cron` hằng giờ, `cleanup-enabled` true | Có | Không | Có |
| Kiểm tra cutover | `search.verify.*`: `enabled`, `sample-size-per-bucket` (100 → mẫu 200 SKU), `hot-queries` (danh sách `q` phải có hit trên index mới nếu index hiện hành có) | Có | Không | Có |
| HTTP server | `server.max-http-request-header-size` 40KB, để một request hợp lệ ở cận trên của OpenAPI (cursor 16384, 50 filter × 256, q 256) không bị Tomcat cắt; Gateway/ingress phía trước phải cho phép cỡ tương đương | Có | Không | Có |
| Export nội bộ | Base URL của Product/Inventory/Review export, timeout, cờ bật export Review, `availability_snapshot_max_sessions` và `rating_export_max_sessions` (đều mặc định `2`) | Có | Không | Có |
| CORS | Danh sách origin được phép | Có | Không | Có |

Giá trị mặc định thực tế phải được đọc từ cấu hình runtime khi tài liệu được xác
minh; không ghi giá trị secret hoặc tên secret vào tài liệu này.

## 4. Observability

**Metrics tối thiểu**

| Metric | Loại | Label an toàn |
|---|---|---|
| `http_server_requests_seconds` | histogram | `uri`, `method`, `status` |
| `es_query_duration_seconds` | histogram | `index`, `query_type` |
| `kafka_consumer_fetch_manager_records_lag_max` (và `..._records_lag{topic,partition}` khi partition đã được fetch) | gauge | `client_id` (và `topic`, `partition`); metric chuẩn của Kafka client do `MicrometerConsumerListener` gắn vào, không phải metric Search tự đặt |
| `search_indexing_total` | counter | `topic`, `event_type`, `status` (gồm `redelivery`: batch bị `nack`) |
| `search_indexing_lag_seconds` | histogram | `topic` |
| `search_event_ignored_total` | counter | `topic`, `event_type` |
| `search_document_missing_total` | counter | `topic`, `event_type` |
| `search_payload_invalid_total` | counter | `topic`, `event_type` |
| `search_category_enrichment_miss_total` | counter | `topic`, `event_type` |
| `search_zombie_update_blocked_total` | counter | `topic`, `event_type` |
| `search_indexing_total{status="guard_blocked"}` | counter | `topic`, `event_type` |
| `search_job_duration_seconds` | histogram | `job` |
| `search_reindex_state` | gauge | `phase` (`STARTED`, `BUILDING`, `CATCHING_UP`, `CUTOVER`, `COMPLETED`, `FAILED`, `SUPERSEDED`, `CANCELLED`, `ROLLED_BACK`); đúng một phase bằng 1 |
| `search_reindex_lifecycle_total` | counter | `kind`: `resumed`, `abandoned`, `cancelled`, `rolled_back`, `auto_started` |
| `search_reindex_cutover_check_total` | counter | `check`: `count_drift`, `sample_diff`, `smoke`; `outcome`: `ok`, `fail` |
| `search_index_cleanup_total` | counter | `template`: `products`, `categories`, `search_suggestions` |
| `search_category_snapshot_export_total`, `search_product_snapshot_export_total` | counter | `status` |
| `search_category_orphan_node_total` | counter | Không có |
| `search_inventory_availability_export_total` | counter | `status`: `ok`, `snapshot_session_expired`, `replay_window_expired`, `fail` |
| `search_inventory_availability_snapshot_age_seconds` | gauge | Không có |
| `search_inventory_snapshot_session_ttl_seconds` | gauge | Không có; thời gian còn lại của session đang page, để cảnh báo trước khi hết hạn |
| `search_inventory_readiness_total` | counter | `operation`, `status` |
| `search_review_snapshot_export_total` | counter | `status` |
| `search_review_snapshot_age_seconds` | gauge | Không có |
| `search_es_bulk_actions` | histogram | `job` |
| `search_es_bulk_bytes` | histogram | `job` |
| `search_es_bulk_in_flight` | gauge | `job` |
| `search_es_bulk_throttled_seconds` | counter | `job` |
| `search_es_bulk_retries_total` | counter | `job`, `reason` |

Không dùng `sku_id`, `product_id`, `category_id`, từ khóa tìm kiếm hay `user_id`
làm label: cardinality không kiểm soát được. Các identifier đó thuộc về log.

**Giới hạn đã biết của `search_zombie_update_blocked_total`.** Script canonical báo
hiệu cả hai trường hợp "revision cũ" và "document đang tombstone" bằng cùng một
`ctx.op = 'none'`, nên bulk response không phân biệt được. Implementation vì vậy
đếm cả hai vào `search_indexing_total{status="guard_blocked"}`. Muốn tách riêng
zombie, script phải phát tín hiệu khác nhau cho hai nhánh — đó là thay đổi
[`schema/scripts`](./schema/scripts/README.md) và phải đi kèm reindex.

**Log có cấu trúc.** Mỗi dòng log mang `request_id` cho đường đọc, hoặc `topic`,
`partition`, `offset`, `event_type`, `event_id` cho đường ghi. Log ở mức INFO
không chứa payload event đầy đủ.

**Tracing.** Hiện chỉ có tương quan bằng `request_id`. Trace phân tán là hạng mục
tương lai, cần khi muốn đo tách bạch thời gian trong Elasticsearch so với thời
gian trong ứng dụng.

## 5. Alerts

| Alert | Điều kiện | Severity | Owner | Runbook |
|---|---|---|---|---|
| Search API lỗi | Tỉ lệ 5xx vượt SLO trong cửa sổ quan sát | High | Search on-call | Dependency Elasticsearch |
| Elasticsearch không khỏe | Cluster không `green`, hoặc readiness fail | High | Search on-call | Elasticsearch outage |
| Consumer lag tăng | Lag vượt ngưỡng và tăng liên tục | High | Search on-call | Consumer lag |
| Freshness kém | Độ trễ indexing vượt ngưỡng | Medium | Search on-call | Consumer lag |
| Payload invalid tăng | `search_payload_invalid_total` tăng đột biến | Medium | Search + producer | Contract drift |
| Inventory `document_missing` | Bất kỳ availability event nào thiếu document | High | Search + Inventory | Readiness contract violation |
| Snapshot session hết hạn lặp lại | Tạo lại session vượt `availability_snapshot_max_sessions` trong một bootstrap hoặc reindex run | Medium | Search + Inventory | Lệch projection |
| Enrichment miss tăng | Vượt nền bình thường | Low | Search on-call | Lệch danh mục |
| Job không chạy | Job hằng ngày không hoàn thành đúng cửa sổ | Medium | Search on-call | Job thất bại |
| Reindex quá hạn | Run vượt giới hạn thời gian hoặc `FAILED` | Medium | Search on-call | Reindex |
| Reindex bị bỏ rơi | `search_reindex_lifecycle_total{kind="resumed"}` tăng, hoặc `kind="abandoned"` bất kỳ | Medium | Search on-call | Reindex thất bại |
| Cutover bị từ chối | `search_reindex_cutover_check_total{outcome="fail"}` tăng | Medium | Search on-call | Reindex thất bại |
| Batch bị giao lại liên tục | `search_indexing_total{status="redelivery"}` tăng đều trên cùng một topic | High | Search on-call (+ owner của topic nếu là `document_missing`) | Consumer lag, Lệch projection |
| Đĩa Elasticsearch | Vượt ngưỡng cảnh báo dung lượng | High | Platform | Dung lượng cluster |

Ngưỡng cụ thể là `TBD` cho tới khi có nền số liệu.

## 6. Failure modes

| Sự cố | Hành vi |
|---|---|
| Elasticsearch không sẵn sàng | Toàn bộ API đọc trả 503; readiness fail; mỗi batch bị `nack` và giao lại sau 5s (offset không commit, lag tăng), nên khi Elasticsearch trở lại không mất event |
| Cluster `yellow` | Vẫn phục vụ; cảnh báo; hoãn reindex |
| Đĩa gần đầy | Elasticsearch có thể chuyển index sang read-only; indexing dừng, đọc còn chạy; phải giải phóng dung lượng trước khi khôi phục ghi |
| Kafka không sẵn sàng | API đọc không ảnh hưởng; dữ liệu ngày càng cũ; consumer tự kết nối lại |
| Consumer lag cao | Dữ liệu cũ; tăng số instance tới trần partition; kiểm tra thao tác diện rộng đang chiếm băng thông ghi |
| Producer đổi schema | `search_payload_invalid_total` tăng; event bị bỏ qua; cần phối hợp với producer rồi reindex |
| Product export API lỗi | Chỉ ảnh hưởng reindex; traffic đọc bình thường |
| Inventory readiness API lỗi | Batch catalog bị `nack` và giao lại cho tới khi đăng ký thành công; Inventory chưa được publish SKU mới; dữ liệu hiện hữu tiếp tục phục vụ |
| `document_missing` khi apply availability | Vi phạm contract readiness: batch bị `nack` và giao lại, partition đó đứng lại cho tới khi document tồn tại hoặc owner sửa; không upsert |
| Inventory availability export lỗi | Reindex không được cutover; giữ alias cũ và phối hợp Inventory |
| Review rating snapshot export lỗi | Reindex không được cutover; giữ alias cũ và phối hợp Review |
| Process reindex chết giữa chừng | Lease `full-reindex` hết hạn sau tối đa 2 phút; watchdog của một replica resume run từ stage đã lưu (tối đa 3 lần) rồi `RUN_ABANDONED`; trigger không bị chặn vĩnh viễn |
| Index mới không qua kiểm tra cutover | Run `FAILED`, index mới bị xóa, alias giữ nguyên |
| Job singleton kẹt lock | Job bỏ chu kỳ tối đa tới khi lease hết hạn; số đếm và suggestion cũ dần |
| Deploy nhiều version song song | An toàn nếu mapping không đổi; đổi mapping bắt buộc đi qua reindex |

## 7. Degraded behavior

- Suggest lỗi thì chỉ mất dropdown gợi ý; API tìm kiếm chính vẫn phục vụ.
- Indexing dừng thì kết quả vẫn trả về, chỉ là dữ liệu cũ; đây là degrade chấp
  nhận được vì không luồng giao dịch nào phụ thuộc Search.
- `product_count` và suggestion cũ là degrade nhẹ, không cần khẩn cấp.
- Elasticsearch mất hoàn toàn thì không có fallback: Search không có store thứ hai
  ([ADR-001](./decisions/ADR-001-elasticsearch-only-store.md)). Frontend phải chịu
  được việc khu vực tìm kiếm không khả dụng.
- Không được phép fallback sang gọi Product hoặc Inventory để dựng kết quả tìm
  kiếm: sẽ đẩy tải đọc của buyer vào write store.
- Product Detail BFF quan sát outcome của Inventory Availability Read API và có runbook
  riêng; Search không là fallback availability store cho PDP.

## 8. Scaling và capacity

- API scale theo RPS và latency; stateless nên scale ngang tự do.
- Consumer scale tới trần là tổng số partition của năm topic; vượt trần thì instance
  thừa sẽ nhàn rỗi.
- Nút thắt đã biết: băng thông ghi của Elasticsearch khi có thao tác diện rộng,
  `cardinality` aggregation trên catalog lớn, và `track_total_hits` cho truy vấn
  rộng.
- Job singleton không scale ngang; cần giảm phạm vi hoặc chia lô nếu chậm.
- Sizing cluster theo quy mô catalog, mỗi shard giữ 10–50GB, heap tối đa 31GB, còn
  lại dành cho filesystem cache. Con số cụ thể phải được xác nhận bằng load test
  thay vì suy diễn.

## 9. Deployment và rollback

- Deploy service không kèm đổi mapping là rollout thường và rollback được bằng cách
  quay về image cũ.
- Đổi mapping **không bao giờ** đi cùng deploy: chạy `WF-SEARCH-009`, cutover alias,
  rồi mới rollout code phụ thuộc mapping mới nếu có.
- Code mới phải đọc được document do version cũ ghi và ngược lại trong suốt thời
  gian rollout.
- Rollback dữ liệu là alias swap ngược về index version trước (`POST /reindex-runs/{run_id}/rollback`, một lệnh
  `_aliases` atomic); index cũ được giữ 24 giờ sau cutover rồi bị `IndexCleanupJob` xóa.
- Đổi `group.id` của consumer sẽ đặt lại vị trí đọc; chỉ làm khi có chủ đích và
  hiểu rõ hệ quả với `auto.offset.reset`.

## 10. Runbooks

Reindex count drift ([ADR-026](./decisions/ADR-026-reindex-preserves-tombstones.md)): so `_count` với query
`{"term":{"is_deleted":false}}` trên current/candidate, không dùng tổng có tombstone làm catalog coverage.
Kiểm riêng deletion guard của cả Product/Category được chuyển nguyên revision/`deleted_at` vào candidate.
Scan timeout/shard lỗi, item failure hoặc live revision mâu thuẫn tombstone làm run fail; đọc log job
`reindex-tombstones` và giữ alias cũ. Không tăng ngưỡng 2% hoặc purge tombstone để ép cutover.

Mỗi runbook cần: triệu chứng, bước chẩn đoán chỉ đọc, cách khắc phục, cách xác
nhận đã phục hồi và người escalate. Bộ runbook bắt buộc:

| Runbook | Phạm vi |
|---|---|
| Consumer lag | Phân biệt Kafka chậm, Elasticsearch chậm hay thao tác diện rộng chiếm băng thông |
| Elasticsearch outage | Cluster đỏ, đĩa đầy, index bị chuyển read-only |
| Lệch projection | Availability `document_missing` là readiness violation: dừng ACK, xác minh registration/document, rồi bootstrap per-SKU availability + change feed. `SNAPSHOT_SESSION_EXPIRED` là nhánh khác hẳn: tạo session mới tại `W'` và page lại từ đầu, không đọc change feed từ `W` cũ; rating/enrichment xử lý theo nguồn |
| Contract drift | `search_payload_invalid_total` tăng sau khi producer deploy |
| Reindex thất bại | `GET /reindex-runs/{id}` đọc `failure.code`/`message`; run `FAILED` đã xóa index dở nên chỉ cần sửa nguyên nhân (export lỗi, kiểm tra cutover không đạt, hết hạn) rồi trigger lại; `REINDEX_PRECONDITION_FAILED` thì chờ cluster hồi phục; hủy run đang chạy bằng `POST .../cancellation`; rollback alias bằng `POST .../rollback` (chỉ trong 24 giờ sau cutover) |
| Reindex bị bỏ rơi | Run đứng yên không có tiến độ: lease `full-reindex` hết hạn sau ≤ 2 phút và watchdog resume; nếu `RUN_ABANDONED` thì đọc log của các lần resume để biết stage nào chết, sửa nguyên nhân rồi trigger lại |
| Rollback suggestion | Thủ công, không có API: `_aliases` gỡ `search_suggestions` khỏi index hiện hành và gắn vào rollback version (`search_suggestions_v<N-1>`, luôn được giữ); kiểm tra bằng `GET /suggestions` rồi chạy rebuild khi nguyên nhân đã sửa |
| Job thất bại | Chạy lại thủ công rebuild suggestion, recompute count, purge tombstone (chờ lịch kế tiếp; local profile `dev` chạy count mỗi 5 phút, suggestion mỗi 15 phút) |
| Zombie update | `search_zombie_update_blocked_total` tăng bất thường |

Các runbook trên là điểm xuất phát đã khớp với hành vi của code; chi tiết từng bước phải được bổ sung từ vận hành thực
tế.

## 11. Workers và scheduled jobs

| Worker/Job | Trigger | Concurrency | Idempotency | Chạy lại | Telemetry |
|---|---|---|---|---|---|
| Indexing worker | Kafka, liên tục | Theo partition | Guard theo nguồn | Bằng offset Kafka | Lag, tỉ lệ indexing, độ trễ |
| Full reindex job | `POST /reindex-runs`, hoặc tự động khi cây category đổi (request yên lặng 2 phút) | Singleton qua lease `full-reindex`, một run tại một thời điểm | Checkpoint stage và cursor ở mỗi trang | Watchdog resume run bị bỏ rơi (≤ 3 lần), hoặc chạy run mới | Tiến độ, pha, kết quả, `search_reindex_*` |
| Reindex watchdog / auto starter | Mỗi 30s, trên mọi replica | Lease quyết định replica hành động | Lease atomic | Chạy lại an toàn | `search_reindex_lifecycle_total` |
| Index cleanup | Hằng giờ | Singleton qua lease `index-cleanup` | Lọc theo marker `INDEX_RETIRED` và trạng thái hiện tại | Chạy lại an toàn | `search_index_cleanup_total` |
| Suggestions rebuilder | Hằng ngày, giờ thấp điểm | Singleton qua ES lease lock | Build index mới mỗi lần; source alias đổi hoặc validation fail thì không swap | Chạy lại an toàn bất cứ lúc nào | Số document, validation, lock, source generation, version/rollback |
| Category count recompute | Định kỳ | Singleton | Ghi giá trị tuyệt đối | Chạy lại an toàn | Thời lượng, số danh mục |
| Tombstone purger | Hằng ngày, giờ thấp điểm | Singleton | Lọc theo trạng thái hiện tại | Chạy lại an toàn | Số purge, tuổi tombstone |

Mọi job phải có throttle khi chạm Elasticsearch diện rộng và phải hủy được mà
không để lại trạng thái dở dang cần dọn tay. Với `_bulk`, throttle bắt buộc do client
enforce bằng giới hạn action/byte, rate và in-flight request; không được nhầm với
`requests_per_second`, vốn chỉ là tham số của một số ES task API. Khi cluster trả
429/503 hoặc timeout, job phải dừng dispatch mới, retry chunk hiện tại với backoff có
jitter và hạ tốc độ hiệu lực trước khi tăng dần lại sau các bulk thành công. Lịch chạy
mặc định nằm trong `application.yml`: suggestion 03:00 hằng ngày, purge tombstone 02:30 hằng ngày, recompute `product_count`
mỗi 4 giờ, dọn index hằng giờ. Profile `dev` (local) bật lại recompute (mỗi 5 phút) và rebuild suggestion (mỗi 15 phút) —
nếu không thì gợi ý và số đếm danh mục ở local luôn trống — và vẫn tắt purge.

## Product grouping and PIT rollout (ADR-020)

Mỗi request scan toàn tập Product khớp; mặc định product-scan-batch-size=500, max-matching-products=50000 và tổng query budget=5s. Không trả partial/approximate total_products. Budget timeout và shard failure trả SEARCH_TIMEOUT (504, ADR-022); vượt cap trả ELASTICSEARCH_UNAVAILABLE (503).

Cursor PIT keep-alive=2m, renew theo request; trang cuối/lỗi đóng context, bỏ dở tự expire. Theo dõi heap, open PIT, es_query_duration_seconds query_type=product_groups và latency/throughput. Benchmark trước khi tăng cap hoặc rollout catalog lớn. Không có result cache ứng dụng.

Benchmark đầu tiên ([docs/performance/search-scale-benchmark.md](../performance/search-scale-benchmark.md), `scripts/ci/search-bench.sh`) đo khoảng 0,1 ms cho mỗi Product khớp: ngân sách 5 giây hết ở khoảng 45 000 Product khớp khi rảnh, tức trước cap 50 000, và chỉ vài nghìn khi có tải đồng thời. Elasticsearch bão hoà CPU từ catalog 10 000 Product. Trang chủ storefront (hai truy vấn `in_stock=false` không bộ lọc, quét toàn catalog) lỗi 100% với 16 người xem đồng thời từ 10 000 Product. Vì đường đọc buyer đặt `allow_partial_search_results=false`, shard lỗi (thường gặp nhất là hết ngân sách giữa pha query, `query_phase_execution_exception` "Time exceeded") không tới dưới dạng `200` có `timed_out`/`_shards.failed` mà là Elasticsearch `500` `search_phase_execution_exception` "all shards failed". `ProblemExceptionHandler` map cả hai dạng (`IncompleteResultsException` và `500` đó) thành `504 SEARCH_TIMEOUT`, không phải `503 ELASTICSEARCH_UNAVAILABLE`. Đặt ngưỡng cảnh báo p99 và quyết định rollout catalog lớn theo các số này.

Cấu hình SEARCH_CURSOR_SECRET tối thiểu 32 ký tự bằng secret deployment, giống nhau trên mọi replica. Giá trị mặc định chỉ dành cho dev; đổi secret làm cursor cũ invalid. Rollout backend/frontend/contracts pilot cùng đợt vì total_skus thành total_products và cursor generation 2. Rollback phải rollback cả consumer và reset pagination; không cần đổi index/alias.

## Product card projection rollout (ADR-029)

`product_cards` bắt buộc cho request mới ([ADR-029](./decisions/ADR-029-required-product-card-read-model.md)).
`SEARCH_PRODUCT_INDEX_ENABLED` mặc định **true**. Tắt cờ dừng projector; request mới trả retryable 503.
Projection mismatch/mất cũng trả `ELASTICSEARCH_UNAVAILABLE` + `Retry-After: 2`, không quay về grouping.

**Cấu hình** (`search.product-index.*`):

| Tham số | Mặc định | Ý nghĩa |
|---|---|---|
| `poll-interval` | `1s` | Chu kỳ đọc change feed |
| `lookback` | `10s` | Khoảng đọc lại phía trước vị trí change feed |
| `scan-page-size` | `2000` | Số document SKU mỗi trang khi quét |
| `rebuild-batch` | `500` | Số Product mỗi bulk khi dựng lại |
| `readiness-refresh` | `5s` | Thời gian cache kết quả kiểm tra projection đã khớp |
| `lease-duration` | `30s` | Thời hạn lease của projector |

**Vận hành:**

- Chỉ một replica giữ lease `product-cards-projector` trong `search_jobs`.
- Bootstrap/repair dựng toàn bộ khi `product_cards._meta.source_index` khác SKU index hiện hành. Chưa có projection hợp lệ thì readiness DOWN và request mới trả 503 nhanh.
- Full reindex/rollback dựng cards từ SKU index đích trước, ghi progress vào generation riêng rồi chuyển `products`, `products_write`, `categories`, `categories_write`, `product_cards` trong cùng `_aliases` request. Cards cũ vẫn phục vụ lúc dựng; propagation tạm dừng trong khoảng giữ lease này.
- Projector nhả lease sau mỗi pass; cutover và projector dùng chung lease, kiểm owner trước publish, ghi physical index. Renew/release dùng CAS để owner cũ không ghi/xóa lease mới.
- Vị trí change feed lưu ở `_meta.changes_through` mỗi 15 giây, nên restart hay đổi replica không bỏ sót thay đổi.
- Giữ cards cũ bằng retirement retention 24h mặc định, ít nhất PIT keep-alive. Cleanup không xóa index có search context/PIT còn mở và bỏ qua cards khi projector lease đang sống. Dự trù đĩa cho bản sao cards và generation đang giữ; disk precondition đã tính cả cards.

**Theo dõi:**

- `search_product_cards_ready`: 1 khi request mới đọc projection.
- `search_product_cards_lag_seconds`: tuổi của thay đổi SKU mới nhất đã áp dụng; catalog không đổi cũng làm số này tăng, không dùng một mình làm freshness SLO.
- `es_query_duration_seconds{query_type="product_cards"}`.
- Log `product cards ... prepared` (số Product và thời gian dựng); đây chưa phải xác nhận alias đã chuyển.

**Trước khi nhận traffic:** chờ projection sẵn sàng. Chạy `scripts/ci/search-read-model-bench.ps1` và `ProductCardLifecycleIT`/`ReindexLifecycleIT`; đối chiếu với jar baseline lịch sử. Harness `search-bench.sh` so grouping/cards chỉ áp dụng cho jar lịch sử. Đổi SKU alias ngoài luồng bằng `projection_check.py` không còn có cam kết 200 liên tục; dùng paired cutover để kiểm production lifecycle.

Hoàn tất nâng cấp/drain projector phiên bản cũ trước khi chạy reindex/rollback mới; bản cũ giữ lease xuyên nhiều pass nên có thể chặn cutover mới tới khi pod cũ dừng hoặc lease hết hạn. Chưa benchmark mixed-version rolling deployment.

**Rollback:** endpoint rollback dựng cards phù hợp với SKU thế hệ cũ rồi chuyển cả năm alias. Tắt cờ không phải rollback về grouping. Cursor v2/v3 đã phát tiếp tục snapshot của nó trong thời gian index/PIT được giữ. Đổi alias SKU thủ công có thể gây 503 tới khi projector sửa xong.

## Request ID, trace ID và deadline của caller

Theo [contracts ADR-002](../../contracts/decisions/ADR-002-correlation-and-trace-propagation.md) và [ADR-003](../../contracts/decisions/ADR-003-deadline-propagation.md), thêm [ADR-023](./decisions/ADR-023-request-correlation-and-caller-deadline.md). Log trong
phạm vi một request có `request_id` và `trace_id` (MDC do `RequestIdFilter` đặt, hiển thị bằng `logback-spring.xml`); log của
tác vụ nền không có hai trường này. `X-Request-Id` sai hoặc thiếu bị thay, không bao giờ `400`, và được
trả lại trong response.

Counter `http.server.caller_deadline_exceeded{route}` đếm request kết thúc sau khi caller đã thôi chờ
(`X-Request-Timeout-Ms`), kèm một dòng WARN `request outlived the caller deadline`. Số này tăng đều nghĩa là
Search trả lời chậm hơn timeout của caller: xem p99 của route trước, rồi mới xét timeout của caller. Ngưỡng
cảnh báo đặt theo số đo p99 từ load test, không đặt trước. Lời gọi export và handshake gửi `X-Request-Id` mới cho mỗi lời gọi và `X-Request-Timeout-Ms: 25000` (`search.export.timeout`, nhỏ hơn timeout mesh 30 giây).
