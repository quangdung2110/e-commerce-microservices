#!/usr/bin/env python3
"""
Step 9 Staging-Like Rehearsal in Local Docker (3 Kafka brokers + 2 Kafka Connect workers +
PostgreSQL 16 + Elasticsearch 8.11 ICU + Redis 7.2 + 7 integrated services from Steps 1-8).

Covers:
Part A — 3-Phase Mixed-Workload Benchmark:
  Phase 1 (Sustained): Catalog + Review + Inventory Stock/Reserve + Payment CDC/Order/Receipts +
                       Notification 3-phase lease + Cart 64-bucket 8-worker relay.
  Phase 2 (Burst):     Simultaneous multi-flow spike while Reserve API keeps running.
  Phase 3 (Drain):     Measure drain time + 3-layer end-to-end business reconciliation.

Part B — 6 Live Chaos / Fault-Injection Drills:
  9.1 Broker kill & restart (1/3 broker down under active traffic, RF=3, min.ISR=2).
  9.2 Kafka Connect worker crash & failover (kill 1/2 Connect worker, verify task rebalance).
  9.3 Consumer restart under load (search-service & order-service).
  9.4 Downstream faults (PostgreSQL row-lock on 1 Order verifying cross-partition progress + ES pause/retry).
  9.5 DLQ failure, offset hold & recovery (Step 2 on user-service).
  9.6 CDC replication slot loss & request_outbox_replay (Step 3 on payment-service -> order-service).
"""

import concurrent.futures
import hashlib
import hmac
import json
import math
import os
import re
import statistics
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[3]
NETWORK = "step9-rehearsal-net"
BOOTSTRAP = "step9-kafka1:9092,step9-kafka2:9092,step9-kafka3:9092"
ADMIN_USER = "kafka-admin"
ADMIN_PASS = "step9-admin-pass-123"
BROKER_USER = "kafka-broker"
BROKER_PASS = "step9-broker-pass-123"
PG_PASS = "step9-pg-pass-123"
REDIS_PASS = "step9-redis-pass-123"
STRIPE_WEBHOOK_SECRET = "whsec_step9_rehearsal_9f8e7d6c5b4a"

# Host ports bound on 127.0.0.1 for direct HTTP verification
PORT_ES = 19200
PORT_INVENTORY = 18081
PORT_SEARCH = 18082
PORT_ORDER = 18083
PORT_PAYMENT = 18084
PORT_USER_INTERNAL = 18085
PORT_CONNECT1 = 18091
PORT_CONNECT2 = 18092

ALL_CONTAINERS = [
    "step9-zk",
    "step9-kafka1", "step9-kafka2", "step9-kafka3",
    "step9-postgres", "step9-es", "step9-redis",
    "step9-connect1", "step9-connect2",
    "step9-inventory", "step9-search", "step9-order", "step9-payment",
    "step9-notification", "step9-user", "step9-cart",
]


def run(cmd, check=True, capture=True, input_text=None):
    res = subprocess.run(cmd, check=False, text=True, capture_output=capture, input=input_text)
    if check and res.returncode != 0:
        raise RuntimeError(
            f"Command failed (rc={res.returncode}): {' '.join(cmd)}\n"
            f"STDOUT:\n{res.stdout}\nSTDERR:\n{res.stderr}"
        )
    return res


def cleanup():
    for c in reversed(ALL_CONTAINERS):
        subprocess.run(["docker", "rm", "-f", c], capture_output=True)
    subprocess.run(["docker", "network", "rm", NETWORK], capture_output=True)


def http_req(url, method="GET", body=None, headers=None, timeout=10.0):
    data = None
    hdrs = dict(headers or {})
    if body is not None:
        if isinstance(body, (dict, list)):
            data = json.dumps(body).encode("utf-8")
            hdrs.setdefault("Content-Type", "application/json")
        elif isinstance(body, str):
            data = body.encode("utf-8")
        else:
            data = body
    req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    t0 = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            return resp.status, raw, (time.perf_counter() - t0) * 1000.0
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="replace")
        return e.code, raw, (time.perf_counter() - t0) * 1000.0
    except Exception as e:
        return 0, str(e), (time.perf_counter() - t0) * 1000.0


def until(pred, label, timeout=120.0, interval=1.5):
    deadline = time.time() + timeout
    last_err = None
    while time.time() < deadline:
        try:
            val = pred()
            if val:
                return val
        except Exception as e:
            last_err = e
        time.sleep(interval)
    raise RuntimeError(f"Timed out waiting for {label} after {timeout}s (last_err={last_err})")


def psql(db, sql_text, check=True):
    res = run(
        ["docker", "exec", "-i", "step9-postgres", "psql", "-X", "-v", "ON_ERROR_STOP=1",
         "-U", "postgres", "-d", db, "-At"],
        check=check, input_text=sql_text,
    )
    return res.stdout.strip()


def redis_cli(*args, check=True):
    return run(["docker", "exec", "step9-redis", "redis-cli", "-a", REDIS_PASS, "--no-auth-warning", *args], check=check).stdout.strip()


def pct(values, p):
    if not values:
        return 0.0
    s = sorted(values)
    idx = max(0, min(len(s) - 1, math.ceil(p * len(s)) - 1))
    return round(s[idx], 2)


def parse_acls_principals():
    principals = set()
    for line in (REPO_ROOT / "infra/kafka/acls.txt").read_text(encoding="utf-8").splitlines():
        content = line.split("#", 1)[0].strip()
        if content:
            principals.add(content.split()[0])
    return sorted(principals)


def pw_for(principal):
    return f"step9-pw-{principal}"


def jaas_for(principal):
    return (
        f'org.apache.kafka.common.security.scram.ScramLoginModule required '
        f'username="{principal}" password="{pw_for(principal)}";'
    )


def run_kafka_driver(tmpdir: Path, args: list, stdin_text=None) -> dict:
    res = run(
        [
            "docker", "run", "--rm", "-i", "--network", NETWORK,
            "-v", f"{(REPO_ROOT / 'scripts/ops/tests').as_posix()}:/drv:ro",
            "-v", f"{tmpdir.as_posix()}:/tmpwork:ro",
            "confluentinc/cp-kafka:7.5.0",
            "java", "-Xmx256m", "-cp", "/usr/share/java/kafka/*",
            "/drv/Step9KafkaDriver.java", *args,
        ],
        input_text=stdin_text,
    )
    lines = [l.strip() for l in res.stdout.splitlines() if l.strip().startswith("{")]
    if not lines:
        raise RuntimeError(f"Step9KafkaDriver returned no JSON:\n{res.stdout}\n{res.stderr}")
    return json.loads(lines[-1])


def run_kafka_init(mode="apply", include_pws=True):
    cmd = [
        "docker", "run", "--rm", "--network", NETWORK,
        "-v", f"{(REPO_ROOT / 'infra/kafka').as_posix()}:/scripts:ro",
        "-e", f"BOOTSTRAP_SERVER={BOOTSTRAP}",
        "-e", f"SCRAM_ADMIN_USERNAME={ADMIN_USER}",
        "-e", f"SCRAM_ADMIN_PASSWORD={ADMIN_PASS}",
        "-e", f"MODE={mode}",
        "-e", "TOPICS_FILE=/scripts/topics.staging.txt",
        "-e", "ACLS_FILE=/scripts/acls.txt",
        "-e", "REPLICATION_FACTOR=3",
        "-e", "DEFAULT_MIN_INSYNC_REPLICAS=2",
        "-e", "DEFAULT_UNCLEAN_LEADER_ELECTION=false",
    ]
    if include_pws:
        for p in parse_acls_principals():
            var = "SCRAM_PASSWORD_" + p.upper().replace("-", "_")
            cmd += ["-e", f"{var}={pw_for(p)}"]
    cmd += ["confluentinc/cp-kafka:7.5.0", "/bin/sh", "/scripts/init.sh"]
    return run(cmd)


