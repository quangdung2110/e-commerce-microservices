#!/usr/bin/env python3
"""Verify Product and Review outbox recovery with real Debezium, Kafka and PostgreSQL."""
import argparse
import json
import os
import secrets
import subprocess
import sys
import uuid

from verify_outbox_relay import ROOT, run, until
from verify_outbox_retention import without_null_fields


CATALOG_TOPICS = (
    "t.product.events", "t.category.events", "t.catalog.control.events", "t.review.events",
    "t.promotion.markdown.events", "t.order.events", "t.auth.events",
    "__debezium-heartbeat.product-db", "__debezium-heartbeat.review",
)


def literal(value):
    return "'" + str(value).replace("'", "''") + "'"


class Fixture:
    def __init__(self, name="catalog-outbox"):
        self.prefix = name + "-" + uuid.uuid4().hex[:10]
        self.password = secrets.token_hex(20)
        self.containers = []

    def start(self, alias, image, environment, command=(), jar=None):
        name = self.prefix + "-" + alias
        args = ["run", "-d", "--name", name, "--network", self.prefix, "--network-alias", alias,
                "--memory", "1g", "--cpus", "2"]
        for key, value in environment.items():
            args += ["-e", f"{key}={value}"]
        if jar:
            args += ["-e", "JAVA_TOOL_OPTIONS=-XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1",
                     "--mount", f"type=bind,source={jar},target=/fixture/service.jar,readonly",
                     "--entrypoint", "java"]
        run(*args, image, *command)
        self.containers.append(name)
        return name

    def boot(self, topics=CATALOG_TOPICS):
        run("network", "create", "--internal", self.prefix)
        self.postgres = self.start("postgres", "postgres:16-alpine", {"POSTGRES_PASSWORD": self.password},
                                   ("postgres", "-c", "wal_level=logical", "-c", "max_replication_slots=6"))
        self.kafka = self.start("kafka", "confluentinc/cp-kafka:7.5.0", {
            "CLUSTER_ID": "MkU3OEVBNTcwNTJENDM2Qk", "KAFKA_NODE_ID": "1",
            "KAFKA_PROCESS_ROLES": "broker,controller", "KAFKA_CONTROLLER_LISTENER_NAMES": "CONTROLLER",
            "KAFKA_CONTROLLER_QUORUM_VOTERS": "1@kafka:9093",
            "KAFKA_LISTENERS": "PLAINTEXT://0.0.0.0:9092,CONTROLLER://0.0.0.0:9093",
            "KAFKA_ADVERTISED_LISTENERS": "PLAINTEXT://kafka:9092",
            "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP": "PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT",
            "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR": "1", "KAFKA_AUTO_CREATE_TOPICS_ENABLE": "false",
            "KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS": "0", "KAFKA_HEAP_OPTS": "-Xms192m -Xmx384m",
            "JAVA_TOOL_OPTIONS": "-XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1",
        })
        self.connect = self.start("connect", "debezium/connect:3.0.0.Final", {
            "BOOTSTRAP_SERVERS": "kafka:9092", "GROUP_ID": self.prefix,
            "CONFIG_STORAGE_TOPIC": "connect.config", "OFFSET_STORAGE_TOPIC": "connect.offset",
            "STATUS_STORAGE_TOPIC": "connect.status", "CONFIG_STORAGE_REPLICATION_FACTOR": "1",
            "OFFSET_STORAGE_REPLICATION_FACTOR": "1", "STATUS_STORAGE_REPLICATION_FACTOR": "1",
            "CONNECT_OFFSET_FLUSH_INTERVAL_MS": "1000", "HEAP_OPTS": "-Xms256m -Xmx512m",
            "JAVA_TOOL_OPTIONS": "-XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1",
        })
        until(lambda: self.sql("postgres", "SELECT 1") == "1", "PostgreSQL")
        until(lambda: isinstance(self.api("connectors"), list), "Kafka Connect", 360)
        for topic in topics:
            self.broker("kafka-topics", "--create", "--topic", topic, "--partitions", "1", "--replication-factor", "1")

    def psql(self, database):
        return ("exec", "-i", self.postgres, "psql", "-X", "-v", "ON_ERROR_STOP=1",
                "-U", "postgres", "-d", database, "-At")

    def sql(self, database, statement):
        return run(*self.psql(database), payload=statement).stdout.strip()

    def interleaved_replay(self, database, statements, retry):
        """Start the retry before the first replay commits the replacement row."""
        def session():
            return subprocess.Popen(
                ["docker", *self.psql(database)], stdin=subprocess.PIPE,
                stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, encoding="utf-8",
            )

        with session() as first, session() as second:
            try:
                first.stdin.write(f"SET application_name='replay-first';\nBEGIN;\n{statements}\n")
                first.stdin.flush()
                until(lambda: self.sql(database, """
                    SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE datname=current_database()
                      AND application_name='replay-first' AND state='idle in transaction'
                      AND xact_start IS NOT NULL)
                    """) == "t", "first replay holds transaction")
                second.stdin.write(f"SET application_name='replay-retry';\n{retry};\n")
                second.stdin.flush()
                until(lambda: self.sql(database, """
                    SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE datname=current_database()
                      AND application_name='replay-retry' AND wait_event_type='Lock')
                    """) == "t", "concurrent replay is blocked")
                first_output, first_error = first.communicate("COMMIT;\n", timeout=30)
                second_output, second_error = second.communicate(timeout=30)
                assert first.returncode == second.returncode == 0, (first_error, second_error)
                assert second_output.strip().splitlines()[-1] in ("already_requested", "already_observed"), second_output
                return first_output.strip().splitlines()[1:]
            finally:
                for process in (first, second):
                    if process.poll() is None:
                        process.kill()

    def api(self, path, method="GET", body=None):
        args = ["exec", "-i", self.connect, "curl", "-fsS", "--max-time", "45", "-X", method,
                "-H", "Content-Type: application/json", "http://127.0.0.1:8083/" + path]
        if body is not None:
            args += ["--data-binary", "@-"]
        response = run(*args, payload=json.dumps(body) if body is not None else None).stdout
        return json.loads(response) if response else None

    def broker(self, command, *args, payload=None):
        return run("exec", "-i", self.kafka, command, "--bootstrap-server", "kafka:9092", *args,
                   payload=payload).stdout.strip()

    def diagnose(self):
        for name in self.containers:
            output = run("logs", "--tail", "45", name, check=False)
            print(f"{name}:\n{(output.stdout + output.stderr).replace(self.password, '[redacted]')}",
                  file=sys.stderr)

    def close(self):
        for name in reversed(self.containers):
            run("rm", "-f", "-v", name, check=False)
        run("network", "rm", self.prefix, check=False)


