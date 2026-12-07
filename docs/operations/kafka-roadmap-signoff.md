# Kafka Bottlenecks & Reliability Roadmap — Phase 1–3 Sign-Off Index (Steps 1–10)

Tài liệu tổng hợp toàn bộ bằng chứng kỹ thuật, nhánh tích hợp và trạng thái sẵn sàng cho lộ trình 10 bước xử lý nghẽn cổ chai và tăng độ tin cậy Kafka Event Pipeline.

---

## 1. Tổng hợp 10 bước đã hoàn thành

| Giai đoạn | Bước | Nội dung chính | Nhánh / Commit | Bằng chứng & Tài liệu |
|---|---|---|---|---|
| **Phase 1** | **Step 1** | Baseline capacity & bottleneck audit trên cụm hiện hữu | `codex/kafka-baseline` (`6c26f01a`) → gộp `e4c06920` | [kafka-baseline-2026-12-03.md](../performance/kafka-baseline-2026-12-03.md) |
| **Phase 1** | **Step 2** | DLQ delivery guarantees: giữ source offset khi DLQ fail, header `x-dlq-source-*`, metrics `*_kafka_dlq_publish_total` (`user-service`, `notification-service`) | `codex/kafka-dlq-delivery` (`13a56af5`) → gộp `e4c06920` | Unit & integration tests xanh + diễn tập thực tế Drill 9.5 |
| **Phase 1** | **Step 3** | CDC outbox delivery receipts (`payment`, `promotion`), `OutboxVerifier` (`inventory`), trigger chống trimmer xóa sớm, `request_outbox_replay` | `codex/cdc-outbox-retention` (`ad2bad15`) → gộp `e4c06920` | [outbox-receipt-recovery.md](../observability/outbox-receipt-recovery.md), `verify_outbox_retention.py`, Drill 9.6 |
| **Phase 2** | **Step 4** | Search Kafka concurrency (`concurrency=3`), tách luồng catalog/stock/review, tránh skeleton docs | `codex/search-kafka-concurrency` (`439470e3`) → gộp `e4c06920` | `search-service` 280 tests PASS + Step 9 Search 400/400 converged |
| **Phase 2** | **Step 5–6** | Hot-product review batch coalescing & revision CAS (`search-service`); Order payment consumer `concurrency=3`, manual ack, dedup loại bỏ HoL row-lock | `89750a42` → gộp `e4c06920` | `order-service` 99 tests PASS + Drill 9.4 (6/7 đơn chạy xuyên row-lock) |
| **Phase 2** | **Step 7** | Cắt nghẽn đường đồng bộ: Notification 3-phase lease outbox poller (không giữ PG TX qua Kafka), Payment webhook 3s timeout (`503 Retry-After`), Cart 8-worker Redis Stream relay, Inventory Reserve isolation | `codex/kafka-sync-paths-step7` (`80f82999`) → gộp `e4c06920` | [kafka-sync-paths-step7-2026-12-07.md](../performance/kafka-sync-paths-step7-2026-12-07.md) |
| **Integration** | **Steps 1–7** | Gộp sạch 6 nhánh vào 1 nhánh tích hợp duy nhất (`--no-ff`, 0 conflict) và chạy hồi quy 9 services | `codex/kafka-phase1-2-integrated` (`e4c06920`) | 9/9 service regression suites PASS |
| **Phase 3** | **Step 8** | Topic sizing (`topics.{staging,production}.txt`), `KafkaInit.java` (`incrementalAlterConfigs`, chặn shrink/expand âm thầm, `MODE=drift-check`), `kafka-connect-ha.patch.yaml`, fix `payment-service` `earliest`, 8 Prometheus alerts + `promtool test rules`, 4/4 bài drill migration | `codex/kafka-step8-config-drift` (`073dcce2`) | [kafka-step8-config-migration-2026-12-07.md](../performance/kafka-step8-config-migration-2026-12-07.md) |
| **Phase 3** | **Step 9** | Diễn tập staging-like 16 container (3 Kafka brokers `RF=3, min.ISR=2`, 2 Connect HA workers, 7 services thật): 3-phase mixed-workload (`Drain=7.81s`, `Reserve p95=89.92ms`, `0x503`), đối soát 3 tầng 5 luồng 100%, 6/6 Chaos Drills, phát hiện & sửa `CONNECT_SCHEDULED_REBALANCE_MAX_DELAY_MS=15000` (failover `5.07s`) | `codex/kafka-step9-staging-rehearsal` (`a1b9556f`) | [kafka-step9-staging-rehearsal-2026-12-07.md](../performance/kafka-step9-staging-rehearsal-2026-12-07.md) |
| **Phase 3** | **Step 10** | Kế hoạch rollout 4 Wave + cổng rollback, chính sách GitOps Expand-Contract, CronJob `kafka-drift-check`, 7 Production Runbooks (RB-01→RB-07), Static CI Governance Gate | `codex/kafka-step10-rollout-runbooks` | [kafka-rollout-plan.md](kafka-rollout-plan.md), [kafka-gitops-policy.md](kafka-gitops-policy.md), [kafka-runbooks.md](kafka-runbooks.md), [validate_kafka_governance.py](../../scripts/ops/validate_kafka_governance.py) |

---

## 2. Trạng thái sẵn sàng Production & Hạng mục còn lại trên cụm Staging thật

Toàn bộ mã nguồn, manifest, alert, validator CI, kiểm thử đơn vị/tích hợp, diễn tập mixed-workload và 6/6 bài chaos drill đã hoàn tất và kiểm chứng thành công trên môi trường Docker local. Trước khi bấm nút Wave 1 → Wave 4 trên production thật, cần hoàn thành đúng **4 hạng mục môi trường thật** sau:

- [ ] **Merge & CI xanh trên `main`:** Tạo PR từ nhánh cuối `codex/kafka-step10-rollout-runbooks` (bao trọn Steps 1–10) vào `main` và xác nhận toàn bộ workflow `.github/workflows/ci.yml` xanh.
- [ ] **Cấp phát cụm Staging đa node (`>= 3` Kafka brokers ổ NVMe độc lập, `>= 2` Connect workers):** Chạy `KafkaInit` (`topics.staging.txt` + `acls.txt`), bật CronJob `kafka-drift-check`, xác minh Alertmanager nhận đủ 8 alert mới.
- [ ] **Chạy lại bài Soak 30–60 phút trên Staging thật:** Đo lại disk I/O từng broker, Reserve API p95/p99, Drain time và cross-AZ Connect failover để ký duyệt cổng Pre-Rollout cho Wave 4.
- [ ] **Thực thi lần lượt Wave 1 → Wave 2 → Wave 3 → Wave 4** theo đúng thời gian soak và cổng Go/No-Go trong [kafka-rollout-plan.md](kafka-rollout-plan.md).
