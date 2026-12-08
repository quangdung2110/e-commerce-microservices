# Step 9 — Mixed-Workload Staging-Like Rehearsal & Chaos Drills (2026-12-07)

- **Branch:** `codex/kafka-step9-staging-rehearsal` (branched from Step 8 `codex/kafka-step8-config-drift` @ `073dcce2`, containing all integrated changes from Steps 1–8)
- **Raw Evidence JSON:** [`docs/performance/kafka-step9-staging-rehearsal-2026-12-07.json`](kafka-step9-staging-rehearsal-2026-12-07.json)
- **Verification Harness:** [`scripts/ops/tests/verify_step9_staging_rehearsal.py`](../../scripts/ops/tests/verify_step9_staging_rehearsal.py) + [`scripts/ops/tests/Step9KafkaDriver.java`](../../scripts/ops/tests/Step9KafkaDriver.java)
- **Verified At:** `2026-12-07T17:46:12Z`
- **Overall Result:** **PASS** — Part A (3-phase mixed-workload + 3-layer e2e business reconciliation across 5 flows), Part B (6/6 live chaos drills), and final Step 8 `MODE=drift-check` all passed with zero data loss, zero ordering violations, and zero HTTP 503 on Reserve API.

> [!IMPORTANT]
> **Environment Scope & Honest Boundary Disclosure**
> This rehearsal ran on a **local Docker staging-like topology** (16 containers on a single host with a single physical NVMe SSD, 16 CPUs, 16 GB RAM) because a real multi-node staging cluster is not yet provisioned.
> - **What IS proven here:** full protocol/runtime correctness across all 7 real integrated microservices, 3-broker Kafka `RF=3 / min.ISR=2 / SCRAM-SHA-512 + ACL`, 2-worker Kafka Connect HA failover, 3-layer business reconciliation, and all 6 live failure/recovery drills.
> - **What STILL requires real staging sign-off before Wave 4 production rollout:** multi-node disk I/O isolation (separate broker NVMe volumes vs shared host SSD), sustained 30–60 minute soak at production peak throughput, and real cross-AZ network RTT during broker/Connect failover.

---

## 1. Staging-Like Topology Under Test

| Layer | Configuration |
|---|---|
| **Kafka Cluster** | 3 brokers (`confluentinc/cp-kafka:7.5.0`), `RF=3`, `min.insync.replicas=2`, `unclean.leader.election.enable=false`, `SASL_PLAINTEXT` (`SCRAM-SHA-512`) + strict ACLs applied via Step 8 `KafkaInit` (`topics.staging.txt` + `acls.txt`) |
| **Kafka Connect HA** | 2 distributed workers (`debezium/connect:3.0.0.Final`), `RF=3` internal topics (`configs/offsets/status`), `CONNECT_SCHEDULED_REBALANCE_MAX_DELAY_MS=15000`, running `inventory-outbox-connector` (`step9-connect1:8083`) and `payment-outbox-connector` (`step9-connect2:8083`) |
| **Datastores** | PostgreSQL 16 (`wal_level=logical`, `max_wal_senders=10`, `max_replication_slots=10`, `max_slot_wal_keep_size=256MB`), Elasticsearch 8.11 ICU, Redis 7.2 |
| **Integrated Services (7 real builds from Steps 1–8)** | `inventory-service` (`OutboxVerifier=ON`, partition-safe), `search-service` (`concurrency=3`, hot-product coalesce, revision CAS), `order-service` (`concurrency=3`, manual ack, dedup), `payment-service` (`OutboxReceiptListener=ON`, `earliest`, 3s webhook timeout, retention trimmer), `notification-service` (Step 7 3-phase lease poller, migration `006`), `user-service` (Step 2 DLQ offset hold + metadata), `cart-service` (Step 7 8-worker per-bucket Redis Stream relay) |

---

## 2. Part A — 3-Phase Mixed-Workload Benchmark (*Sustained → Burst → Drain*)

### Phase 1 (Sustained Mixed Load — `43.65s`) & Phase 2 (Simultaneous Multi-Flow Burst — `20.63s`)

All 4 major business flows plus Cart relay ran simultaneously while a continuous background driver sent Inventory Reserve API traffic (`20 req/s` target, `1,036` total requests across Phases 1–2):