def drill(fixture, service, jar):
    review = service == "review"
    database = service + "_service"
    schema, table = ("review", "review_outbox") if review else ("public", "product_outbox_events")
    source = f"{schema}.{table}"
    topic = "t.review.events" if review else "t.product.events"
    slot = f"{service}_outbox_slot"
    fixture.sql("postgres", f"CREATE DATABASE {database}")

    def sql(statement):
        return fixture.sql(database, statement)

    fixture.start(service, os.environ.get("OUTBOX_TEST_JAVA_IMAGE", "eclipse-temurin:21-jre-alpine"), {
        "DB_URL": f"jdbc:postgresql://postgres:5432/{database}" + ("?currentSchema=review,public" if review else ""),
        "DB_USERNAME": "postgres", "DB_PASSWORD": fixture.password, "SPRING_KAFKA_BOOTSTRAP_SERVERS": "kafka:9092",
        "EXPORT_CURSOR_SECRET": secrets.token_hex(24),
        "PRODUCT_WARMUP_TIMEOUT": "PT3M", "PRODUCT_WARMUP_ROUNDS": "1",
        "REVIEW_AUTHOR_ALIAS_HMAC_SECRET": secrets.token_hex(24),
        "REVIEW_PRIVACY_GUARD_HMAC_SECRET": secrets.token_hex(24),
        "REVIEW_S3_ACCESS_KEY": "fixture", "REVIEW_S3_SECRET_KEY": secrets.token_hex(16),
    }, ("-Xmx448m", "-jar", "/fixture/service.jar"), jar=jar)
    until(lambda: sql(f"SELECT to_regclass('{schema}.outbox_delivery_receipts')") != "",
          f"{service} migrations", 360)
    print(f"{service}: receipt migration applied", flush=True)

    if review:
        sql("""
            CREATE TABLE review.review_outbox_y2024m01 PARTITION OF review.review_outbox
                FOR VALUES FROM ('2024-01-01 08:00Z') TO ('2024-02-01 08:00Z');
            CREATE TABLE review.review_outbox_y2024m02 PARTITION OF review.review_outbox
                FOR VALUES FROM ('2024-02-01 08:00Z') TO ('2024-03-01 08:00Z');
            """)
    resource = ("debezium/review-postgres-connector.json" if review
                else "kafka/debezium-connector-product-outbox.json")
    artifact = ROOT / f"java/services/{service}-service/src/main/resources" / resource
    connector = json.loads(artifact.read_text(encoding="utf-8"))
    name = connector["name"]
    config = connector["config"]
    config.pop("producer.override.sasl.jaas.config")
    config.update({"database.hostname": "postgres", "database.port": "5432", "database.user": "postgres",
                   "database.password": fixture.password, "database.dbname": database,
                   "heartbeat.interval.ms": "1000", "status.update.interval.ms": "1000"})

    def active():
        return sql(f"SELECT active FROM pg_replication_slots WHERE slot_name='{slot}'") == "t"

    def running():
        tasks = fixture.api(f"connectors/{name}/status")["tasks"]
        return active() and tasks and all(task["state"] == "RUNNING" for task in tasks)

    def event(kind, timestamp, revision):
        event_id, key, aggregate_id = (str(uuid.uuid4()) for _ in range(3))
        if not review:
            aggregate_id = key
        event_type = (f"com.ecommerce.review.{kind}.v1" if review else f"com.ecommerce.catalog.{kind}.v1")
        payload = {"specversion": "1.0", "id": event_id, "source": f"/services/{service}",
                   "type": event_type, "time": timestamp, "subject": f"{service}/{aggregate_id}",
                   "datacontenttype": "application/json", "dataschema": f"https://fixture.invalid/{kind}",
                   "data": {"product_id": key, "revision": revision, "optional": None}}
        aggregate_type = "REVIEW" if review else ("Category" if kind.startswith(("category", "reindex")) else "Product")
        values = (event_id, event_type, aggregate_type, aggregate_id, key, json.dumps(payload), timestamp)
        sql(f"INSERT INTO {source}(event_id,event_type,aggregate_type,aggregate_id,partition_key,payload,created_at) "
            f"VALUES ({', '.join(map(literal, values))})")
        return event_id, key, payload

    def receipt(event_id):
        return sql(f"SELECT kafka_topic || ':' || kafka_offset FROM {schema}.outbox_delivery_receipts "
                   f"WHERE event_id={literal(event_id)}")

    def has_source(event_id):
        return sql(f"SELECT count(*) FROM {source} WHERE event_id={literal(event_id)}") == "1"

    fixture.api("connectors", "POST", connector)
    until(running, f"{service} CDC start")
    kind = "reply-notification-requested" if review else "product-deleted"
    known, _, _ = event(kind, "2024-02-01T02:00:00Z" if review else "2024-01-10T00:00:00Z", 1)
    until(lambda: receipt(known) == f"{topic}:0", f"{service} initial receipt", 300)
    if not review:
        for event_kind, expected_topic in (("category-upserted", "t.category.events"),
                                           ("reindex-requested", "t.catalog.control.events")):
            routed, _, _ = event(event_kind, "2024-01-11T00:00:00Z", 1)
            until(lambda: receipt(routed) == f"{expected_topic}:0", f"Product {expected_topic} receipt")

    fixture.api(f"connectors/{name}/stop", "PUT")
    until(lambda: not active(), f"{service} stopped")
    missed_at = "2024-02-10T00:00:00Z"
    missing, key, missing_payload = event(kind, missed_at, 2)
    held, _, _ = event(kind, "2024-02-11T00:00:00Z", 3)
    sql(f"SELECT pg_drop_replication_slot('{slot}')")
    sql(f"SELECT pg_create_logical_replication_slot('{slot}','pgoutput')")
    fixture.api(f"connectors/{name}/resume", "PUT")
    until(running, f"{service} CDC resumed on new slot")
    keep, _, _ = event(kind, "2024-02-12T00:00:00Z", 4)
    until(lambda: receipt(keep) == f"{topic}:1", f"{service} new slot relayed marker, skipped old WAL")
    assert receipt(missing) == "" and receipt(held) == ""

    if review:
        assert sql("SELECT review.drop_verified_outbox_partition('2024-02-01')") == "unobserved_events"
        assert sql("SELECT review.drop_verified_outbox_partition('2024-01-01')") == "dropped"
        assert not has_source(known) and receipt(known) == ""
    else:
        # Correct payload but on the wrong Kafka destination cannot authorize cleanup.
        fixture.broker("kafka-console-producer", "--topic", "t.category.events",
                       "--property", "parse.key=true", payload=f"{key}\t{json.dumps(missing_payload)}\n")
        routed, _, _ = event("category-deleted", "2024-02-12T00:00:00Z", 4)
        until(lambda: receipt(routed) == "t.category.events:2", "Product processed wrong-topic record")
        assert receipt(missing) == ""

    assert sql(f"""
        WITH removed AS (DELETE FROM {source} WHERE event_id={literal(missing)} RETURNING 1)
        SELECT count(*) FROM removed
        """) == "0"
    assert has_source(missing) and has_source(held)

    request_id, other_id = uuid.uuid4(), uuid.uuid4()
    arguments = literal(missing) + (f", {literal(missed_at)}" if review else "")
    replay = f"{schema}.request_outbox_replay"
    request = f"SELECT {replay}({arguments}, {literal(request_id)})"
    outcomes = fixture.interleaved_replay(database, f"""
        {request};
        {request};
        SELECT {replay}({arguments}, {literal(other_id)});
        """, request)
    assert outcomes == ["BEGIN", "requested", "already_requested", "request_changed", "COMMIT"], outcomes
    until(lambda: receipt(missing) == f"{topic}:2", f"{service} replay receipt")
    assert sql(f"SELECT {replay}({arguments}, {literal(request_id)})") == "already_observed"
    record = fixture.broker("kafka-console-consumer", "--topic", topic, "--partition", "0", "--offset", "2",
                            "--max-messages", "1", "--timeout-ms", "15000", "--property", "print.key=true")
    record_key, record_payload = record.split("\t", 1)
    assert record_key == key and json.loads(record_payload) == without_null_fields(missing_payload)
    assert fixture.broker("kafka-get-offsets", "--topic", topic) == f"{topic}:0:3"

    sql(f"DELETE FROM {source} WHERE event_id={literal(missing)}")
    assert not has_source(missing) and receipt(missing) == ""
    assert has_source(held) and receipt(held) == ""
    if review:
        assert sql("SELECT review.drop_verified_outbox_partition('2024-02-01')") == "unobserved_events"
    print(f"PASS {service}: slot replaced; absent events retained; replay restored exact ID/key/payload "
          "once; only observed rows eligible for cleanup", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--service", choices=("product", "review"), action="append")
    services = parser.parse_args().service or ("product", "review")
    jars = {service: ROOT / f"java/services/{service}-service/target/{service}-service-1.0.0-SNAPSHOT.jar"
            for service in services}
    if any(not jar.is_file() for jar in jars.values()):
        raise RuntimeError("Build the Product and Review service jars first")
    fixture = Fixture()
    try:
        fixture.boot()
        for service, jar in jars.items():
            drill(fixture, service, jar)
    except Exception:
        fixture.diagnose()
        raise
    finally:
        fixture.close()


if __name__ == "__main__":
    main()
