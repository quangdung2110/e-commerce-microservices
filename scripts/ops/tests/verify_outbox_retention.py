#!/usr/bin/env python3
"""Recreate Payment and Promotion CDC slots in an isolated Docker fixture."""
import json
import secrets
import sys
import uuid

from verify_outbox_relay import ROOT, run, until


SERVICES = {
    "payment": ("outbox_events", "t.payment.events.v2", "payment_outbox_slot",
                "com.ecommerce.payment.transaction.succeeded.v2", "Payment", "901"),
    "promotion": ("promotion_outbox_events", "t.promotion.markdown.events", "promotion_outbox_slot",
                  "com.ecommerce.promotion.product-markdown-snapshot.v1", "Product",
                  "00000000-0000-4000-8000-000000000901"),
}


def without_null_fields(value):
    if isinstance(value, dict):
        return {name: without_null_fields(item) for name, item in value.items() if item is not None}
    if isinstance(value, list):
        return [without_null_fields(item) for item in value]
    return value


def main():
    jars = {service: ROOT / f"java/services/{service}-service/target/{service}-service-1.0.0-SNAPSHOT.jar"
            for service in SERVICES}
    if any(not jar.is_file() for jar in jars.values()):
        raise RuntimeError("Build the Payment and Promotion service jars first")

    prefix = "outbox-retention-" + uuid.uuid4().hex[:10]
    password = secrets.token_hex(20)
    containers = []
    run("network", "create", "--internal", prefix)

    def start(alias, image, environment, memory, command=(), mount=None):
        name = prefix + "-" + alias
        args = ["run", "-d", "--name", name, "--network", prefix, "--network-alias", alias,
                "--memory", memory, "--cpus", "2"]
        for key, value in environment.items():
            args += ["-e", f"{key}={value}"]
        if mount:
            args += ["--mount", f"type=bind,source={mount},target=/app/service.jar,readonly"]
        run(*args, image, *command)
        containers.append(name)
        return name

    try:
        postgres = start("postgres", "postgres:16-alpine", {"POSTGRES_PASSWORD": password}, "1g",
                         ("postgres", "-c", "wal_level=logical", "-c", "max_replication_slots=6"))

        def sql(database, statement):
            return run("exec", "-i", postgres, "psql", "-X", "-v", "ON_ERROR_STOP=1",
                       "-U", "postgres", "-d", database, "-At", payload=statement).stdout.strip()

        until(lambda: run("exec", postgres, "pg_isready", "-h", "127.0.0.1", check=False).returncode == 0,
              "PostgreSQL")
        kafka = start("kafka", "confluentinc/cp-kafka:7.5.0", {
            "CLUSTER_ID": "MkU3OEVBNTcwNTJENDM2Qk", "KAFKA_NODE_ID": "1",
            "KAFKA_PROCESS_ROLES": "broker,controller", "KAFKA_CONTROLLER_LISTENER_NAMES": "CONTROLLER",
            "KAFKA_CONTROLLER_QUORUM_VOTERS": "1@kafka:9093",
            "KAFKA_LISTENERS": "PLAINTEXT://0.0.0.0:9092,CONTROLLER://0.0.0.0:9093",
            "KAFKA_ADVERTISED_LISTENERS": "PLAINTEXT://kafka:9092",
            "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP": "PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT",
            "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR": "1", "KAFKA_AUTO_CREATE_TOPICS_ENABLE": "false",
            "KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS": "0", "KAFKA_HEAP_OPTS": "-Xms256m -Xmx512m",
        }, "1g")
        start("redis", "redis:7.2-alpine", {}, "256m")
        connect = start("connect", "debezium/connect:3.0.0.Final", {
            "BOOTSTRAP_SERVERS": "kafka:9092", "GROUP_ID": prefix, "CONFIG_STORAGE_TOPIC": prefix + ".config",
            "OFFSET_STORAGE_TOPIC": prefix + ".offset", "STATUS_STORAGE_TOPIC": prefix + ".status",
            "CONFIG_STORAGE_REPLICATION_FACTOR": "1", "OFFSET_STORAGE_REPLICATION_FACTOR": "1",
            "STATUS_STORAGE_REPLICATION_FACTOR": "1", "CONNECT_OFFSET_FLUSH_INTERVAL_MS": "1000",
            "HEAP_OPTS": "-Xms256m -Xmx768m",
        }, "1536m")

        def api(path, method="GET", body=None):
            args = ["exec", "-i", connect, "curl", "-fsS", "--max-time", "10", "-X", method,
                    "-H", "Content-Type: application/json", "http://127.0.0.1:8083/" + path]
            if body is not None:
                args += ["--data-binary", "@-"]
            data = run(*args, payload=json.dumps(body) if body is not None else None).stdout
            return json.loads(data) if data else None

        until(lambda: isinstance(api("connectors"), list), "Kafka Connect", 180)
        for service, (table, topic, slot, event_type, aggregate_type, key) in SERVICES.items():
            database = service + "_service"
            sql("postgres", f"CREATE DATABASE {database}")
            for target in (topic, "__debezium-heartbeat." + service + "-db"):
                run("exec", kafka, "kafka-topics", "--bootstrap-server", "kafka:9092", "--create",
                    "--topic", target, "--partitions", "1", "--replication-factor", "1")

            application = start(service, "eclipse-temurin:21-jre-alpine", {
                "SPRING_DATASOURCE_URL": f"jdbc:postgresql://postgres:5432/{database}",
                "SPRING_DATASOURCE_USERNAME": "postgres", "SPRING_DATASOURCE_PASSWORD": password,
                "SPRING_DATA_REDIS_HOST": "redis", "SPRING_KAFKA_BOOTSTRAP_SERVERS": "kafka:9092",
                "PAYMENT_RETENTION_CRON": "*/2 * * * * *", "PROMOTION_OUTBOX_TRIM_INTERVAL": "PT2S",
                "KAFKA_CONSUMER_ENABLED": "false", "PROMOTION_PRODUCT_VALIDATION_ENABLED": "false",
            }, "1g", ("java", "-Xmx512m", "-jar", "/app/service.jar"), jars[service])
            until(lambda: sql(database, "SELECT to_regclass('public.outbox_delivery_receipts')") != "",
                  f"{service} migration", 180)

            artifact = ROOT / (f"java/services/{service}-service/src/main/resources/kafka/"
                               f"debezium-connector-{service}-outbox.json")
            config = json.loads(artifact.read_text(encoding="utf-8"))["config"]
            config.pop("producer.override.sasl.jaas.config")
            config.update({"database.hostname": "postgres", "database.port": "5432", "database.user": "postgres",
                           "database.password": password, "database.dbname": database,
                           "heartbeat.interval.ms": "1000", "status.update.interval.ms": "1000"})

            def active():
                return sql(database, f"SELECT active FROM pg_replication_slots WHERE slot_name='{slot}'") == "t"

            def register(suffix):
                name = service + "-" + suffix
                api("connectors", "POST", {"name": name, "config": config})
                until(lambda: active() and (status := api(f"connectors/{name}/status"))["tasks"]
                      and all(task["state"] == "RUNNING" for task in status["tasks"]),
                      f"{service} {suffix} slot active")
                return name

            def insert_event(revision, old=False):
                event_id = str(uuid.uuid4())
                payload = {"specversion": "1.0", "id": event_id, "source": f"/services/{service}",
                           "type": event_type, "data": {"revision": revision, "optional": None}}
                columns = "event_id,aggregate_type,aggregate_id,event_type,partition_key,payload,created_at"
                created = "now() - interval '45 days'" if old else "now()"
                encoded = json.dumps(payload)
                values = f"'{event_id}','{aggregate_type}','{key}','{event_type}','{key}','{encoded}',{created}"
                if service == "payment":
                    columns += ",headers"
                    values += ",'{}'"
                else:
                    columns += ",source_revision,dedup_key"
                    values += f",{revision},'{event_id}'"
                sql(database, f"INSERT INTO {table}({columns}) VALUES ({values})")
                return event_id, payload

            def receipt(event_id):
                return sql(database, f"SELECT kafka_offset FROM outbox_delivery_receipts WHERE event_id='{event_id}'")

            def has_row(event_id):
                return sql(database, f"SELECT 1 FROM {table} WHERE event_id='{event_id}'") == "1"

            old_connector = register("before-slot-loss")
            known, _ = insert_event(1)
            until(lambda: receipt(known) == "0", f"{service} first receipt")
            api(f"connectors/{old_connector}", "DELETE")
            until(lambda: not active(), f"{service} stopped")
            missing, payload = insert_event(2, old=True)
            held, _ = insert_event(3, old=True)
            sql(database, f"SELECT pg_drop_replication_slot('{slot}')")
            sql(database, f"SELECT pg_create_logical_replication_slot('{slot}','pgoutput')")
            # Simulate recovery without a usable Connect offset as well as without the original slot.
            register("after-slot-loss")
            marker, _ = insert_event(4)
            until(lambda: receipt(marker) == "1", f"{service} marker after slot recreation")
            until(lambda: "Outbox retention is holding unobserved events"
                  in run("logs", application).stdout, f"{service} scheduled retention held old rows")
            assert has_row(missing) and has_row(held) and receipt(missing) == ""
            legacy = sql(database, f"""
                WITH removed AS (DELETE FROM {table} WHERE event_id='{missing}' RETURNING 1)
                SELECT count(*) FROM removed
                """)
            assert legacy == "0" and has_row(missing), legacy
            if service == "payment":
                until(lambda: sql(database, f"""
                    SELECT s.confirmed_flush_lsn >= o.commit_lsn
                    FROM pg_replication_slots s CROSS JOIN outbox_events o
                    WHERE s.slot_name='{slot}' AND s.active AND o.event_id='{missing}'
                    """) == "t", "recreated Payment watermark passed unpublished row")
            print(f"PASS {service}: new slot relayed marker, unobserved old rows survived retention", flush=True)

            request_id, other_request = uuid.uuid4(), uuid.uuid4()
            rolled_back = sql(database, f"""
                BEGIN;
                SELECT request_outbox_replay('{missing}','{request_id}');
                SELECT request_outbox_replay('{missing}','{other_request}','{request_id}');
                SELECT request_outbox_replay('{missing}','{request_id}');
                ROLLBACK;
                """).splitlines()
            assert rolled_back == ["BEGIN", "requested", "requested", "request_changed", "ROLLBACK"], rolled_back
            assert has_row(missing) and receipt(missing) == ""
            outcomes = sql(database, f"""
                BEGIN;
                SELECT request_outbox_replay('{missing}','{request_id}');
                SELECT request_outbox_replay('{missing}','{request_id}');
                SELECT request_outbox_replay('{missing}','{other_request}');
                COMMIT;
                """).splitlines()
            assert outcomes == ["BEGIN", "requested", "already_requested", "request_changed", "COMMIT"], outcomes
            record = run("exec", kafka, "kafka-console-consumer", "--bootstrap-server", "kafka:9092",
                         "--topic", topic, "--partition", "0", "--offset", "2", "--max-messages", "1",
                         "--timeout-ms", "15000", "--property", "print.key=true").stdout.strip()
            observed_key, observed_payload = record.split("\t", 1)
            assert observed_key == key and json.loads(observed_payload) == without_null_fields(payload)
            until(lambda: not has_row(missing), f"{service} receipt enabled scheduled trim")
            assert has_row(held) and receipt(held) == ""
            offsets = run("exec", kafka, "kafka-get-offsets", "--bootstrap-server", "kafka:9092",
                          "--topic", topic).stdout.strip()
            assert offsets == f"{topic}:0:3", offsets
            print(f"PASS {service}: replay preserved ID/key/payload, one Kafka record, "
                  "receipt enabled trim, other unobserved event retained", flush=True)
    except Exception:
        for name in containers:
            if name.endswith(("-connect", "-payment", "-promotion")):
                logs = run("logs", "--tail", "45", name, check=False)
                diagnostics = (logs.stdout + logs.stderr).replace(password, "[redacted]")
                print(f"Recent fixture logs for {name}:\n{diagnostics}", file=sys.stderr, flush=True)
        raise
    finally:
        for name in reversed(containers):
            run("rm", "-f", "-v", name, check=False)
        run("network", "rm", prefix, check=False)


if __name__ == "__main__":
    main()