def boot_infra(tmpdir: Path):
    print("\n[1/7] Booting ZooKeeper + 3 Kafka brokers + Postgres + ES + Redis...", flush=True)
    cleanup()
    run(["docker", "network", "create", NETWORK])

    # ZooKeeper
    run([
        "docker", "run", "-d", "--name", "step9-zk", "--network", NETWORK,
        "-e", "ZOOKEEPER_CLIENT_PORT=2181", "-e", "ZOOKEEPER_TICK_TIME=2000",
        "confluentinc/cp-zookeeper:7.5.0",
    ])

    # PostgreSQL 16 (tuned per Step 6)
    run([
        "docker", "run", "-d", "--name", "step9-postgres", "--network", NETWORK,
        "-e", f"POSTGRES_PASSWORD={PG_PASS}",
        "postgres:16-alpine",
        "postgres",
        "-c", "wal_level=logical",
        "-c", "max_replication_slots=12",
        "-c", "max_wal_senders=12",
        "-c", "max_connections=200",
        "-c", "shared_buffers=512MB",
        "-c", "checkpoint_timeout=15min",
        "-c", "checkpoint_completion_target=0.9",
        "-c", "max_wal_size=4GB",
        "-c", "wal_buffers=16MB",
        "-c", "wal_compression=lz4",
        "-c", "synchronous_commit=on",
        "-c", "fsync=on",
    ])

    # Elasticsearch 8.11 ICU
    run([
        "docker", "run", "-d", "--name", "step9-es", "--network", NETWORK,
        "-p", f"127.0.0.1:{PORT_ES}:9200",
        "-e", "discovery.type=single-node",
        "-e", "xpack.security.enabled=false",
        "-e", "ES_JAVA_OPTS=-Xms512m -Xmx768m",
        "search-read-model-es-icu:8.11.0",
    ])

    # Redis 7.2
    run([
        "docker", "run", "-d", "--name", "step9-redis", "--network", NETWORK,
        "redis:7.2-alpine", "redis-server", "--requirepass", REDIS_PASS,
    ])

    # 3 Kafka brokers (broker 1 first to avoid ZK SCRAM init race)
    for idx in (1, 2, 3):
        cname = f"step9-kafka{idx}"
        run([
            "docker", "run", "-d", "--name", cname, "--network", NETWORK,
            "-v", f"{(REPO_ROOT / 'infra/kafka').as_posix()}:/scripts:ro",
            "-e", f"KAFKA_BROKER_ID={idx}",
            "-e", "KAFKA_ZOOKEEPER_CONNECT=step9-zk:2181",
            "-e", "KAFKA_LISTENERS=INTERNAL://0.0.0.0:9092,HOST://0.0.0.0:29092",
            "-e", f"KAFKA_ADVERTISED_LISTENERS=INTERNAL://{cname}:9092,HOST://localhost:{39090 + idx}",
            "-e", "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=INTERNAL:SASL_PLAINTEXT,HOST:SASL_PLAINTEXT",
            "-e", "KAFKA_INTER_BROKER_LISTENER_NAME=INTERNAL",
            "-e", "KAFKA_SASL_ENABLED_MECHANISMS=SCRAM-SHA-512",
            "-e", "KAFKA_SASL_MECHANISM_INTER_BROKER_PROTOCOL=SCRAM-SHA-512",
            "-e", "KAFKA_AUTHORIZER_CLASS_NAME=kafka.security.authorizer.AclAuthorizer",
            "-e", "KAFKA_ALLOW_EVERYONE_IF_NO_ACL_FOUND=false",
            "-e", "KAFKA_AUTO_CREATE_TOPICS_ENABLE=false",
            "-e", "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=3",
            "-e", "KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR=3",
            "-e", "KAFKA_TRANSACTION_STATE_LOG_MIN_ISR=2",
            "-e", "KAFKA_DEFAULT_REPLICATION_FACTOR=3",
            "-e", "KAFKA_MIN_INSYNC_REPLICAS=2",
            "-e", "KAFKA_UNCLEAN_LEADER_ELECTION_ENABLE=false",
            "-e", "KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS=500",
            "-e", "KAFKA_HEAP_OPTS=-Xms384m -Xmx384m",
            "-e", f"SCRAM_BROKER_USERNAME={BROKER_USER}",
            "-e", f"SCRAM_BROKER_PASSWORD={BROKER_PASS}",
            "-e", f"SCRAM_ADMIN_USERNAME={ADMIN_USER}",
            "-e", f"SCRAM_ADMIN_PASSWORD={ADMIN_PASS}",
            "confluentinc/cp-kafka:7.5.0",
            "/bin/bash", "/scripts/broker-entrypoint.sh",
        ])
        if idx == 1:
            time.sleep(10)

    # Wait for Postgres, Redis, ES, and 3 Kafka brokers
    until(lambda: run(["docker", "exec", "step9-postgres", "pg_isready", "-U", "postgres"], check=False).returncode == 0, "PostgreSQL")
    until(lambda: redis_cli("PING", check=False) == "PONG", "Redis")
    until(lambda: http_req(f"http://127.0.0.1:{PORT_ES}/_cluster/health")[0] == 200, "Elasticsearch", timeout=120)

    def brokers_ready():
        r = run([
            "docker", "exec", "step9-kafka1", "kafka-broker-api-versions",
            "--bootstrap-server", BOOTSTRAP, "--command-config", "/etc/kafka/admin.properties",
        ], check=False)
        return r.returncode == 0 and len(set(re.findall(r"id:\s*\d+", r.stdout))) >= 3

    until(brokers_ready, "3 Kafka brokers", timeout=120)
    print("  -> 3 Kafka brokers, Postgres, ES, Redis are ready.", flush=True)

    # Provision all 40 staging topics + 114 ACLs + 19 SCRAM users via Step 8 KafkaInit
    print("[2/7] Running Step 8 KafkaInit (topics.staging.txt + acls.txt) & drift-check...", flush=True)
    run_kafka_init(mode="apply", include_pws=True)
    run_kafka_init(mode="drift-check", include_pws=False)

    # Write admin properties for Step9KafkaDriver
    (tmpdir / "admin.properties").write_text(
        f"bootstrap.servers={BOOTSTRAP}\n"
        "security.protocol=SASL_PLAINTEXT\n"
        "sasl.mechanism=SCRAM-SHA-512\n"
        f'sasl.jaas.config=org.apache.kafka.common.security.scram.ScramLoginModule required username="{ADMIN_USER}" password="{ADMIN_PASS}";\n',
        encoding="utf-8",
    )

    # Create databases & apply Go service SQL migrations
    for db in ("inventory_service", "payment_service", "order_service", "notification_db", "user_service"):
        psql("postgres", f"CREATE DATABASE {db};")

    # Apply notification-service migrations (001..006_outbox_lease)
    notif_migs = sorted((REPO_ROOT / "go/services/notification-service/migrations").glob("*.up.sql"))
    for mf in notif_migs:
        psql("notification_db", mf.read_text(encoding="utf-8"))

    # Apply user-service migrations (0001..0003)
    user_migs = sorted((REPO_ROOT / "go/services/user-service/migrations").glob("*.up.sql"))
    for mf in user_migs:
        psql("user_service", mf.read_text(encoding="utf-8"))

    # Enable pg_trgm in order_service if required by V1__order_baseline.sql
    psql("order_service", "CREATE EXTENSION IF NOT EXISTS pg_trgm;")
    print("  -> Databases created & Go migrations (incl. 006_outbox_lease) applied.", flush=True)


def boot_connect_workers():
    print("[3/7] Booting 2 Kafka Connect (Debezium 3.0.0.Final) HA workers...", flush=True)
    connect_jaas = jaas_for("kafka-connect")
    for idx, port in ((1, PORT_CONNECT1), (2, PORT_CONNECT2)):
        cname = f"step9-connect{idx}"
        run([
            "docker", "run", "-d", "--name", cname, "--network", NETWORK,
            "-p", f"127.0.0.1:{port}:8083",
            "-e", f"BOOTSTRAP_SERVERS={BOOTSTRAP}",
            "-e", "GROUP_ID=product-service-connect-cluster",
            "-e", "CONFIG_STORAGE_TOPIC=product-service-connect-configs",
            "-e", "OFFSET_STORAGE_TOPIC=product-service-connect-offsets",
            "-e", "STATUS_STORAGE_TOPIC=product-service-connect-status",
            "-e", "CONFIG_STORAGE_REPLICATION_FACTOR=3",
            "-e", "OFFSET_STORAGE_REPLICATION_FACTOR=3",
            "-e", "STATUS_STORAGE_REPLICATION_FACTOR=3",
            "-e", "KEY_CONVERTER=org.apache.kafka.connect.storage.StringConverter",
            "-e", "VALUE_CONVERTER=org.apache.kafka.connect.json.JsonConverter",
            "-e", "KEY_CONVERTER_SCHEMAS_ENABLE=false",
            "-e", "VALUE_CONVERTER_SCHEMAS_ENABLE=false",
            "-e", "CONNECT_SECURITY_PROTOCOL=SASL_PLAINTEXT",
            "-e", "CONNECT_SASL_MECHANISM=SCRAM-SHA-512",
            "-e", f"CONNECT_SASL_JAAS_CONFIG={connect_jaas}",
            "-e", f"CONNECT_PRODUCER_BOOTSTRAP_SERVERS={BOOTSTRAP}",
            "-e", "CONNECT_PRODUCER_ACKS=all",
            "-e", "CONNECT_PRODUCER_COMPRESSION_TYPE=lz4",
            "-e", "CONNECT_PRODUCER_SECURITY_PROTOCOL=SASL_PLAINTEXT",
            "-e", "CONNECT_PRODUCER_SASL_MECHANISM=SCRAM-SHA-512",
            "-e", f"CONNECT_PRODUCER_SASL_JAAS_CONFIG={connect_jaas}",
            "-e", f"CONNECT_CONSUMER_BOOTSTRAP_SERVERS={BOOTSTRAP}",
            "-e", "CONNECT_CONSUMER_SECURITY_PROTOCOL=SASL_PLAINTEXT",
            "-e", "CONNECT_CONSUMER_SASL_MECHANISM=SCRAM-SHA-512",
            "-e", f"CONNECT_CONSUMER_SASL_JAAS_CONFIG={connect_jaas}",
            "-e", "CONNECT_CONNECTOR_CLIENT_CONFIG_OVERRIDE_POLICY=Principal",
            "-e", "CONNECT_CONFIG_PROVIDERS=env",
            "-e", "CONNECT_CONFIG_PROVIDERS_ENV_CLASS=org.apache.kafka.common.config.provider.EnvVarConfigProvider",
            "-e", "CONNECT_CONFIG_PROVIDERS_ENV_PARAM_ALLOWLIST_PATTERN=^SCRAM_PASSWORD_DEBEZIUM_[A-Z]+$",
            "-e", f"SCRAM_PASSWORD_DEBEZIUM_INVENTORY={pw_for('debezium-inventory')}",
            "-e", f"SCRAM_PASSWORD_DEBEZIUM_PAYMENT={pw_for('debezium-payment')}",
            "-e", f"SCRAM_PASSWORD_DEBEZIUM_ORDER={pw_for('debezium-order')}",
            "-e", "CONNECT_OFFSET_FLUSH_INTERVAL_MS=1000",
            "-e", "CONNECT_SCHEDULED_REBALANCE_MAX_DELAY_MS=15000",
            "-e", "CONNECT_LISTENERS=http://0.0.0.0:8083",
            "-e", f"CONNECT_REST_ADVERTISED_HOST_NAME={cname}",
            "-e", f"ADVERTISED_HOST_NAME={cname}",
            "-e", "HEAP_OPTS=-Xms384m -Xmx512m",
            "debezium/connect:3.0.0.Final",
        ])

    until(lambda: http_req(f"http://127.0.0.1:{PORT_CONNECT1}/connectors")[0] == 200, "Connect worker 1", timeout=150)
    until(lambda: http_req(f"http://127.0.0.1:{PORT_CONNECT2}/connectors")[0] == 200, "Connect worker 2", timeout=150)
    print("  -> Both Connect HA workers (step9-connect1, step9-connect2) are READY.", flush=True)