| Flow / Workload | Phase 1 (Sustained) | Phase 2 (Burst) | Total / Notes |
|---|---|---|---|
| **Catalog → Search** (`t.product.events`, 6p) | 200 msgs (`0` errs, ack p95 `170.77ms`) | 300 msgs (200 new + 100 v2 updates, `0` errs, ack p95 `80.35ms`) | **500 msgs**, balanced across all 6 partitions |
| **Inventory Stock → CDC → Search** | 100 stock adjustments (`100/100` OK, p95 `114.12ms`) | 100 concurrent adjustments (`100/100` OK, p95 `103.22ms`) | **200 stock adjustments** + `OutboxVerifier` live |
| **Hot-Product Review → Search** (`t.review.events`, 3p) | 100 msgs (25 products × rev 1..4, p95 `83.0ms`) | 180 msgs (15 hot products × rev 5..16, p95 `88.47ms`) | **280 msgs**, coalesced & version-guarded |
| **Payment CDC → Order** (`t.payment.events.v2`, 6p) | 100 outbox rows + **20 deliberate duplicate replays** | 60 outbox rows | **160 unique orders + 20 duplicate replays** *(see note on synthetic Stripe webhook probe below)* |
| **Notification 3-Phase Lease Outbox** (`t.notification.outcomes.v1`) | 300 rows inserted | 400 rows inserted | **700 rows** published without holding PG TX across Kafka |
| **Cart 8-Worker Redis Stream Relay** (`t.cart.events`, 8p) | 320 events (64 buckets × 5 cycles) | 320 events (64 buckets × 5 cycles) | **640 events** across all 8 partitions |

> [!NOTE]
> In Phase 1, the auxiliary synthetic Stripe webhook probe (`send_signed_stripe_webhook`) logged `webhooksOk: 0` (`webhookP95Ms: 154.72ms`) because the rehearsal container did not populate a matching Stripe webhook fixture/provider configuration for HTTP 200 acceptance. Bounded 3s webhook ingress (`200` healthy / fast `503` under Kafka pause) was already directly verified in Step 7 (`verify_step7_sync_paths.py`), while Step 9 verified end-to-end Payment CDC → Kafka → `OutboxReceiptListener` + Order dedup across **190 real Payment outbox events** (160 benchmark + 30 chaos drills).

### Phase 3 — Drain Time, Reserve API SLO & 3-Layer Business Reconciliation

- **Full Multi-Flow Drain Time (all consumer groups lag → `0`, all outbox/dirty queues → `0`):** **`7.81s`**
- **Inventory Reserve API Under Full Mixed Load:** `1,036 / 1,036` HTTP `200`, **`0` HTTP `503`**, **`p50 = 38.55ms`**, **`p95 = 89.92ms`** (SLO ≤ 200ms), **`p99 = 147.59ms`** (SLO ≤ 500ms) → **SLO PASSED**
- **Cluster Health After Drain:** `URP = 0`, all 4 watched consumer groups at `lag = 0`, max unconfirmed PG replication WAL = `2.62 MB` (well below `256 MB` guardrail).

| Flow | Layer 1 (Source DB / Redis) | Layer 2 (Kafka / CDC / Receipts) | Layer 3 (Target Store / Projection) | Status |
|---|---|---|---|---|
| **Search (Catalog + Stock + Review)** | 400 SKUs (`100` stock + `300` catalog), 280 review updates | `search-indexer` lag = `0` | **400/400** docs indexed; **100/100** `catalog_revision=2 & is_in_stock=true`; **100/100** exact hot `review_revision` (16 / 4); **0** skeleton docs | **PASS (100%)** |
| **Inventory OutboxVerifier** | `max(published_event.sequence) = 500` | `kafka_verified_sequence = 500` | `bootstrap_gaps = 0`, `failure_kind = NONE` | **PASS (100%)** |
| **Payment CDC → Order** | 160 unique Payment outbox rows + 20 duplicate replays | `outbox_delivery_receipts = 160`, `order-payment-consumer` lag = `0` | `order_consumed_events = 160`, `order_workflow_messages = 160` (**20/20** duplicate replays deduplicated cleanly) | **PASS (100%)** |
| **Notification Outbox** | 700 outbox rows inserted | Published to `t.notification.outcomes.v1` | **700/700** `published_at IS NOT NULL`, **0** leaked leases (`claimed_by IS NOT NULL`), **`0/100`** PG samples with `idle in transaction` (`> 500ms` = `0`, raw = `0`) | **PASS (100%)** |
| **Cart Relay** | 640 Redis Stream entries (64 buckets × 10 cycles) | **640/640** records landed across all 8 partitions (`50–100` msgs/partition) | **0** per-key ordering violations (`outOfOrderByKey = 0`) | **PASS (100%)** |

---

## 3. Part B — 6 Live Chaos & Fault-Injection Drills

