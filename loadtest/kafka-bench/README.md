# Kafka event capacity benchmark

This harness uses the dedicated `kafka-event-bench` Compose project. It creates its own volumes, a ZooKeeper-backed Kafka 7.5 broker with SCRAM/ACLs, and synthetic fixtures. It does not use the root `.env`, shared Kafka topics, or existing database volumes. HTTP ports 39200–39203 are loopback-only; the generator uses the Docker network directly.

Run from the repository root with Node.js 24, Docker Desktop, and these available images: `confluentinc/cp-kafka:7.5.0`, `confluentinc/cp-zookeeper:7.5.0`, `maven:3.9-eclipse-temurin-21`, `eclipse-temurin:21-jre-alpine`, `search-read-model-es-icu:8.11.0`, `python:3.12-alpine`, `postgres:16-alpine`, `debezium/connect:3.0.0.Final`. The ES image is the repository's existing Search bench image with `analysis-icu`; use the same [Dockerfile](../search-bench/Dockerfile.es) if it needs building.

```powershell
node loadtest/kafka-bench/bench.mjs init
node loadtest/kafka-bench/pipeline.mjs build
node loadtest/kafka-bench/bench.mjs compile
node loadtest/kafka-bench/bench.mjs boot
node loadtest/kafka-bench/bench.mjs run name=a-smoke mode=transport rate=10 warmup=5 seconds=20
node loadtest/kafka-bench/suite.mjs prefix=a-1k-1group mode=transport bytes=1024 groups=1

node loadtest/kafka-bench/pipeline.mjs search 10000
node loadtest/kafka-bench/bench.mjs run name=b-smoke mode=search rate=10 warmup=5 seconds=25
node loadtest/kafka-bench/suite.mjs prefix=b-stock mode=search

node loadtest/kafka-bench/pipeline.mjs inventory
node loadtest/kafka-bench/inventory.mjs name=inventory-smoke-1 rate=10 warmup=5 seconds=25
node loadtest/kafka-bench/suite.mjs prefix=inventory-stock mode=inventory

node loadtest/kafka-bench/bench.mjs down
```

Use fresh run/prefix names. Run one load driver at a time. B automatically chooses revisions above the current fixture maximum and rejects a stale explicit `revisionBase`. Use an empty ES volume for seeding. The `down` command removes only this dedicated project and its test data; rerun `boot`/seed afterward to start from empty data. Build snapshots and test evidence remain in `.generated` and `results` respectively. Do not commit `.generated`, which holds test credentials.

`suite.mjs` screens increasingly high fixed arrivals, narrows the first pass/fail bracket, attempts three confirmation runs at the strongest candidate, then soaks it. Defaults: screen 180 s, warm-up 60 s, refine 600 s, confirmation 900 s, repeats 3, soak 1,800 s. Override `rates=10,25,50,...`, `screen=45 warmup=15 refine=0 confirm=0 soak=0` for a labelled pilot. Use `groups=0` for producer-only, `groups=3` for fan-out, `bytes=4096` for the larger payload profile. If the final rate passes and no next level fails, the suite found a lower bound. A driver failure or disk guard stop makes the suite incomplete.

| Mode | Work measured | Verification |
|---|---|---|
| `transport` | One Java producer → one Kafka partition → configurable checking groups | CRC and per-group unique sequence accounting; record payload size excludes Kafka key/header/protocol overhead. Test topics roll at 64 MiB and use a 768 MiB retention target to keep long runs bounded. |
| `search` | Synthetic Inventory CloudEvent → Kafka → real Search consumer and Elasticsearch | Committed lag, Search invalid/ignored/redelivery counters, sampled exact revision/ID by realtime GET, and final verification of all touched SKU documents. |
| `inventory` | Inventory admin adjustment API → real PostgreSQL transaction, dirty projector, sequencer, Debezium → Kafka → real Search and Elasticsearch | Counts of committed commands/movements, exact unique event ID digest from PostgreSQL and Kafka, all fixture stock states and final Elasticsearch revision/event ID. |

For a single transport diagnostic run, set `retentionBytes=2147483648` to use a 2 GiB per-partition retention target. The default is 768 MiB. The job JSON records the chosen value.

Inventory requests run inside the isolated network with the trusted admin headers checked by Inventory, simulating the caller after the gateway. They alternate stock `0 ↔ 1` across 10,000 distinct SKUs and use new idempotency keys. The work includes real Inventory business logic and CDC; it does not cover auth/Gateway, checkout, order, payment, notification, or a production workload mix. Both Search profiles measure a sampled upper bound to an exact realtime Elasticsearch document read, not the time a storefront query sees a refreshed product card. The default Search product-card projector still runs and uses resources.

The transport gate uses producer ACK p99 ≤100 ms. The B gate uses realtime projection p95 ≤1 s and p99 ≤3 s; the Inventory gate uses p95 ≤2 s and p99 ≤5 s. These are experiment thresholds, not production SLOs. The scheduler drops work already more than 100 ms late, reports every skipped schedule, and fails the offered-rate gate for any such skip during measurement. Warm-up misses are separate from records sent and the accounting of their outcomes. Producer/consumer completion in the measurement window is reported separately from drain. Kafka EPS for Inventory counts run-correlated records as the Kafka tap observes them during the steady window; it does not assume the producer-provided timestamp is the broker append time.

Each run retains the manifest, measured summary, per-second timelines, container resource snapshots, gate and reconciliation in `results/<name>/`. The Inventory reader additionally writes the observed event IDs in a gzip file. Use the linked evidence for measured results, and keep that run's scope, duration, resource limits and SLO with any number you quote.

For a fresh phase-1 fixture, set `KAFKA_BENCH_STAGE_TRACE=1` before `init`. This enables PostgreSQL commit timestamps and `LogAppendTime` on the fixture stock topic. The Inventory run then writes `stage-trace.json` with the source/outbox commit timestamps, broker append, observation of the committed group offset, and the matching realtime Elasticsearch result. Null timestamps identify missing samples. Measure the CDC producer ACK separately if ACK latency is needed. Changing the timestamp profile requires a fresh initialized fixture since topic creation leaves existing topics as configured.
