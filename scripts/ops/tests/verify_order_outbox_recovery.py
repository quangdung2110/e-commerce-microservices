#!/usr/bin/env python3
"""Replace the real Order CDC slot and verify replay to both outbox destinations."""
from copy import deepcopy
import json
import os
import uuid

from verify_catalog_outbox_recovery import Fixture, literal
from verify_outbox_relay import ROOT, until
from verify_outbox_retention import without_null_fields


ORDER_TOPIC = "t.order.events"
NOTIFICATION_TOPIC = "t.notification.transactional.v1"
DESTINATIONS = (ORDER_TOPIC, NOTIFICATION_TOPIC)
SLOT = "order_outbox_slot"
DATABASE = "order_service"


def drill(fixture, jar):
    def sql(statement):
        return fixture.sql(DATABASE, statement)

    fixture.sql("postgres", f"CREATE DATABASE {DATABASE}")
    application = fixture.start("order", os.environ.get("OUTBOX_TEST_JAVA_IMAGE", "eclipse-temurin:21-jre-alpine"), {
        "DB_URL": f"jdbc:postgresql://postgres:5432/{DATABASE}",
        "DB_USERNAME": "postgres", "DB_PASSWORD": fixture.password, "KAFKA_BROKERS": "kafka:9092",
        "TEMPORAL_ENABLED": "false", "ORDER_REDIS_MIRROR_ENABLED": "false",
        "ORDER_KAFKA_LISTENER_CONCURRENCY": "1", "SPRING_THREADS_VIRTUAL_ENABLED": "false",
    }, ("-Xmx448m", "-jar", "/fixture/service.jar",
        "--order.workers.reconcile-interval=PT1H", "--order.outbox.trim-cron=*/3 * * * * *",
        "--order.outbox.receipt-safety-delay=PT1S"), jar=jar)
    until(lambda: sql("SELECT to_regprocedure('public.request_outbox_replay(uuid,uuid,uuid)')") != "",
          "Order replay migration", 300)
    print("order: replay migration applied", flush=True)

    templates = {topic: json.loads((ROOT / "contracts/examples/events" / filename).read_text(encoding="utf-8"))
                 for topic, filename in ((ORDER_TOPIC, "order-paid.v1.json"),
                                         (NOTIFICATION_TOPIC, "notification-requested.v1.json"))}
    notification_data = templates[NOTIFICATION_TOPIC]["data"]
    order_id = notification_data["template_data"]["order_id"]
    sql(f"""
        INSERT INTO orders (
            id,order_code,user_id,checkout_token,pricing_hash,items_hash,promotion_campaign_revision,
            total_amount_minor,total_discount_minor,final_amount_minor,inventory_allocation_plan_id,
            status,payment_status,saga_phase,payment_deadline_at,last_notification_sequence_id,last_event_sequence_id
        ) VALUES (
            {int(order_id)},'ORD-OUTBOX-FIXTURE',{literal(notification_data['user_id'])},
            'checkout-outbox-fixture','sha256:fixture','sha256:fixture',0,398000,0,398000,'plan-fixture',
            'PENDING_PAYMENT','PENDING','WAITING_PAYMENT',now() + interval '1 hour',4,4
        )
        """)

    def event(topic, sequence, old=False):
        notification = topic == NOTIFICATION_TOPIC
        # Use fresh IDs and the repository's CloudEvent contracts.
        payload = deepcopy(templates[topic])
        payload["id"] = str(uuid.uuid4())
        payload["sequence"] = sequence
        payload["subject"] = f"orders/{order_id}"
        event_id = payload["id"]
        key = payload["subject"] if notification else order_id
        message_class = "NOTIFICATION_COMMAND" if notification else "INTEGRATION_FACT"
        dedup = f"fixture:order_confirmed:{order_id}:{sequence}" if notification else None
        if notification:
            payload["data"]["dedup_key"] = dedup
        else:
            payload["data"]["order_id"] = order_id
            payload["data"]["user_id"] = notification_data["user_id"]
        encoded = literal(json.dumps(payload, ensure_ascii=False))
        age = "now() - interval '45 days'" if old else "now()"
        ledger = ""
        if notification:
            ledger = f"""
                INSERT INTO order_notification_commands (
                    order_id,dedup_key,notification_sequence,event_id,template_id,payload,payload_sha256
                ) VALUES (
                    {int(order_id)},{literal(dedup)},{sequence},{literal(event_id)},
                    {literal(payload['data']['template'])},{encoded},repeat('a',64)
                );
                """
        fields = [event_id, order_id, message_class, topic, payload["type"], key]
        sql(f"""
            BEGIN;
            {ledger}
            INSERT INTO outbox_events (
                event_id,aggregate_id,message_class,destination_topic,event_type,partition_key,dedup_key,payload,created_at
            ) VALUES ({', '.join(map(literal, fields))},{literal(dedup) if dedup else 'NULL'},{encoded},{age});
            COMMIT;
            """)
        return event_id, key, payload

    def receipt(topic, event_id):
        return sql(f"SELECT kafka_offset FROM outbox_delivery_receipts WHERE event_id={literal(event_id)}"
                   f" AND destination_topic={literal(topic)}")

    def retained(event_id):
        return sql(f"SELECT count(*) FROM outbox_events WHERE event_id={literal(event_id)}") == "1"

    def snapshot(event_id):
        return sql(f"SELECT to_jsonb(o) - 'cdc_replay_request_id' FROM outbox_events o WHERE event_id={literal(event_id)}")

    def ledger_snapshot():
        return sql(f"""
            SELECT last_notification_sequence_id,last_event_sequence_id,
                   (SELECT jsonb_agg(to_jsonb(n) ORDER BY notification_sequence)
                    FROM order_notification_commands n WHERE n.order_id=o.id)
            FROM orders o WHERE id={int(order_id)}
            """)

    artifact = ROOT / "java/services/order-service/src/main/resources/kafka/debezium-connector-order-outbox.json"
    connector = json.loads(artifact.read_text(encoding="utf-8"))
    name = connector["name"]
    config = connector["config"]
    config.pop("producer.override.sasl.jaas.config")
    config.update({"database.hostname": "postgres", "database.port": "5432", "database.user": "postgres",
                   "database.password": fixture.password, "database.dbname": DATABASE,
                   "heartbeat.interval.ms": "1000", "status.update.interval.ms": "1000"})

    def slot_active():
        return sql(f"SELECT active FROM pg_replication_slots WHERE slot_name='{SLOT}'") == "t"

    def running():
        tasks = fixture.api(f"connectors/{name}/status")["tasks"]
        return slot_active() and tasks and all(task["state"] == "RUNNING" for task in tasks)

    fixture.api("connectors", "POST", connector)
    until(running, "Order CDC start")
    for topic in DESTINATIONS:
        observed, _, _ = event(topic, 1)
        until(lambda: receipt(topic, observed) == "0", f"{topic} initial receipt", 240)
        assert sql(f"SELECT request_outbox_replay({literal(observed)}, {literal(uuid.uuid4())})") == "already_observed"

    fixture.api(f"connectors/{name}/stop", "PUT")
    until(lambda: not slot_active(), "Order connector stopped")
    missing = {topic: event(topic, 2, old=True) for topic in DESTINATIONS}
    held = {topic: event(topic, 3, old=True)[0] for topic in DESTINATIONS}
    sql(f"SELECT pg_drop_replication_slot('{SLOT}')")
    sql(f"SELECT pg_create_logical_replication_slot('{SLOT}','pgoutput')")
    fixture.api(f"connectors/{name}/resume", "PUT")
    until(running, "Order CDC resumed on a new slot")

    for topic in DESTINATIONS:
        marker, _, _ = event(topic, 4)
        until(lambda: receipt(topic, marker) == "1", f"{topic} new slot relayed marker, skipped old WAL")
    original_ledger = ledger_snapshot()

    for topic, other in ((ORDER_TOPIC, NOTIFICATION_TOPIC), (NOTIFICATION_TOPIC, ORDER_TOPIC)):
        event_id, key, payload = missing[topic]
        # An older observer could leave a receipt for a different destination.
        sql(f"""
            INSERT INTO outbox_delivery_receipts(event_id,destination_topic,kafka_partition,kafka_offset,observed_at)
            VALUES ({literal(event_id)},{literal(other)},0,0,now() - interval '2 days')
            """)
        assert receipt(topic, event_id) == "" and receipt(topic, held[topic]) == ""
        assert sql(f"""
            WITH removed AS (DELETE FROM outbox_events WHERE event_id={literal(event_id)} RETURNING 1)
            SELECT count(*) FROM removed
            """) == "0"
        assert retained(event_id) and retained(held[topic])

        original = snapshot(event_id)
        request = literal(uuid.uuid4())
        args = f"{literal(event_id)}, {request}"
        outcomes = sql(f"""
            BEGIN;
            SELECT request_outbox_replay({args});
            SELECT request_outbox_replay({args});
            SELECT request_outbox_replay({literal(event_id)}, {literal(uuid.uuid4())});
            SELECT (to_jsonb(o) - 'cdc_replay_request_id') = {literal(original)}::jsonb
                FROM outbox_events o WHERE event_id={literal(event_id)};
            COMMIT;
            """).splitlines()
        assert outcomes == ["BEGIN", "requested", "already_requested", "request_changed", "t", "COMMIT"], outcomes
        until(lambda: receipt(topic, event_id) == "2", f"{topic} replay receipt")
        record = fixture.broker("kafka-console-consumer", "--topic", topic, "--partition", "0", "--offset", "2",
                                "--max-messages", "1", "--timeout-ms", "15000", "--property", "print.key=true")
        actual_key, actual_payload = record.split("\t", 1)
        assert actual_key == key and json.loads(actual_payload) == without_null_fields(payload)
        assert fixture.broker("kafka-get-offsets", "--topic", topic) == f"{topic}:0:3"
        until(lambda: not retained(event_id), f"{topic} scheduled trimmer accepted matching receipt")
        assert retained(held[topic]) and receipt(topic, held[topic]) == ""
        assert receipt(topic, event_id) == "2"
        print(f"PASS {topic}: loss retained unobserved events; replay restored the original event once; "
              "wrong-topic receipt did not enable cleanup", flush=True)

    assert ledger_snapshot() == original_ledger
    print("PASS order: replay kept the notification ledger and Order sequences unchanged", flush=True)


def main():
    jar = ROOT / "java/services/order-service/target/order-service-1.0.0-SNAPSHOT.jar"
    if not jar.is_file():
        raise RuntimeError("Build the Order service jar first")
    fixture = Fixture("order-outbox")
    try:
        fixture.boot((*DESTINATIONS, "t.payment.events.v2", "t.inventory.order.events.v1",
                      "__debezium-heartbeat.order-db"))
        drill(fixture, jar)
    except Exception:
        fixture.diagnose()
        raise
    finally:
        fixture.close()


if __name__ == "__main__":
    main()