def boot_services():
    print("[4/7] Booting 7 real integrated services (Steps 1-8)...", flush=True)

    # 1. inventory-service (Steps 5-6 Bulkhead + Set-based batching + OutboxVerifier ENABLED!)
    inv_jar = REPO_ROOT / "java/services/inventory-service/target/inventory-service-1.0.0-SNAPSHOT.jar"
    run([
        "docker", "run", "-d", "--name", "step9-inventory", "--network", NETWORK,
        "-p", f"127.0.0.1:{PORT_INVENTORY}:8080",
        "--mount", f"type=bind,source={inv_jar.as_posix()},target=/app/service.jar,readonly",
        "-e", "DB_URL=jdbc:postgresql://step9-postgres:5432/inventory_service",
        "-e", "DB_USERNAME=postgres", "-e", f"DB_PASSWORD={PG_PASS}",
        "-e", f"KAFKA_BROKERS={BOOTSTRAP}",
        "-e", "SPRING_KAFKA_SECURITY_PROTOCOL=SASL_PLAINTEXT",
        "-e", "SPRING_KAFKA_PROPERTIES_SASL_MECHANISM=SCRAM-SHA-512",
        "-e", f"SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG={jaas_for('inventory-service')}",
        "-e", "INVENTORY_OUTBOX_VERIFIER_ENABLED=true",
        "-e", "INVENTORY_WORKERS_ASYNC_COMMIT=true",
        "-e", "DB_POOL_SIZE=24", "-e", "WORKER_DB_POOL_SIZE=8",
        "eclipse-temurin:21-jre-alpine", "java", "-Xms256m", "-Xmx512m", "-jar", "/app/service.jar",
    ])

    # 2. search-service (Step 4 concurrency=3 + Step 7 review batch-coalesce _bulk)
    search_jar = REPO_ROOT / "java/services/search-service/target/search-service-1.0.0-SNAPSHOT.jar"
    run([
        "docker", "run", "-d", "--name", "step9-search", "--network", NETWORK,
        "-p", f"127.0.0.1:{PORT_SEARCH}:8080",
        "--mount", f"type=bind,source={search_jar.as_posix()},target=/app/service.jar,readonly",
        "-e", "ES_URIS=http://step9-es:9200",
        "-e", f"KAFKA_BOOTSTRAP={BOOTSTRAP}",
        "-e", "SPRING_KAFKA_SECURITY_PROTOCOL=SASL_PLAINTEXT",
        "-e", "SPRING_KAFKA_PROPERTIES_SASL_MECHANISM=SCRAM-SHA-512",
        "-e", f"SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG={jaas_for('search-service')}",
        "-e", "SEARCH_BOOTSTRAP_INDICES=true",
        "-e", "INVENTORY_INTERNAL_URL=http://step9-inventory:8080",
        "-e", "CDN_BASE_URL=http://localhost:8088/media",
        "-e", "THUMBNAIL_PLACEHOLDER_URL=http://localhost:8088/media/placeholder/product.svg",
        "-e", "SEARCH_CONSUMER_RETRY_BACKOFF=1s",
        "eclipse-temurin:21-jre-alpine", "java", "-Xms256m", "-Xmx512m", "-jar", "/app/service.jar",
    ])

    # 3. order-service (Step 7 concurrency=3, ack-mode=manual, insert-first inbox)
    order_jar = REPO_ROOT / "java/services/order-service/target/order-service-1.0.0-SNAPSHOT.jar"
    run([
        "docker", "run", "-d", "--name", "step9-order", "--network", NETWORK,
        "-p", f"127.0.0.1:{PORT_ORDER}:8080",
        "--mount", f"type=bind,source={order_jar.as_posix()},target=/app/service.jar,readonly",
        "-e", "DB_URL=jdbc:postgresql://step9-postgres:5432/order_service",
        "-e", "DB_USERNAME=postgres", "-e", f"DB_PASSWORD={PG_PASS}",
        "-e", "REDIS_HOST=step9-redis", "-e", f"REDIS_PASSWORD={REDIS_PASS}",
        "-e", f"KAFKA_BROKERS={BOOTSTRAP}",
        "-e", "SPRING_KAFKA_SECURITY_PROTOCOL=SASL_PLAINTEXT",
        "-e", "SPRING_KAFKA_PROPERTIES_SASL_MECHANISM=SCRAM-SHA-512",
        "-e", f"SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG={jaas_for('order-service')}",
        "-e", "ORDER_KAFKA_LISTENER_CONCURRENCY=3",
        "-e", "TEMPORAL_ENABLED=false",
        "-e", "INVENTORY_BASE_URL=http://step9-inventory:8080",
        "-e", "PAYMENT_BASE_URL=http://step9-payment:8080",
        "eclipse-temurin:21-jre-alpine", "java", "-Xms256m", "-Xmx512m", "-jar", "/app/service.jar",
    ])

    # 4. payment-service (Step 3 OutboxReceiptListener + Step 7 3s publish timeout + Step 8 earliest & concurrency)
    pay_jar = REPO_ROOT / "java/services/payment-service/target/payment-service-1.0.0-SNAPSHOT.jar"
    run([
        "docker", "run", "-d", "--name", "step9-payment", "--network", NETWORK,
        "-p", f"127.0.0.1:{PORT_PAYMENT}:8080",
        "--mount", f"type=bind,source={pay_jar.as_posix()},target=/app/service.jar,readonly",
        "-e", "PAYMENT_DATABASE_URL=jdbc:postgresql://step9-postgres:5432/payment_service",
        "-e", "PAYMENT_DATABASE_USERNAME=postgres", "-e", f"DB_PASSWORD={PG_PASS}",
        "-e", f"PAYMENT_KAFKA_BROKERS={BOOTSTRAP}",
        "-e", "SPRING_KAFKA_SECURITY_PROTOCOL=SASL_PLAINTEXT",
        "-e", "SPRING_KAFKA_PROPERTIES_SASL_MECHANISM=SCRAM-SHA-512",
        "-e", f"SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG={jaas_for('payment-service')}",
        "-e", "SPRING_PROFILES_ACTIVE=dev",
        "-e", f"PAYMENT_STRIPE_WEBHOOK_SECRETS={STRIPE_WEBHOOK_SECRET}",
        "-e", "PAYMENT_STRIPE_SECRET_KEY=sk_test_step9_rehearsal_9f8e7d6c5b4a",
        "-e", "PAYMENT_CRYPTO_LOCAL_KEY=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
        "-e", "PAYMENT_KAFKA_LISTENER_CONCURRENCY=3",
        "-e", "PAYMENT_RETENTION_CRON=*/4 * * * * *",
        "eclipse-temurin:21-jre-alpine", "java", "-Xms256m", "-Xmx512m", "-jar", "/app/service.jar",
    ])

    # 5. notification-service (Go binary, role=jobs -> Step 7 3-phase lease poller + PublishBatch)
    notif_bin = REPO_ROOT / ".tools/step9-bin/notification-service"
    notif_cfg = REPO_ROOT / "go/services/notification-service/configs"
    run([
        "docker", "run", "-d", "--name", "step9-notification", "--network", NETWORK,
        "--mount", f"type=bind,source={notif_bin.as_posix()},target=/app/notification-service,readonly",
        "--mount", f"type=bind,source={notif_cfg.as_posix()},target=/app/configs,readonly",
        "-w", "/app",
        "-e", "NOTIFICATION_CONFIG_FILE=/app/configs/application.yaml",
        "-e", "NOTIFICATION_APP_ENV=development",
        "-e", "NOTIFICATION_APP_ROLE=track",
        "-e", "NOTIFICATION_TRACK_ENABLED=false",
        "-e", "NOTIFICATION_DATABASE_HOST=step9-postgres",
        "-e", "NOTIFICATION_DATABASE_NAME=notification_db",
        "-e", "NOTIFICATION_DATABASE_USERNAME=postgres",
        "-e", f"NOTIFICATION_DATABASE_PASSWORD={PG_PASS}",
        "-e", f"DB_PASSWORD={PG_PASS}",
        "-e", "NOTIFICATION_REDIS_HOST=step9-redis",
        "-e", f"NOTIFICATION_REDIS_PASSWORD={REDIS_PASS}",
        "-e", f"REDIS_PASSWORD={REDIS_PASS}",
        "-e", f"NOTIFICATION_KAFKA_BROKERS={BOOTSTRAP}",
        "-e", "NOTIFICATION_KAFKA_SASL_USERNAME=notification-service",
        "-e", f"NOTIFICATION_KAFKA_SASL_PASSWORD={pw_for('notification-service')}",
        "-e", "NOTIFICATION_OUTBOX_PUBLISHER=poller",
        "-e", "NOTIFICATION_OUTBOX_POLL_INTERVAL=200ms",
        "-e", "NOTIFICATION_OUTBOX_BATCH_SIZE=100",
        "golang:1.26.11-bookworm", "/app/notification-service",
    ])

    # 6. user-service (Go binary, Step 2 DLQ offset hold + metrics)
    user_bin = REPO_ROOT / ".tools/step9-bin/user-service"
    user_cfg = REPO_ROOT / "go/services/user-service/configs"
    run([
        "docker", "run", "-d", "--name", "step9-user", "--network", NETWORK,
        "-p", f"127.0.0.1:{PORT_USER_INTERNAL}:8083",
        "--mount", f"type=bind,source={user_bin.as_posix()},target=/app/user-service,readonly",
        "--mount", f"type=bind,source={user_cfg.as_posix()},target=/app/configs,readonly",
        "-w", "/app",
        "-e", "USER_CONFIG_FILE=/app/configs/application.yaml",
        "-e", "USER_APP_ENV=development",
        "-e", "USER_DATABASE_HOST=step9-postgres",
        "-e", "USER_DATABASE_NAME=user_service",
        "-e", "USER_DATABASE_USERNAME=postgres",
        "-e", f"USER_DATABASE_PASSWORD={PG_PASS}",
        "-e", f"DB_PASSWORD={PG_PASS}",
        "-e", "USER_REDIS_HOST=step9-redis",
        "-e", f"USER_REDIS_PASSWORD={REDIS_PASS}",
        "-e", f"REDIS_PASSWORD={REDIS_PASS}",
        "-e", f"USER_KAFKA_BROKERS={BOOTSTRAP}",
        "-e", "USER_KAFKA_SASL_USERNAME=user-service",
        "-e", f"USER_KAFKA_SASL_PASSWORD={pw_for('user-service')}",
        "-e", "USER_KAFKA_CONSUMER_ENABLED=true",
        "golang:1.26.11-bookworm", "/app/user-service",
    ])

    # 7. cart-service (Go binary, Step 7 8-worker per-bucket relay)
    cart_bin = REPO_ROOT / ".tools/step9-bin/cart-service"
    cart_cfg = REPO_ROOT / "go/services/cart-service/configs"
    run([
        "docker", "run", "-d", "--name", "step9-cart", "--network", NETWORK,
        "--mount", f"type=bind,source={cart_bin.as_posix()},target=/app/cart-service,readonly",
        "--mount", f"type=bind,source={cart_cfg.as_posix()},target=/app/configs,readonly",
        "-w", "/app",
        "-e", "APP_ENV=development",
        "-e", "CART_REDIS_ADDRS=step9-redis:6379",
        "-e", f"CART_REDIS_PASSWORD={REDIS_PASS}",
        "-e", f"CART_KAFKA_BROKERS={BOOTSTRAP}",
        "-e", "CART_KAFKA_SASL_USERNAME=cart-service",
        "-e", f"CART_KAFKA_SASL_PASSWORD={pw_for('cart-service')}",
        "-e", "CART_OUTBOX_RELAY_CONCURRENCY=8",
        "-e", "CART_OUTBOX_RELAY_IDLE_INTERVAL=250ms",
        "-e", "CART_PRODUCT_ADDRESS=127.0.0.1:9091",
        "-e", "CART_MEDIA_CDN_BASE_URL=http://localhost:8088/media",
        "-e", "CART_MEDIA_PLACEHOLDER_URL=http://localhost:8088/media/placeholder/product.svg",
        "-e", "CART_MEDIA_REQUIRE_HTTPS=false",
        "golang:1.26.11-bookworm", "/app/cart-service",
    ])

    # Wait for all Java services health + Go services startup
    for name, port in (
        ("inventory-service", PORT_INVENTORY),
        ("search-service", PORT_SEARCH),
        ("order-service", PORT_ORDER),
        ("payment-service", PORT_PAYMENT),
    ):
        until(lambda p=port: http_req(f"http://127.0.0.1:{p}/actuator/health")[0] == 200, name, timeout=180)
        print(f"  -> {name} READY", flush=True)

    until(lambda: http_req(f"http://127.0.0.1:{PORT_USER_INTERNAL}/metrics")[0] == 200, "user-service", timeout=90)
    print("  -> user-service READY", flush=True)
    # Give notification & cart Go processes a brief beat to finish consumer/poller init
    time.sleep(3)
    for cname in ("step9-notification", "step9-cart"):
        st = run(["docker", "inspect", "-f", "{{.State.Running}}", cname]).stdout.strip()
        if st != "true":
            logs = run(["docker", "logs", "--tail", "40", cname], check=False)
            raise RuntimeError(f"{cname} not running!\n{logs.stdout}\n{logs.stderr}")
    print("  -> notification-service & cart-service READY", flush=True)


