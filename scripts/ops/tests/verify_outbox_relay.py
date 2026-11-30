#!/usr/bin/env python3
"""Run six real CDC slots and the Inventory verifier against isolated Docker fixtures."""
import json
from pathlib import Path
import secrets
import subprocess
import tempfile
import time
import uuid

ROOT = Path(__file__).resolve().parents[3]


def run(*args, payload=None, check=True):
    result = subprocess.run(["docker", *args], input=payload, capture_output=True, text=True,
                            encoding="utf-8", timeout=180)
    if check and result.returncode:
        raise RuntimeError("Fixture command failed: " + result.stderr[-2500:])
    return result


def until(check, label, seconds=150):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        try:
            if check():
                return
        except (RuntimeError, ValueError):
            pass
        time.sleep(1)
    raise RuntimeError("Fixture timed out: " + label)


def main():
    service_jar = ROOT / "java/services/inventory-service/target/inventory-service-1.0.0-SNAPSHOT.jar"
    if not service_jar.exists():
        raise RuntimeError("Build the current Inventory jar first: mvn -f java/services/inventory-service/pom.xml -DskipTests package")
    prefix = "cdc-followup-" + uuid.uuid4().hex[:10]
    containers = []
    network_created = False
    password = secrets.token_hex(20)
    try:
        run("network", "create", "--internal", prefix)
        network_created = True

        def start(suffix, image, environment, memory, mounts=(), command=()):
            name = prefix + "-" + suffix
            args = ["run", "-d", "--name", name, "--network", prefix, "--network-alias", suffix,
                    "--memory", memory, "--cpus", "1"]
            for key, value in environment.items():
                args += ["-e", key + "=" + value]
            for source, target in mounts:
                args += ["--mount", f"type=bind,source={source},target={target},readonly"]
            run(*args, image, *command)
            containers.append(name)
            return name

        postgres = start("postgres", "postgres:16-alpine", {"POSTGRES_PASSWORD": password}, "512m")

        def sql(database, statement):
            return run("exec", "-i", postgres, "psql", "-X", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
                       "-d", database, "-At", payload=statement).stdout.strip()

        until(lambda: run("exec", postgres, "pg_isready", "-h", "127.0.0.1", check=False).returncode == 0,
              "PostgreSQL")
        sql("postgres", "ALTER SYSTEM SET wal_level='logical'; ALTER SYSTEM SET max_replication_slots=10;")
        run("restart", postgres)
        until(lambda: run("exec", postgres, "pg_isready", "-h", "127.0.0.1", check=False).returncode == 0,
              "logical PostgreSQL")
        kafka = start("kafka", "confluentinc/cp-kafka:7.5.0", {
            "CLUSTER_ID": "MkU3OEVBNTcwNTJENDM2Qk", "KAFKA_NODE_ID": "1",
            "KAFKA_PROCESS_ROLES": "broker,controller", "KAFKA_CONTROLLER_LISTENER_NAMES": "CONTROLLER",
            "KAFKA_CONTROLLER_QUORUM_VOTERS": "1@kafka:9093",
            "KAFKA_LISTENERS": "PLAINTEXT://0.0.0.0:9092,CONTROLLER://0.0.0.0:9093",
            "KAFKA_ADVERTISED_LISTENERS": "PLAINTEXT://kafka:9092",
            "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP": "PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT",
            "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR": "1", "KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR": "1",
            "KAFKA_TRANSACTION_STATE_LOG_MIN_ISR": "1", "KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS": "0",
            "KAFKA_HEAP_OPTS": "-Xms256m -Xmx512m"}, "1g")
        artifacts = sorted(ROOT.glob("java/services/*/src/main/resources/**/*connector*.json"))
        connectors = []
        for artifact in artifacts:
            document = json.loads(artifact.read_text(encoding="utf-8"))
            config = document.get("config", {})
            if not config.get("connector.class", "").endswith("PostgresConnector"):
                continue
            service = artifact.parts[-6].removesuffix("-service")
            database = service + "_service"
            sql("postgres", f"CREATE DATABASE {database}")
            if service == "inventory":
                for migration in sorted(artifact.parents[1].joinpath("db/migration").glob("V*.sql")):
                    sql(database, migration.read_text(encoding="utf-8"))
            else:
                table = config["table.include.list"].split(",")[0]
                schema = table.split(".")[0]
                sql(database, f"""
                    CREATE SCHEMA IF NOT EXISTS {schema};
                    CREATE TABLE {table} (event_id uuid PRIMARY KEY, partition_key text, event_type text,
                      aggregate_type text, aggregate_id text, source_revision bigint,
                      destination_topic text, message_class text, payload jsonb);
                    """)
                if service == "review":
                    sql(database, f"CREATE PUBLICATION {config['publication.name']} FOR TABLE {table}")
                heartbeat = next(artifact.parents[1].joinpath("db/migration").glob("*__cdc_heartbeat.sql"))
                sql(database, heartbeat.read_text(encoding="utf-8"))
            config.update({"database.hostname": "postgres", "database.port": "5432", "database.user": "postgres",
                           "database.password": password, "database.dbname": database,
                           "heartbeat.interval.ms": "1000", "status.update.interval.ms": "1000"})
            config.pop("producer.override.sasl.jaas.config", None)
            connectors.append(document)

        with tempfile.TemporaryDirectory(prefix=prefix) as directory:
            properties = Path(directory) / "kafka.properties"
            properties.write_text("bootstrap.servers=kafka:9092\n", encoding="utf-8")
            connect = start("connect", "debezium/connect:3.0.0.Final", {
                "BOOTSTRAP_SERVERS": "kafka:9092", "GROUP_ID": prefix,
                "CONFIG_STORAGE_TOPIC": prefix + ".config", "OFFSET_STORAGE_TOPIC": prefix + ".offset",
                "STATUS_STORAGE_TOPIC": prefix + ".status", "CONFIG_STORAGE_REPLICATION_FACTOR": "1",
                "OFFSET_STORAGE_REPLICATION_FACTOR": "1", "STATUS_STORAGE_REPLICATION_FACTOR": "1",
                "HEAP_OPTS": "-Xms256m -Xmx768m"}, "1536m",
                [(ROOT / "scripts/ops", "/ops"), (Path(directory), "/fixture")])

            def api(path, method="GET", body=None):
                args = ["exec", "-i", connect, "curl", "-fsS", "--max-time", "10", "-X", method,
                        "-H", "Content-Type: application/json", "http://127.0.0.1:8083/" + path]
                if body is not None:
                    args += ["--data-binary", "@-"]
                output = run(*args, payload=json.dumps(body) if body is not None else None).stdout
                return json.loads(output) if output else None

            until(lambda: isinstance(api("connectors"), list), "Connect")
            for connector in connectors:
                api("connectors", "POST", connector)
            def healthy():
                for connector in connectors:
                    status = api("connectors/" + connector["name"] + "/status")
                    if status["connector"]["state"] != "RUNNING" or not status["tasks"]:
                        return False
                    if any(task["state"] != "RUNNING" for task in status["tasks"]):
                        return False
                return True
            until(healthy, "all six connectors")
            until(lambda: sql("postgres", "SELECT count(*) FROM pg_replication_slots WHERE active") == "6", "six slots")
            before = sql("postgres", "SELECT pg_current_wal_lsn()")
            sql("inventory_service", "CREATE TABLE scratch AS SELECT generate_series(1,10000) AS id")
            until(lambda: sql("postgres", f"SELECT count(*) FROM pg_replication_slots WHERE confirmed_flush_lsn > '{before}'::pg_lsn") == "6",
                  "idle heartbeat acknowledgement on all six databases", 90)
            print("PASS: six real slots acknowledge WAL while their business outboxes are idle", flush=True)

            inventory = "inventory-outbox-connector"
            api("connectors/" + inventory + "/pause", "PUT")
            until(lambda: api("connectors/" + inventory + "/status")["connector"]["state"] == "PAUSED", "pause")
            for sequence in (1, 2):
                event_id = str(uuid.uuid4())
                payload = json.dumps({"specversion": "1.0", "id": event_id, "type": "fixture.inventory.v1",
                                      "source": "inventory-service", "sequence": sequence,
                                      "data": {"fixture": True}})
                sql("inventory_service", f"""INSERT INTO published_event
                    (sequence,event_id,topic,message_key,event_type,payload,created_at) VALUES
                    ({sequence},'{event_id}','t.inventory.stock.events.v1','fixture-key','fixture.inventory.v1',
                     '{payload}'::jsonb,now()-interval '31 days')""")

            def recovery(mode, through, success=True):
                result = run("exec", "-e", "OUTBOX_JDBC_URL=jdbc:postgresql://postgres:5432/inventory_service",
                             "-e", "OUTBOX_DB_USER=postgres", "-e", "OUTBOX_DB_PASSWORD=" + password,
                             "-e", "OUTBOX_KAFKA_PROPERTIES=/fixture/kafka.properties", connect, "java", "-Xmx256m",
                             "-cp", "/kafka/libs/*:/kafka/connect/debezium-connector-postgres/*",
                             "/ops/InventoryOutboxRecovery.java", mode, str(through),
                             *(["--coordinated-recovery"] if mode == "replay" else []), check=False)
                if (result.returncode == 0) != success:
                    raise RuntimeError("Recovery result unexpected: " + result.stdout[-1500:] + result.stderr[-2500:])
                return result.stdout

            # Both topics exist before the manually assigned verifier starts.
            for topic in ("t.inventory.stock.events.v1", "t.inventory.order.events.v1"):
                run("exec", kafka, "kafka-topics", "--bootstrap-server", "kafka:9092", "--create",
                    "--if-not-exists", "--topic", topic, "--partitions", "1", "--replication-factor", "1")
            verifier = start("verifier", "eclipse-temurin:21-jre-alpine", {
                "DB_URL": "jdbc:postgresql://postgres:5432/inventory_service?reWriteBatchedInserts=true",
                "DB_USERNAME": "postgres", "DB_PASSWORD": password, "WORKERS_ENABLED": "false",
                "SPRING_FLYWAY_ENABLED": "false",  # This fixture applied the SQL migrations above.
                "INVENTORY_OUTBOX_VERIFIER_ENABLED": "true", "KAFKA_BROKERS": "kafka:9092"
            }, "512m", [(service_jar, "/app/inventory.jar")],
                ("java", "-Xmx256m", "-jar", "/app/inventory.jar"))
            until(lambda: sql("inventory_service", "SELECT last_success_at IS NOT NULL FROM outbox_verification_status") == "t", "incremental verifier startup")
            recovery("audit", 2)
            assert sql("inventory_service", "SELECT kafka_verified_sequence FROM export_retention") == "0"
            recovery("replay", 2)
            assert sql("inventory_service", "SELECT kafka_verified_sequence FROM export_retention") == "2"
            recovery("replay", 2)
            print("PASS: missing events block verification; replay preserves identity/headers; retry is safe", flush=True)
            run("stop", "-t", "30", verifier)
            api("connectors/" + inventory + "/resume", "PUT")
            until(healthy, "resume")
            event_id = str(uuid.uuid4())
            payload = json.dumps({"specversion": "1.0", "id": event_id, "type": "fixture.inventory.v1",
                                  "source": "inventory-service", "sequence": 3, "data": {"fixture": True}})
            sql("inventory_service", f"""INSERT INTO published_event
                (sequence,event_id,topic,message_key,event_type,payload,created_at) VALUES
                (3,'{event_id}','t.inventory.stock.events.v1','fixture-key','fixture.inventory.v1','{payload}',now())""")
            def relayed():
                output = run("exec", kafka, "kafka-run-class", "kafka.tools.GetOffsetShell", "--broker-list",
                             "kafka:9092", "--topic", "t.inventory.stock.events.v1", "--time", "-1").stdout
                return sum(int(line.rsplit(":", 1)[1]) for line in output.splitlines() if line.startswith("t.inventory.")) >= 5
            until(relayed, "original CDC records")
            sql("inventory_service", "UPDATE published_event SET payload=jsonb_set(payload,'{data,fixture}','false') WHERE sequence=3")
            run("start", verifier)
            until(lambda: sql("inventory_service", "SELECT failure_kind IS NOT NULL FROM outbox_verification_status") == "t", "payload conflict detection")
            assert sql("inventory_service", "SELECT kafka_verified_sequence FROM export_retention") == "2"
            sql("inventory_service", "UPDATE published_event SET payload=jsonb_set(payload,'{data,fixture}','true') WHERE sequence=3")
            recovery("verify", 3)
            print("PASS: original CDC headers verify; payload conflicts leave the watermark unchanged", flush=True)
            # Clean containers before their read-only temporary mount disappears on Windows.
            for name in reversed(containers):
                run("rm", "-fv", name, check=False)
            containers.clear()
    finally:
        for name in reversed(containers):
            run("rm", "-fv", name, check=False)
        if network_created:
            run("network", "rm", prefix, check=False)


if __name__ == "__main__":
    main()