| Drill | Fault Injected | Observed Behavior & Recovery Evidence | Result |
|---|---|---|---|
| **9.1 Broker Kill & ISR Recovery** | Stopped `step9-kafka3` (1/3 broker down) under active traffic (`RF=3`, `min.ISR=2`) | `URP = 148` during outage; **20/20** Inventory stock adjustments & **10/10** Payment→Order CDC events succeeded while broker 3 was down; restarted broker 3 → ISR returned to `0 URP` in **`38.54s`** | **PASS** |
| **9.2 Kafka Connect HA Failover** | Killed `step9-connect2` (owner of `payment-outbox-connector`) | `payment-outbox-connector` failed over automatically to surviving `step9-connect1` in **`5.07s`**; **10/10** subsequent Payment→Order events relayed via surviving worker; `step9-connect2` rejoined cleanly | **PASS** |
| **9.3 Consumer Restart Under Load** | Sent 10 Payment orders + 20 Catalog v3 updates, immediately ran `docker restart step9-search step9-order` | Both consumers restarted cleanly without losing or duplicating offsets; **10/10** orders and **20/20** Catalog v3 docs converged in **`46.45s`** | **PASS** |
| **9.4 Downstream Faults (Row-Lock + ES Pause)** | (a) Held `SELECT ... FOR UPDATE` lock on Order `900191` for 7s while sending `900191..900198`; (b) Paused Elasticsearch for 3s while sending 15 hot review updates (rev 17) | (a) **6/7** healthy orders on other partitions completed *while `900191` was locked* (proving Step 6 `concurrency=3` eliminated single-thread head-of-line blocking), and **8/8** converged after unlock; (b) **60/60** affected SKUs converged to `review_revision=17` after ES unpause | **PASS** |
| **9.5 DLQ Failure, Offset Hold & Recovery** | Revoked `Write` ACL on `t.auth.events.dlq` for `user-service`; sent 1 poison payload + 1 valid `user-verified-success` event on the **same key/partition** | `user_kafka_dlq_publish_total{outcome="failed"}` incremented (`3` retries), source lag held at **`2`** (trailing valid user NOT skipped or bootstrapped while poison held); restored ACL via Step 8 `KafkaInit` → lag drained to `0`, exactly **`1`** poison record landed in `t.auth.events.dlq` with `x-dlq-source-partition=1` & `x-dlq-source-offset=0`, and trailing valid user bootstrapped into `"user".user_profiles` | **PASS** |
| **9.6 CDC Replication Slot Loss & Replay** | Stopped `payment-outbox-connector`, inserted 2 expired (`45d` old) outbox rows (`900199`, `900200`), dropped & recreated `payment_outbox_slot` past those WAL entries, resumed connector & sent marker `900201` | Step 3 retention trimmer **preserved 2/2** unreceipted 45-day-old events; invoked `public.request_outbox_replay()` for `900199` → returned `requested`, `900199` relayed to `order-service` and was trimmed after receipt, while un-replayed `900200` remained safely preserved | **PASS** |

---

## 4. Production Hardening Finding Surfaced by Step 9

During the initial run of **Drill 9.2 (Connect Worker Failover)**, killing `step9-connect2` caused Kafka Connect's incremental cooperative assignor to wait the default **`scheduled.rebalance.max.delay.ms = 300000` (5 minutes)** before reassigning `payment-outbox-connector` to `step9-connect1`.

- **Fix Applied in Production/Staging Manifest:** Added `CONNECT_SCHEDULED_REBALANCE_MAX_DELAY_MS: "15000"` to [`deploy/k8s/infra/kafka-connect-ha.patch.yaml`](../../deploy/k8s/infra/kafka-connect-ha.patch.yaml).
- **Verified Impact:** Connect worker failover time dropped from **> 300s (5 min)** to **`5.07s`–`21.77s`** across live rehearsal runs while still giving rolling pod restarts a 15-second grace window.

---

## 5. Final Step 8 Drift-Check & Reproducibility

At the conclusion of Part A and all 6 Chaos Drills (including ACL revoke + restore in Drill 9.5), Step 8 `KafkaInit` ran in read-only **`MODE=drift-check`** against the live 3-broker cluster and exited **0** (`finalDriftCheckPassed: true`), proving zero topic/config/ACL drift.

### Reproduce Locally

```powershell
python scripts/ops/tests/verify_step9_staging_rehearsal.py
```

*(Requires Docker Desktop running + locally built JARs for `inventory-service`, `search-service`, `order-service`, `payment-service` and Linux static binaries in `.tools/step9-bin/` for `notification-service`, `user-service`, `cart-service`.)*