def register_connectors():
    print("[5/7] Registering Debezium connectors (inventory + payment) on 2-worker Connect cluster...", flush=True)
    connectors = [
        ("inventory-outbox-connector", REPO_ROOT / "java/services/inventory-service/src/main/resources/kafka/debezium-connector-inventory-outbox.json", "inventory_service", "inventory_published_slot"),
        ("payment-outbox-connector", REPO_ROOT / "java/services/payment-service/src/main/resources/kafka/debezium-connector-payment-outbox.json", "payment_service", "payment_outbox_slot"),
    ]
    owners = {}
    for name, cfg_path, dbname, slot in connectors:
        raw = json.loads(cfg_path.read_text(encoding="utf-8"))
        cfg = raw["config"]
        cfg.update({
            "database.hostname": "step9-postgres",
            "database.port": "5432",
            "database.user": "postgres",
            "database.password": PG_PASS,
            "database.dbname": dbname,
            "heartbeat.interval.ms": "2000",
        })
        code, body, _ = http_req(f"http://127.0.0.1:{PORT_CONNECT1}/connectors", method="POST", body={"name": name, "config": cfg})
        if code not in (200, 201, 409):
            raise RuntimeError(f"Failed registering {name}: HTTP {code} {body}")

        def is_running(n=name, d=dbname, s=slot):
            c, b, _ = http_req(f"http://127.0.0.1:{PORT_CONNECT1}/connectors/{n}/status")
            if c != 200:
                return False
            st = json.loads(b)
            tasks = st.get("tasks", [])
            if not tasks or tasks[0].get("state") != "RUNNING":
                return False
            active = psql(d, f"SELECT active FROM pg_replication_slots WHERE slot_name='{s}';", check=False)
            if active != "t":
                return False
            return tasks[0].get("worker_id", "unknown")

        worker = until(is_running, f"connector {name} RUNNING", timeout=90)
        owners[name] = worker
        print(f"  -> {name} RUNNING on worker {worker}", flush=True)
    return owners


def seed_fixtures():
    print("[6/7] Seeding Inventory warehouse/SKUs and Order fixtures...", flush=True)
    psql("inventory_service", """
        INSERT INTO warehouse(
            warehouse_id, name, address, is_active, operational_state,
            fulfillment_priority, revision, created_at, updated_at
        ) VALUES (
            'step9-wh', 'Step9 Warehouse', '{"city":"HCM"}'::jsonb, true, 'NORMAL',
            1, 1, now(), now()
        ) ON CONFLICT (warehouse_id) DO NOTHING;
    """)

    # Seed 100 stock-adjustment SKUs (step9-sku-000..099) + 50 Reserve SKUs (step9-res-000..049, qty=5000)
    stock_sql = []
    for i in range(100):
        sku = f"step9-sku-{i:03d}"
        stock_sql.append(
            f"INSERT INTO stock_position(warehouse_id, sku_id, on_hand, available_to_sell, reserved, committed, quarantine, revision, updated_at) "
            f"VALUES ('step9-wh', '{sku}', 50, 50, 0, 0, 0, 1, now()) ON CONFLICT (warehouse_id, sku_id) DO NOTHING;"
        )
    for i in range(50):
        sku = f"step9-res-{i:03d}"
        stock_sql.append(
            f"INSERT INTO stock_position(warehouse_id, sku_id, on_hand, available_to_sell, reserved, committed, quarantine, revision, updated_at) "
            f"VALUES ('step9-wh', '{sku}', 5000, 5000, 0, 0, 0, 1, now()) ON CONFLICT (warehouse_id, sku_id) DO NOTHING;"
        )
    psql("inventory_service", "\n".join(stock_sql))

    # Seed 220 orders + payment attempts in order_service (IDs 900001..900220)
    order_sql = []
    for oid in range(900001, 900221):
        txn = f"TXN_{oid:026d}"
        uid = str(uuid.uuid5(uuid.NAMESPACE_DNS, f"user-{oid}"))
        order_sql.append(f"""
            INSERT INTO orders(
                id, order_code, user_id, checkout_token, pricing_hash, items_hash,
                promotion_campaign_revision, total_amount_minor, total_discount_minor, final_amount_minor,
                inventory_allocation_plan_id, status, payment_status, saga_phase,
                active_payment_attempt_number, active_payment_transaction_id, payment_deadline_at
            ) VALUES (
                {oid}, 'ORD-S9-{oid}', '{uid}'::uuid, 'chk-s9-{oid}', 'sha256:0', 'sha256:0',
                0, 500000, 0, 500000,
                'plan-s9-{oid}', 'PENDING_PAYMENT', 'PENDING', 'WAITING_PAYMENT',
                1, '{txn}', now() + interval '1 hour'
            ) ON CONFLICT (id) DO NOTHING;
            INSERT INTO order_payment_attempts(
                order_id, payment_attempt_number, payment_transaction_id, amount_minor, currency
            ) VALUES ({oid}, 1, '{txn}', 500000, 'VND') ON CONFLICT DO NOTHING;
        """)
    psql("order_service", "\n".join(order_sql))
    print("  -> Seeded 150 Inventory SKUs and 220 Order+PaymentAttempt fixtures.", flush=True)


def make_catalog_event(sku_id, prod_id, revision, name):
    now = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    return json.dumps({
        "specversion": "1.0",
        "id": f"cat-{sku_id}-r{revision}",
        "type": "com.ecommerce.catalog.sku-upserted.v1",
        "source": "/services/product",
        "subject": f"sku/{sku_id}",
        "time": now,
        "datacontenttype": "application/json",
        "sequence": revision,
        "data": {
            "product": {
                "product_id": prod_id, "category_id": "cat-step9",
                "name": name, "slug": sku_id, "status": "ACTIVE",
                "catalog_revision": revision, "updated_at": now, "attributes": {},
            },
            "sku": {
                "sku_id": sku_id, "sku_code": f"CODE-{sku_id}",
                "base_price_vnd": 3000000, "selling_price_vnd": 2500000,
                "status": "ACTIVE", "variant_attributes": {}, "updated_at": now,
            },
            "change_kind": "CREATED",
        },
    })


def make_review_event(prod_id, revision, avg_rating, total_reviews):
    now = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    return json.dumps({
        "specversion": "1.0",
        "id": f"rev-{prod_id}-r{revision}",
        "type": "com.ecommerce.review.metrics-updated.v1",
        "source": "/services/review",
        "subject": f"products/{prod_id}",
        "time": now,
        "datacontenttype": "application/json",
        "sequence": revision,
        "data": {
            "product_id": prod_id,
            "average_rating": avg_rating,
            "total_reviews": total_reviews,
            "review_revision": revision,
        },
    })


def make_payment_outbox_sql(order_ids, created_at_expr="now()"):
    stmts = []
    event_ids = {}
    now = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    for oid in order_ids:
        eid = str(uuid.uuid4())
        event_ids[oid] = eid
        txn = f"TXN_{oid:026d}"
        payload = json.dumps({
            "specversion": "1.0",
            "id": eid,
            "source": "/services/payment",
            "type": "com.ecommerce.payment.transaction.succeeded.v2",
            "dataschema": "/contracts/events/payment/v2/schemas/payment-succeeded.schema.json",
            "subject": f"payments/{txn}",
            "time": now,
            "datacontenttype": "application/json",
            "data": {
                "schema_version": 2,
                "order_id": str(oid),
                "payment_transaction_id": txn,
                "payment_attempt_number": 1,
                "financial_state_version": 1,
                "amount": {"amount_minor": 500000, "currency": "VND"},
                "provider_reference": f"pi_step9_{oid}",
                "occurred_at": now,
            },
        }).replace("'", "''")
        stmts.append(f"""
            INSERT INTO public.outbox_events(
                event_id, aggregate_type, aggregate_id, event_type, partition_key,
                schema_version, headers, payload, created_at
            ) VALUES (
                '{eid}'::uuid, 'Payment', '{txn}', 'com.ecommerce.payment.transaction.succeeded.v2',
                '{oid}', 2, '{{}}'::jsonb, '{payload}'::jsonb, {created_at_expr}
            );
        """)
    return "\n".join(stmts), event_ids


def send_stock_adjustment(sku_id, direction, seq_tag):
    corr = f"step9-stock-adj-{seq_tag}-{uuid.uuid4().hex[:8]}"
    return http_req(
        f"http://127.0.0.1:{PORT_INVENTORY}/api/v1/admin/inventory/stock-adjustments",
        method="POST",
        headers={
            "X-User-Id": "step9-admin", "X-User-Roles": "ADMIN",
            "X-Request-Id": corr, "X-Correlation-ID": corr, "X-Causation-ID": corr,
            "Idempotency-Key": corr,
        },
        body={
            "warehouse_id": "step9-wh", "sku_id": sku_id, "direction": direction,
            "quantity": 1, "adjustment_case_id": "step9", "adjustment_line_id": seq_tag,
            "reason": "COUNT_GAIN" if direction == "INCREASE" else "COUNT_LOSS",
            "evidence_reference": f"step9/{corr}",
        },
        timeout=10.0,
    )


def send_reserve(order_idx, sku_id):
    corr = f"step9-reserve-{order_idx:05d}-{uuid.uuid4().hex[:8]}"
    return http_req(
        f"http://127.0.0.1:{PORT_INVENTORY}/internal/inventory/v1/reservations",
        method="POST",
        headers={
            "X-Service-Identity": "order-service",
            "X-Request-Id": corr, "X-Correlation-ID": corr, "X-Causation-ID": corr,
            "Idempotency-Key": corr,
        },
        body={
            "order_id": f"s9-res-ord-{order_idx}",
            "allocation_plan_id": f"plan-{order_idx}",
            "lines": [{"order_line_id": f"line-{order_idx}", "sku_id": sku_id, "quantity": 1, "warehouse_id": "step9-wh"}],
        },
        timeout=10.0,
    )


def insert_notification_outbox(count, prefix):
    now = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    rows = []
    for i in range(count):
        eid = str(uuid.uuid4())
        uid = f"user-{i % 40:03d}"
        payload = json.dumps({
            "specversion": "1.0", "id": eid, "source": "/services/notification",
            "type": "com.ecommerce.notification.delivered.v1",
            "subject": f"users/{uid}", "time": now, "datacontenttype": "application/json",
            "data": {"user_id": uid, "notification_id": eid, "channel": "email", "delivered_at": now},
        }).replace("'", "''")
        rows.append(f"('{eid}'::uuid, 'Notification', '{uid}', 'com.ecommerce.notification.delivered.v1', '{payload}'::jsonb)")
    psql(
        "notification_db",
        "INSERT INTO outbox(id, aggregatetype, aggregateid, type, payload) VALUES " + ",\n".join(rows) + ";",
    )


def push_cart_streams(events_per_bucket, cycle_start):
    now = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    cmds = []
    for b in range(64):
        key = f"cart:v2:{{b{b:02d}}}:outbox"
        cart_id = f"cart-b{b:02d}"
        user_id = f"user-b{b:02d}"
        for k in range(events_per_bucket):
            cyc = cycle_start + k
            payload = json.dumps({
                "cart_id": cart_id, "user_id": user_id,
                "abandonment_cycle": cyc, "occurred_at": now,
            })
            cmds.append(f'XADD "{key}" * event_type CART_ABANDONED payload \'{payload}\'')
    # Execute batched via redis-cli --pipe / stdin
    run(
        ["docker", "exec", "-i", "step9-redis", "redis-cli", "-a", REDIS_PASS, "--no-auth-warning"],
        input_text="\n".join(cmds) + "\n",
    )


def send_signed_stripe_webhook(event_id):
    body = json.dumps({
        "id": event_id,
        "object": "event",
        "api_version": "2026-08-26.dahlia",
        "type": "payment_intent.succeeded",
        "created": int(time.time()),
        "data": {"object": {"id": f"pi_{event_id}", "object": "payment_intent", "amount": 500000, "currency": "vnd", "metadata": {}}},
    })
    ts = str(int(time.time()))
    sig = hmac.new(STRIPE_WEBHOOK_SECRET.encode("utf-8"), f"{ts}.{body}".encode("utf-8"), hashlib.sha256).hexdigest()
    return http_req(
        f"http://127.0.0.1:{PORT_PAYMENT}/v1/payments/webhook/stripe",
        method="POST",
        headers={"Content-Type": "application/json", "Stripe-Signature": f"t={ts},v1={sig}"},
        body=body,
        timeout=10.0,
    )


def run_part_a_mixed_benchmark(tmpdir: Path):
    print("\n=== PART A: 3-Phase Mixed-Workload Benchmark (Sustained -> Burst -> Drain) ===", flush=True)
    res_data = {}

    # Shared Reserve API background driver during Phase 1 + Phase 2 (20 req/s target)
    reserve_stop = threading.Event()
    reserve_latencies = []
    reserve_statuses = {}
    reserve_lock = threading.Lock()

    def reserve_worker():
        idx = 1
        while not reserve_stop.is_set():
            t0 = time.perf_counter()
            sku = f"step9-res-{idx % 50:03d}"
            code, _, lat = send_reserve(idx, sku)
            with reserve_lock:
                reserve_latencies.append(lat)
                reserve_statuses[str(code)] = reserve_statuses.get(str(code), 0) + 1
            idx += 1
            sleep_s = max(0.0, 0.05 - (time.perf_counter() - t0))
            if sleep_s > 0:
                reserve_stop.wait(sleep_s)

    # Track PG long-held idle-in-tx (>500ms) samples in notification_db during active load
    # (normal 3-phase lease claim/confirm transactions take ~5-15ms; baseline bug held TX >5,000ms across Kafka send)
    long_idle_in_tx_samples = []
    raw_idle_in_tx_samples = []
    pg_monitor_stop = threading.Event()

    def pg_monitor():
        while not pg_monitor_stop.is_set():
            val = psql(
                "notification_db",
                "SELECT count(*) FILTER (WHERE clock_timestamp() - xact_start > interval '500 milliseconds'), "
                "count(*) FROM pg_stat_activity WHERE datname='notification_db' AND state='idle in transaction';",
                check=False,
            )
            if "|" in val:
                p0, p1 = val.split("|", 1)
                if p0.isdigit() and p1.isdigit():
                    long_idle_in_tx_samples.append(int(p0))
                    raw_idle_in_tx_samples.append(int(p1))
            pg_monitor_stop.wait(0.5)

    res_thread = threading.Thread(target=reserve_worker, daemon=True)
    pg_thread = threading.Thread(target=pg_monitor, daemon=True)
    res_thread.start()
    pg_thread.start()

    try:
        # ── Phase 1: Sustained Mixed Load ──
        print("  [Phase 1] Running Sustained Mixed Load across all 4 flows...", flush=True)
        t_p1 = time.perf_counter()

        # 1a. Catalog 100 initial SKUs (matching Inventory step9-sku-000..099) + 100 more SKUs (step9-cat-000..099)
        cat_lines_p1 = []
        for i in range(100):
            sku = f"step9-sku-{i:03d}"
            prod = f"prod-{i % 25:02d}"
            cat_lines_p1.append(f"{sku}\t{make_catalog_event(sku, prod, 1, f'Step9 Product {i}')}")
        for i in range(100):
            sku = f"step9-cat-{i:03d}"
            prod = f"prod-cat-{i % 20:02d}"
            cat_lines_p1.append(f"{sku}\t{make_catalog_event(sku, prod, 1, f'Step9 Catalog {i}')}")
        cat_p1 = run_kafka_driver(tmpdir, ["produce-batch", "/tmpwork/admin.properties", "t.product.events"], "\n".join(cat_lines_p1) + "\n")

        # 1b. Wait briefly for Search to index initial SKUs, then run concurrent Stock, Review, Payment, Notification, Cart, Webhook
        time.sleep(3)

        def stock_p1_fn():
            ok = 0; errs = 0; lats = []
            for i in range(100):
                c, _, l = send_stock_adjustment(f"step9-sku-{i:03d}", "INCREASE", f"p1-{i}")
                lats.append(l)
                if 200 <= c < 300: ok += 1
                else: errs += 1
            return {"ok": ok, "errors": errs, "p95Ms": pct(lats, 0.95), "p99Ms": pct(lats, 0.99)}

        def review_p1_fn():
            lines = []
            for p_idx in range(25):
                prod = f"prod-{p_idx:02d}"
                for rev in range(1, 5):
                    lines.append(f"{prod}\t{make_review_event(prod, rev, round(3.5 + rev * 0.3, 1), rev * 5)}")
            return run_kafka_driver(tmpdir, ["produce-batch", "/tmpwork/admin.properties", "t.review.events"], "\n".join(lines) + "\n")

        def payment_p1_fn():
            sql_txt, eids = make_payment_outbox_sql(range(900001, 900101))
            psql("payment_service", sql_txt)
            # Also send 20 signed Stripe webhooks over HTTP
            wh_ok = 0; wh_lats = []
            for w in range(20):
                c, _, l = send_signed_stripe_webhook(f"evt_s9_p1_{w:03d}")
                wh_lats.append(l)
                if c == 200: wh_ok += 1
            return {"outboxInserted": len(eids), "eventIds": eids, "webhooksOk": wh_ok, "webhookP95Ms": pct(wh_lats, 0.95)}

        def notif_p1_fn():
            insert_notification_outbox(300, "p1")
            return {"inserted": 300}

        def cart_p1_fn():
            push_cart_streams(5, 1)  # 64 x 5 = 320 events, cycles 1..5
            return {"pushed": 320}

        with concurrent.futures.ThreadPoolExecutor(max_workers=5) as ex:
            f_stock = ex.submit(stock_p1_fn)
            f_rev = ex.submit(review_p1_fn)
            f_pay = ex.submit(payment_p1_fn)
            f_notif = ex.submit(notif_p1_fn)
            f_cart = ex.submit(cart_p1_fn)
            p1_stock = f_stock.result()
            p1_rev = f_rev.result()
            p1_pay = f_pay.result()
            p1_notif = f_notif.result()
            p1_cart = f_cart.result()

        # Deliberate duplicate payment replay (20 duplicate events straight to t.payment.events.v2)
        dup_lines = []
        now_iso = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
        for oid in range(900001, 900021):
            eid = p1_pay["eventIds"][oid]
            txn = f"TXN_{oid:026d}"
            dup_payload = json.dumps({
                "specversion": "1.0", "id": eid, "source": "/services/payment",
                "type": "com.ecommerce.payment.transaction.succeeded.v2",
                "dataschema": "/contracts/events/payment/v2/schemas/payment-succeeded.schema.json",
                "subject": f"payments/{txn}", "time": now_iso, "datacontenttype": "application/json",
                "data": {
                    "schema_version": 2, "order_id": str(oid), "payment_transaction_id": txn,
                    "payment_attempt_number": 1, "financial_state_version": 1,
                    "amount": {"amount_minor": 500000, "currency": "VND"}, "provider_reference": f"pi_step9_{oid}",
                    "occurred_at": now_iso,
                },
            })
            dup_lines.append(f"{oid}\t{dup_payload}")
        dup_res = run_kafka_driver(tmpdir, ["produce-batch", "/tmpwork/admin.properties", "t.payment.events.v2"], "\n".join(dup_lines) + "\n")

        p1_elapsed = round(time.perf_counter() - t_p1, 2)
        res_data["phase1_sustained"] = {
            "elapsedSec": p1_elapsed,
            "catalog": cat_p1,
            "stock": p1_stock,
            "review": p1_rev,
            "paymentOutboxInserted": p1_pay["outboxInserted"],
            "paymentDuplicateReplaysSent": dup_res["sent"],
            "webhooksOk": p1_pay["webhooksOk"],
            "webhookP95Ms": p1_pay["webhookP95Ms"],
            "notificationInserted": p1_notif["inserted"],
            "cartPushed": p1_cart["pushed"],
        }

        # ── Phase 2: Multi-Flow Simultaneous Burst ──
        print("  [Phase 2] Running Simultaneous Multi-Flow Burst (Catalog + Hot Review + Stock + Payment + Notif + Cart)...", flush=True)
        t_p2 = time.perf_counter()

        def cat_burst_fn():
            lines = []
            # 200 new catalog SKUs + 100 revision-2 updates on existing step9-sku-000..099
            for i in range(100, 300):
                sku = f"step9-cat-{i:03d}"
                prod = f"prod-cat-{i % 20:02d}"
                lines.append(f"{sku}\t{make_catalog_event(sku, prod, 1, f'Burst Catalog {i}')}")
            for i in range(100):
                sku = f"step9-sku-{i:03d}"
                prod = f"prod-{i % 25:02d}"
                lines.append(f"{sku}\t{make_catalog_event(sku, prod, 2, f'Step9 Product {i} v2')}")
            return run_kafka_driver(tmpdir, ["produce-batch", "/tmpwork/admin.properties", "t.product.events"], "\n".join(lines) + "\n")

        def rev_burst_fn():
            # Hot-product burst: 15 hot products x 12 revisions (rev 5..16) = 180 events
            lines = []
            for rev in range(5, 17):
                for p_idx in range(15):
                    prod = f"prod-{p_idx:02d}"
                    lines.append(f"{prod}\t{make_review_event(prod, rev, 4.9, rev * 10)}")
            return run_kafka_driver(tmpdir, ["produce-batch", "/tmpwork/admin.properties", "t.review.events"], "\n".join(lines) + "\n")

        def stock_burst_fn():
            ok = 0; errs = 0; lats = []
            with concurrent.futures.ThreadPoolExecutor(max_workers=8) as sub:
                futs = [sub.submit(send_stock_adjustment, f"step9-sku-{i:03d}", "INCREASE", f"p2-{i}") for i in range(100)]
                for f in futs:
                    c, _, l = f.result()
                    lats.append(l)
                    if 200 <= c < 300: ok += 1
                    else: errs += 1
            return {"ok": ok, "errors": errs, "p95Ms": pct(lats, 0.95), "p99Ms": pct(lats, 0.99)}

        def pay_burst_fn():
            sql_txt, eids = make_payment_outbox_sql(range(900101, 900161))
            psql("payment_service", sql_txt)
            return {"outboxInserted": len(eids)}

        def notif_burst_fn():
            insert_notification_outbox(400, "p2")
            return {"inserted": 400}

        def cart_burst_fn():
            push_cart_streams(5, 6)  # 64 x 5 = 320 events, cycles 6..10
            return {"pushed": 320}

        with concurrent.futures.ThreadPoolExecutor(max_workers=6) as ex:
            fc = ex.submit(cat_burst_fn)
            fr = ex.submit(rev_burst_fn)
            fs = ex.submit(stock_burst_fn)
            fp = ex.submit(pay_burst_fn)
            fn = ex.submit(notif_burst_fn)
            fk = ex.submit(cart_burst_fn)
            p2_cat = fc.result()
            p2_rev = fr.result()
            p2_stock = fs.result()
            p2_pay = fp.result()
            p2_notif = fn.result()
            p2_cart = fk.result()

        p2_elapsed = round(time.perf_counter() - t_p2, 2)
        res_data["phase2_burst"] = {
            "elapsedSec": p2_elapsed,
            "catalog": p2_cat,
            "review": p2_rev,
            "stock": p2_stock,
            "paymentOutboxInserted": p2_pay["outboxInserted"],
            "notificationInserted": p2_notif["inserted"],
            "cartPushed": p2_cart["pushed"],
        }

        # Stop Reserve background traffic before Phase 3 so dirty queue can drain cleanly to 0
        reserve_stop.set()
        res_thread.join(timeout=10)

        # ── Phase 3: Drain & 3-Layer End-to-End Business Reconciliation ──
        print("  [Phase 3] Measuring Drain Time & 3-Layer Business Reconciliation...", flush=True)
        t_drain_start = time.perf_counter()

        groups_to_watch = "search-indexer,order-payment-consumer,payment-outbox-receipts,payment-webhook-processor"

        def all_drained():
            lag = run_kafka_driver(tmpdir, ["group-lag", "/tmpwork/admin.properties", groups_to_watch])
            total_lag = sum(g["totalLag"] for g in lag["groups"].values())
            notif_unpub = int(psql("notification_db", "SELECT count(*) FROM outbox WHERE published_at IS NULL;"))
            inv_dirty = int(psql("inventory_service", "SELECT count(*) FROM sku_availability_dirty;"))
            inv_readiness = int(psql("inventory_service", "SELECT count(*) FROM readiness_publication_task WHERE completed_at IS NULL;"))
            inv_unseq = int(psql("inventory_service", "SELECT count(*) FROM outbox_event WHERE sequence IS NULL;"))
            pay_receipts = int(psql("payment_service", "SELECT count(*) FROM outbox_delivery_receipts;"))
            ord_consumed = int(psql("order_service", "SELECT count(*) FROM order_consumed_events WHERE source='/services/payment';"))
            ok = (
                total_lag == 0
                and notif_unpub == 0
                and inv_dirty == 0
                and inv_readiness == 0
                and inv_unseq == 0
                and pay_receipts >= 160
                and ord_consumed >= 160
            )
            if not ok:
                print(
                    f"    [drain wait] lag={total_lag} ({ {k: v['totalLag'] for k, v in lag['groups'].items()} }) "
                    f"notif_unpub={notif_unpub} inv_dirty={inv_dirty} inv_readiness={inv_readiness} inv_unseq={inv_unseq} "
                    f"pay_receipts={pay_receipts} ord_consumed={ord_consumed}",
                    flush=True,
                )
            return ok

        until(all_drained, "Phase 3 full drain", timeout=120, interval=2.0)
        drain_sec = round(time.perf_counter() - t_drain_start, 2)

        # Wait for Inventory OutboxVerifier to catch up to max published_event.sequence
        def verifier_caught_up():
            row = psql("inventory_service", """
                SELECT (SELECT coalesce(max(sequence), 0) FROM published_event),
                       (SELECT kafka_verified_sequence FROM export_retention WHERE id=1),
                       (SELECT coalesce(failure_kind, 'OK') FROM outbox_verification_status WHERE id=1);
            """)
            max_seq, ver_seq, fk = row.split("|")
            return int(max_seq) > 0 and int(ver_seq) >= int(max_seq) and fk == "OK"

        until(verifier_caught_up, "Inventory OutboxVerifier catch-up", timeout=60, interval=2.0)

        # Refresh ES & verify 100% convergence across Search (Catalog + Review + Stock)
        http_req(f"http://127.0.0.1:{PORT_ES}/products/_refresh", method="POST")
        # Check hot-product SKUs (prod-00..14 -> step9-sku-000..099) have catalog_revision=2, review_revision=16 (for prod-00..14) / 4 (for prod-15..24), and in_stock=true
        _, es_raw, _ = http_req(
            f"http://127.0.0.1:{PORT_ES}/products/_search",
            method="POST",
            body={"size": 500, "query": {"match_all": {}}},
        )
        es_hits = json.loads(es_raw)["hits"]["hits"]
        es_by_id = {h["_id"]: h["_source"] for h in es_hits}

        stock_skus_ok = 0
        hot_review_ok = 0
        for i in range(100):
            doc = es_by_id.get(f"step9-sku-{i:03d}")
            if not doc:
                continue
            expected_rev = 16 if (i % 25) < 15 else 4
            if doc.get("catalog_revision") == 2 and doc.get("is_in_stock") is True:
                stock_skus_ok += 1
            if doc.get("review_revision") == expected_rev:
                hot_review_ok += 1
        burst_cat_ok = sum(1 for i in range(300) if f"step9-cat-{i:03d}" in es_by_id)
        skeleton_docs = sum(1 for doc in es_by_id.values() if not doc.get("name"))

        # Check Inventory OutboxVerifier exact status
        ver_row = psql("inventory_service", """
            SELECT (SELECT coalesce(max(sequence), 0) FROM published_event),
                   (SELECT kafka_verified_sequence FROM export_retention WHERE id=1),
                   (SELECT count(*) FROM outbox_verification_checkpoint WHERE bootstrap_offset > 0),
                   (SELECT coalesce(failure_kind, 'NONE') FROM outbox_verification_status WHERE id=1);
        """).split("|")

        # Check Payment receipts & Order consumed + workflow messages (dedup check!)
        pay_receipts_cnt = int(psql("payment_service", "SELECT count(*) FROM outbox_delivery_receipts;"))
        ord_consumed_cnt = int(psql("order_service", "SELECT count(*) FROM order_consumed_events WHERE source='/services/payment';"))
        ord_wf_msgs = int(psql("order_service", "SELECT count(*) FROM order_workflow_messages;"))

        # Check Notification outbox (700/700 published, 0 leaked leases)
        notif_pub = int(psql("notification_db", "SELECT count(*) FROM outbox WHERE published_at IS NOT NULL;"))
        notif_leaked = int(psql("notification_db", "SELECT count(*) FROM outbox WHERE published_at IS NULL OR claimed_by IS NOT NULL;"))

        # Check Cart topic (640/640 across 8 partitions, 0 ordering violations)
        until(lambda: run_kafka_driver(tmpdir, ["dump-topic", "/tmpwork/admin.properties", "t.cart.events", "4000"])["totalRecords"] >= 640, "Cart 640 events on Kafka", timeout=45, interval=2.0)
        cart_dump = run_kafka_driver(tmpdir, ["dump-topic", "/tmpwork/admin.properties", "t.cart.events", "4000"])

        # Final lag & WAL snapshot
        final_lag = run_kafka_driver(tmpdir, ["group-lag", "/tmpwork/admin.properties", groups_to_watch])
        wal_bytes = int(psql("inventory_service", "SELECT coalesce(max(pg_wal_lsn_diff(pg_current_wal_lsn(), confirmed_flush_lsn)), 0) FROM pg_replication_slots;"))

    finally:
        reserve_stop.set()
        pg_monitor_stop.set()
        res_thread.join(timeout=5)
        pg_thread.join(timeout=5)

    res_p50 = pct(reserve_latencies, 0.50)
    res_p95 = pct(reserve_latencies, 0.95)
    res_p99 = pct(reserve_latencies, 0.99)
    res_503 = reserve_statuses.get("503", 0)
    max_long_idle_in_tx = max(long_idle_in_tx_samples) if long_idle_in_tx_samples else 0
    max_raw_idle_in_tx = max(raw_idle_in_tx_samples) if raw_idle_in_tx_samples else 0

    reconcile = {
        "drainSec": drain_sec,
        "reserveApi": {
            "totalRequests": len(reserve_latencies),
            "statuses": reserve_statuses,
            "http503": res_503,
            "p50Ms": res_p50, "p95Ms": res_p95, "p99Ms": res_p99,
            "sloPassed": res_p95 <= 200.0 and res_p99 <= 500.0 and res_503 == 0,
        },
        "searchReconciliation": {
            "totalIndexedDocs": len(es_by_id),
            "stockAndCatalogV2Converged": f"{stock_skus_ok}/100",
            "reviewHotRevisionConverged": f"{hot_review_ok}/100",
            "burstCatalogConverged": f"{burst_cat_ok}/300",
            "skeletonDocs": skeleton_docs,
        },
        "inventoryOutboxVerifier": {
            "maxPublishedSequence": int(ver_row[0]),
            "kafkaVerifiedSequence": int(ver_row[1]),
            "bootstrapGaps": int(ver_row[2]),
            "failureKind": ver_row[3],
        },
        "paymentAndOrderReconciliation": {
            "paymentDeliveryReceipts": pay_receipts_cnt,
            "orderConsumedUnique": ord_consumed_cnt,
            "orderWorkflowMessages": ord_wf_msgs,
            "duplicateReplaysDeduped": 20 if ord_consumed_cnt == 160 and ord_wf_msgs == 160 else -1,
        },
        "notificationReconciliation": {
            "publishedRows": notif_pub,
            "leakedOrUnpublishedRows": notif_leaked,
            "maxPgLongIdleInTxOver500ms": max_long_idle_in_tx,
            "maxPgRawIdleInTxSamples": max_raw_idle_in_tx,
            "pgSamplesCollected": len(long_idle_in_tx_samples),
        },
        "cartReconciliation": {
            "kafkaTotalRecords": cart_dump["totalRecords"],
            "perPartition": cart_dump["perPartition"],
            "outOfOrderByKey": cart_dump["outOfOrderByKey"],
        },
        "clusterHealth": {
            "underReplicatedPartitions": final_lag["underReplicatedPartitions"],
            "maxWalUnconfirmedBytes": wal_bytes,
            "groupLags": {k: v["totalLag"] for k, v in final_lag["groups"].items()},
        },
    }
    res_data["phase3_drain_and_reconcile"] = reconcile

    # Hard assertions for Part A
    assert stock_skus_ok == 100, f"Expected 100/100 stock+catalog v2, got {stock_skus_ok}"
    assert hot_review_ok == 100, f"Expected 100/100 review revisions, got {hot_review_ok}"
    assert burst_cat_ok == 300, f"Expected 300/300 burst catalog SKUs, got {burst_cat_ok}"
    assert skeleton_docs == 0, f"Found {skeleton_docs} skeleton docs!"
    assert int(ver_row[1]) >= int(ver_row[0]) and int(ver_row[2]) == 0 and ver_row[3] == "NONE", f"Verifier mismatch: {ver_row}"
    assert pay_receipts_cnt == 160 and ord_consumed_cnt == 160 and ord_wf_msgs == 160, f"Payment/Order mismatch: receipts={pay_receipts_cnt} consumed={ord_consumed_cnt} wf={ord_wf_msgs}"
    assert notif_pub == 700 and notif_leaked == 0 and max_long_idle_in_tx == 0, f"Notification mismatch: pub={notif_pub} leaked={notif_leaked} longIdleInTx={max_long_idle_in_tx}"
    assert cart_dump["totalRecords"] == 640 and cart_dump["outOfOrderByKey"] == 0, f"Cart mismatch: {cart_dump}"
    assert res_503 == 0, f"Unexpected Reserve HTTP 503: {res_503}"
    print(f"  -> PART A PASSED! Drain={drain_sec}s, Reserve p95/p99={res_p95}/{res_p99}ms (0x503), all 5 flows 100% reconciled.", flush=True)
    return res_data


def run_part_b_chaos_drills(tmpdir: Path, initial_connect_owners: dict):
    print("\n=== PART B: 6 Live Chaos / Fault-Injection Drills ===", flush=True)
    drills = {}

    # ── Drill 9.1: Stop 1/3 Kafka broker under active load (RF=3, min.ISR=2) ──
    print("  [Drill 9.1] Stopping step9-kafka3 (1/3 broker down) under active load...", flush=True)
    run(["docker", "stop", "step9-kafka3"])
    time.sleep(3)
    lag_down = run_kafka_driver(tmpdir, ["group-lag", "/tmpwork/admin.properties", "order-payment-consumer"])
    urp_during_outage = lag_down["underReplicatedPartitions"]
    assert urp_during_outage > 0, "Expected under-replicated partitions when 1/3 broker is stopped"

    # Produce 10 payment orders via CDC + 20 stock adjustments while broker 3 is DOWN
    sql_91, _ = make_payment_outbox_sql(range(900161, 900171))
    psql("payment_service", sql_91)
    adj_ok = sum(1 for i in range(20) if 200 <= send_stock_adjustment(f"step9-sku-{i:03d}", "INCREASE", f"d91-{i}")[0] < 300)
    until(lambda: int(psql("order_service", "SELECT count(*) FROM order_consumed_events WHERE source='/services/payment' AND order_id BETWEEN 900161 AND 900170;")) == 10, "Drill 9.1 orders applied while broker 3 down", timeout=45)

    # Restart broker 3 and measure ISR recovery to 0 URP
    t_rec = time.perf_counter()
    run(["docker", "start", "step9-kafka3"])
    until(lambda: run_kafka_driver(tmpdir, ["group-lag", "/tmpwork/admin.properties", "order-payment-consumer"])["underReplicatedPartitions"] == 0, "Drill 9.1 ISR recovery to 0 URP", timeout=90, interval=2.0)
    isr_recovery_sec = round(time.perf_counter() - t_rec, 2)
    drills["9_1_broker_restart"] = {
        "passed": True,
        "urpDuringOutage": urp_during_outage,
        "stockAdjustmentsAcceptedDuringOutage": f"{adj_ok}/20",
        "ordersAppliedDuringOutage": "10/10",
        "isrRecoverySec": isr_recovery_sec,
    }
    print(f"    -> Drill 9.1 PASS: URP={urp_during_outage} during outage, 10/10 orders & {adj_ok}/20 stock succeeded, ISR recovered in {isr_recovery_sec}s.", flush=True)

    # ── Drill 9.2: Kill 1/2 Kafka Connect worker & verify automatic task failover ──
    print("  [Drill 9.2] Killing step9-connect2 (1/2 Connect worker) & verifying failover...", flush=True)
    t_fo = time.perf_counter()
    run(["docker", "stop", "step9-connect2"])

    def both_connectors_on_connect1():
        for name in ("inventory-outbox-connector", "payment-outbox-connector"):
            c, b, _ = http_req(f"http://127.0.0.1:{PORT_CONNECT1}/connectors/{name}/status")
            if c != 200:
                return False
            st = json.loads(b)
            tasks = st.get("tasks", [])
            if not tasks or tasks[0].get("state") != "RUNNING" or "step9-connect1" not in tasks[0].get("worker_id", ""):
                return False
        return True

    until(both_connectors_on_connect1, "Drill 9.2 Connect failover to step9-connect1", timeout=90, interval=2.0)
    failover_sec = round(time.perf_counter() - t_fo, 2)
    # Prove live CDC flow continues through surviving worker
    sql_92, _ = make_payment_outbox_sql(range(900171, 900181))
    psql("payment_service", sql_92)
    until(lambda: int(psql("order_service", "SELECT count(*) FROM order_consumed_events WHERE source='/services/payment' AND order_id BETWEEN 900171 AND 900180;")) == 10, "Drill 9.2 orders after Connect failover", timeout=45)
    run(["docker", "start", "step9-connect2"])
    until(lambda: http_req(f"http://127.0.0.1:{PORT_CONNECT2}/connectors")[0] == 200, "Connect worker 2 rejoin", timeout=120)
    drills["9_2_connect_worker_failover"] = {
        "passed": True,
        "initialOwners": initial_connect_owners,
        "failoverToSurvivingWorkerSec": failover_sec,
        "ordersRelayedAfterFailover": "10/10",
        "worker2Rejoined": True,
    }
    print(f"    -> Drill 9.2 PASS: Both connectors failed over to step9-connect1 in {failover_sec}s, 10/10 orders relayed.", flush=True)

    # ── Drill 9.3: Consumer restart under load (search-service + order-service) ──
    print("  [Drill 9.3] Restarting step9-search & step9-order under active messages...", flush=True)
    # Produce 10 orders + 20 catalog updates (rev 3), immediately restart both consumers
    sql_93, _ = make_payment_outbox_sql(range(900181, 900191))
    psql("payment_service", sql_93)
    cat_93 = [f"step9-sku-{i:03d}\t{make_catalog_event(f'step9-sku-{i:03d}', f'prod-{i % 25:02d}', 3, f'Step9 Restart v3 {i}')}" for i in range(20)]
    run_kafka_driver(tmpdir, ["produce-batch", "/tmpwork/admin.properties", "t.product.events"], "\n".join(cat_93) + "\n")

    t_cr = time.perf_counter()
    run(["docker", "restart", "step9-search", "step9-order"])
    until(lambda: http_req(f"http://127.0.0.1:{PORT_SEARCH}/actuator/health")[0] == 200, "search-service restart", timeout=120)
    until(lambda: http_req(f"http://127.0.0.1:{PORT_ORDER}/actuator/health")[0] == 200, "order-service restart", timeout=120)
    until(lambda: int(psql("order_service", "SELECT count(*) FROM order_consumed_events WHERE source='/services/payment' AND order_id BETWEEN 900181 AND 900190;")) == 10, "Drill 9.3 orders after consumer restart", timeout=60)

    def search_v3_converged():
        http_req(f"http://127.0.0.1:{PORT_ES}/products/_refresh", method="POST")
        _, raw, _ = http_req(f"http://127.0.0.1:{PORT_ES}/products/_search", method="POST", body={"size": 100, "query": {"term": {"catalog_revision": 3}}})
        return json.loads(raw)["hits"]["total"]["value"] == 20

    until(search_v3_converged, "Drill 9.3 Search v3 after restart", timeout=60)
    restart_rec_sec = round(time.perf_counter() - t_cr, 2)
    drills["9_3_consumer_restart"] = {
        "passed": True,
        "ordersConverged": "10/10",
        "searchCatalogV3Converged": "20/20",
        "recoverySec": restart_rec_sec,
    }
    print(f"    -> Drill 9.3 PASS: Both consumers restarted & converged 100% in {restart_rec_sec}s.", flush=True)

    # ── Drill 9.4: Downstream Faults (Order DB Row-Lock + ES 3s Pause) ──
    print("  [Drill 9.4] Injecting Order DB row-lock (order 900191) & ES 3s pause...", flush=True)
    # 9.4a: Hold FOR UPDATE lock on order 900191 for 7s while sending orders 900191..900198 across 6 partitions
    lock_proc = subprocess.Popen(
        ["docker", "exec", "-i", "step9-postgres", "psql", "-X", "-U", "postgres", "-d", "order_service"],
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
    )
    lock_proc.stdin.write("BEGIN; SELECT id FROM orders WHERE id = 900191 FOR UPDATE; SELECT pg_sleep(7); COMMIT;\n")
    lock_proc.stdin.flush()
    time.sleep(1.0)
    sql_94, _ = make_payment_outbox_sql(range(900191, 900199))
    psql("payment_service", sql_94)
    time.sleep(3.5)
    # Check how many healthy orders (900192..900198) completed WHILE 900191 is still locked!
    healthy_during_lock = int(psql("order_service", "SELECT count(*) FROM order_consumed_events WHERE source='/services/payment' AND order_id BETWEEN 900192 AND 900198;"))
    locked_during_lock = int(psql("order_service", "SELECT count(*) FROM order_consumed_events WHERE source='/services/payment' AND order_id = 900191;"))
    lock_proc.communicate(timeout=15)
    until(lambda: int(psql("order_service", "SELECT count(*) FROM order_consumed_events WHERE source='/services/payment' AND order_id BETWEEN 900191 AND 900198;")) == 8, "Drill 9.4 locked order recovery", timeout=45)
    assert healthy_during_lock > 0, f"Expected healthy orders on other partitions to progress during lock, got {healthy_during_lock}"

    # 9.4b: Pause ES for 3s while sending 15 review updates (rev 17)
    run(["docker", "pause", "step9-es"])
    rev_94 = [f"prod-{i:02d}\t{make_review_event(f'prod-{i:02d}', 17, 5.0, 200)}" for i in range(15)]
    run_kafka_driver(tmpdir, ["produce-batch", "/tmpwork/admin.properties", "t.review.events"], "\n".join(rev_94) + "\n")
    time.sleep(3.0)
    run(["docker", "unpause", "step9-es"])

    def review_17_converged():
        http_req(f"http://127.0.0.1:{PORT_ES}/products/_refresh", method="POST")
        _, raw, _ = http_req(f"http://127.0.0.1:{PORT_ES}/products/_search", method="POST", body={"size": 200, "query": {"term": {"review_revision": 17}}})
        # 15 hot products x 4 SKUs each (100 SKUs across 25 products -> 4 SKUs/product -> 60 SKUs)
        return json.loads(raw)["hits"]["total"]["value"] == 60

    until(review_17_converged, "Drill 9.4 Search ES pause recovery (rev 17)", timeout=60)
    drills["9_4_downstream_faults"] = {
        "passed": True,
        "orderRowLock": {
            "lockedOrderId": 900191,
            "lockedOrderAppliedDuringLock": locked_during_lock,
            "healthyOrdersCompletedDuringLock": f"{healthy_during_lock}/7",
            "allOrdersConvergedAfterUnlock": "8/8",
        },
        "esPause3s": {
            "reviewRev17SkusConverged": "60/60",
        },
    }
    print(f"    -> Drill 9.4 PASS: Order row-lock allowed {healthy_during_lock}/7 healthy orders during lock (8/8 after unlock); ES 3s pause recovered 60/60 SKUs.", flush=True)

    # ── Drill 9.5: DLQ Failure, Offset Hold & Recovery (Step 2 on user-service) ──
    print("  [Drill 9.5] Revoking DLQ Write ACL for user-service (Step 2 offset hold & recovery)...", flush=True)
    run([
        "docker", "exec", "step9-kafka1", "kafka-acls",
        "--bootstrap-server", BOOTSTRAP, "--command-config", "/etc/kafka/admin.properties",
        "--remove", "--force", "--allow-principal", "User:user-service",
        "--operation", "Write", "--topic", "t.auth.events.dlq",
    ])
    time.sleep(1.5)
    # Send 1 poison invalid JSON + 1 valid event on the SAME key (same partition)
    same_key = "step9-dlq-user-key"
    valid_uid = str(uuid.uuid4())
    now_iso_95 = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    valid_auth = json.dumps({
        "specversion": "1.0", "id": str(uuid.uuid4()),
        "type": "com.ecommerce.auth.user-verified-success.v1",
        "source": "/services/auth", "subject": f"users/{valid_uid}",
        "time": now_iso_95,
        "datacontenttype": "application/json",
        "data": {"user_id": valid_uid, "verified_at": now_iso_95},
    })
    run_kafka_driver(
        tmpdir, ["produce-batch", "/tmpwork/admin.properties", "t.auth.events"],
        f"{same_key}\t{{not-valid-json-poison\n{same_key}\t{valid_auth}\n",
    )

    def dlq_fail_metric():
        _, mtxt, _ = http_req(f"http://127.0.0.1:{PORT_USER_INTERNAL}/metrics")
        m = re.search(r'user_kafka_dlq_publish_total\{[^}]*outcome="failed"[^}]*\}\s+([0-9.]+)', mtxt)
        return float(m.group(1)) if m else 0.0

    until(lambda: dlq_fail_metric() >= 1.0, "Drill 9.5 user_kafka_dlq_publish_total{outcome=failed} >= 1", timeout=30)
    lag_blocked = run_kafka_driver(tmpdir, ["group-lag", "/tmpwork/admin.properties", "user-service"])
    user_lag_while_dlq_down = lag_blocked["groups"]["user-service"]["totalLag"]
    assert user_lag_while_dlq_down >= 2, f"Expected user-service to hold source offset (lag >= 2), got {user_lag_while_dlq_down}"
    valid_user_while_blocked = int(psql("user_service", f'SELECT count(*) FROM "user".user_profiles WHERE id=\'{valid_uid}\'::uuid;'))
    assert valid_user_while_blocked == 0, "Trailing valid event should NOT be processed while poison record is held!"

    # Restore Write ACL via Step 8 KafkaInit!
    run_kafka_init(mode="apply", include_pws=True)
    until(lambda: run_kafka_driver(tmpdir, ["group-lag", "/tmpwork/admin.properties", "user-service"])["groups"]["user-service"]["totalLag"] == 0, "Drill 9.5 user-service recovery after DLQ ACL restored", timeout=45)
    dlq_dump = run_kafka_driver(tmpdir, ["dump-topic", "/tmpwork/admin.properties", "t.auth.events.dlq", "3000"])
    valid_user_after_restore = int(psql("user_service", f'SELECT count(*) FROM "user".user_profiles WHERE id=\'{valid_uid}\'::uuid;'))
    assert dlq_dump["totalRecords"] == 1, f"Expected exactly 1 poison record in t.auth.events.dlq, got {dlq_dump['totalRecords']}"
    assert valid_user_after_restore == 1, f"Expected trailing valid user {valid_uid} bootstrapped after DLQ restore!"
    assert any("x-dlq-source-partition=" in s and "x-dlq-source-offset=" in s for s in dlq_dump["samples"]), f"Missing Step 2 DLQ headers: {dlq_dump['samples']}"
    drills["9_5_dlq_failure_and_recovery"] = {
        "passed": True,
        "dlqFailedAttemptsObserved": dlq_fail_metric(),
        "sourceLagHeldWhileDlqDown": user_lag_while_dlq_down,
        "trailingValidUserHeldWhileDlqDown": valid_user_while_blocked == 0,
        "trailingValidUserBootstrappedAfterRestore": valid_user_after_restore == 1,
        "dlqRecordsAfterRestore": dlq_dump["totalRecords"],
        "dlqHeaderSample": dlq_dump["samples"][0],
    }
    print(f"    -> Drill 9.5 PASS: Source lag held at {user_lag_while_dlq_down} while DLQ blocked; landed in DLQ with source metadata after restore.", flush=True)

    # ── Drill 9.6: CDC Replication Slot Loss & Replay (Step 3 on payment-service -> order-service) ──
    print("  [Drill 9.6] Simulating Payment CDC slot loss, verifying trimmer preservation & request_outbox_replay...", flush=True)
    http_req(f"http://127.0.0.1:{PORT_CONNECT1}/connectors/payment-outbox-connector/stop", method="PUT")
    until(lambda: psql("payment_service", "SELECT active FROM pg_replication_slots WHERE slot_name='payment_outbox_slot';") == "f", "payment slot inactive", timeout=30)

    # Insert 2 expired (45-day-old) outbox events for orders 900199 and 900200 while CDC is paused
    sql_96, eids_96 = make_payment_outbox_sql([900199, 900200], created_at_expr="now() - interval '45 days'")
    psql("payment_service", sql_96)
    eid_replay = eids_96[900199]
    eid_keep = eids_96[900200]

    # Drop and recreate payment_outbox_slot with the SAME name (advancing WAL past both missed events!)
    psql("payment_service", """
        SELECT pg_drop_replication_slot('payment_outbox_slot');
        SELECT pg_create_logical_replication_slot('payment_outbox_slot', 'pgoutput');
    """)
    http_req(f"http://127.0.0.1:{PORT_CONNECT1}/connectors/payment-outbox-connector/resume", method="PUT")
    until(lambda: psql("payment_service", "SELECT active FROM pg_replication_slots WHERE slot_name='payment_outbox_slot';") == "t", "payment slot resumed", timeout=45)

    # Insert fresh marker event (order 900201) to prove recreated slot is actively relaying past missed events
    sql_marker, eids_marker = make_payment_outbox_sql([900201])
    psql("payment_service", sql_marker)
    until(lambda: int(psql("payment_service", f"SELECT count(*) FROM outbox_delivery_receipts WHERE event_id='{eids_marker[900201]}'::uuid;")) == 1, "marker event receipt observed", timeout=45)

    # Wait 6s so RetentionTrimmer (cron */4s) runs at least once after marker
    time.sleep(6.0)
    preserved_both = int(psql("payment_service", f"SELECT count(*) FROM outbox_events WHERE event_id IN ('{eid_replay}'::uuid, '{eid_keep}'::uuid);"))
    assert preserved_both == 2, f"Trimmer deleted unobserved 45-day-old events! remaining={preserved_both}"

    # Call request_outbox_replay for 900199 ONLY
    req_uuid = str(uuid.uuid4())
    replay_status = psql("payment_service", f"SELECT public.request_outbox_replay('{eid_replay}'::uuid, '{req_uuid}'::uuid);")
    assert replay_status == "requested", f"Unexpected replay status: {replay_status}"

    # Verify 900199 reaches Order AND gets trimmed from payment outbox after receipt, while 900200 stays preserved!
    until(lambda: int(psql("order_service", "SELECT count(*) FROM order_consumed_events WHERE source='/services/payment' AND order_id=900199;")) == 1, "replayed order 900199 applied in order-service", timeout=45)
    until(lambda: int(psql("payment_service", f"SELECT count(*) FROM outbox_events WHERE event_id='{eid_replay}'::uuid;")) == 0, "replayed 45d event trimmed after receipt", timeout=30)
    kept_unreplayed = int(psql("payment_service", f"SELECT count(*) FROM outbox_events WHERE event_id='{eid_keep}'::uuid;"))
    assert kept_unreplayed == 1, "Unreplayed 45d event should still be preserved!"

    drills["9_6_cdc_slot_loss_and_replay"] = {
        "passed": True,
        "expiredEventsPreservedBeforeReplay": preserved_both,
        "replayCallResult": replay_status,
        "replayedEventAppliedInOrderService": True,
        "replayedEventTrimmedAfterReceipt": True,
        "unreplayedExpiredEventStillPreserved": kept_unreplayed == 1,
    }
    print("    -> Drill 9.6 PASS: 2/2 expired unreceipted events preserved across slot recreation; replayed 900199 applied in Order & trimmed; un-replayed 900200 preserved.", flush=True)

    return drills


def main():
    evidence = {
        "verifiedAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "environment": "local-docker-staging-rehearsal (single physical NVMe SSD; 3 Kafka brokers + 2 Connect workers + 7 integrated services)",
        "topology": {
            "kafkaBrokers": 3, "replicationFactor": 3, "minInsyncReplicas": 2,
            "connectWorkers": 2, "auth": "SCRAM-SHA-512+ACL",
            "services": ["inventory-service (OutboxVerifier=ON)", "search-service (concurrency=3)", "order-service (concurrency=3, manual)", "payment-service (OutboxReceiptListener=ON, earliest, 3s timeout)", "notification-service (3-phase lease poller)", "user-service (DLQ offset hold)", "cart-service (8-worker relay)"],
        },
    }
    try:
        with tempfile.TemporaryDirectory(prefix="step9-rehearsal-") as td:
            tmpdir = Path(td)
            boot_infra(tmpdir)
            boot_connect_workers()
            boot_services()
            owners = register_connectors()
            seed_fixtures()
            evidence["initialConnectOwners"] = owners
            evidence["partA_mixedBenchmark"] = run_part_a_mixed_benchmark(tmpdir)
            evidence["partB_chaosDrills"] = run_part_b_chaos_drills(tmpdir, owners)

            # Final Step 8 drift-check to confirm zero drift at end of rehearsal
            run_kafka_init(mode="drift-check", include_pws=False)
            evidence["finalDriftCheckPassed"] = True

            out_path = REPO_ROOT / "docs/performance/kafka-step9-staging-rehearsal-2026-12-07.json"
            out_path.write_text(json.dumps(evidence, indent=2) + "\n", encoding="utf-8")
            print(f"\n[7/7] === STEP 9 FULL STAGING-LIKE REHEARSAL PASSED! Evidence saved to {out_path} ===", flush=True)
    except Exception as e:
        print(f"\n!!! STEP 9 REHEARSAL FAILED: {e}", file=sys.stderr, flush=True)
        for cname in ("step9-inventory", "step9-search", "step9-order", "step9-payment", "step9-notification", "step9-user", "step9-cart", "step9-connect1"):
            r = subprocess.run(["docker", "logs", "--tail", "25", cname], capture_output=True, text=True)
            if r.stdout or r.stderr:
                print(f"--- TAIL {cname} ---\n{r.stdout}\n{r.stderr}", file=sys.stderr, flush=True)
        raise
    finally:
        cleanup()


if __name__ == "__main__":
    main()
