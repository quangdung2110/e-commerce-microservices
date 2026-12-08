"""Upgrade fixtures for the production migration image against disposable PostgreSQL."""

import os
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parent


def verify_compatibility(docker, database, network, image, password):
    results = {}
    for scenario in (legacy_user, user_consent_upgrade, legacy_product, order_upgrade, notification_upgrade,
                     promotion_receipts, review_lock_timeout, review_backfill, review_conflict):
        fixture = Fixture(docker, database, network, image, password, scenario.__name__)
        scenario(fixture)
        results[scenario.__name__] = "passed"
        print(f"migration compatibility: {scenario.__name__} passed", flush=True)
    return results


class Fixture:
    def __init__(self, docker, database, network, image, password, name):
        self.docker = docker
        self.database = database
        self.image = image
        self.network = network
        self.name = "upgrade_" + name
        self.env = {
            **os.environ,
            "FLYWAY_URL": f"jdbc:postgresql://database:5432/{self.name}?sslmode=disable",
            "FLYWAY_USER": "postgres",
            "FLYWAY_PASSWORD": password,
            "MIGRATE_DATABASE_URL": f"postgres://postgres:{password}@database:5432/{self.name}?sslmode=disable",
            "MIGRATION_REVIEW_BATCH_SIZE": "1",
            "MIGRATION_REVIEW_BATCH_DELAY_MS": "0",
            "MIGRATION_LEGACY_WRITERS_QUIESCED": "false",
        }
        docker("exec", database, "createdb", "-U", "postgres", self.name)

    def sql(self, statement, expected=None, failure=None):
        result = self.docker(
            "exec", "-i", self.database, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
            "-v", "VERBOSITY=verbose", "-U", "postgres", "-d", self.name, "-f", "-",
            input_text=statement, check=failure is None,
        )
        if failure is not None and (result.returncode == 0 or failure not in result.stderr):
            raise AssertionError(f"{self.name}: expected SQLSTATE {failure}")
        if expected is not None and result.stdout.strip() != expected:
            raise AssertionError(f"{self.name}: expected {expected!r}, got {result.stdout.strip()!r}")

    def run(self, service, *args, entrypoint=None, failure=None, **settings):
        env = {**self.env, "MIGRATION_SERVICE": service, **settings}
        keys = (*settings, "MIGRATION_SERVICE", "FLYWAY_URL", "FLYWAY_USER", "FLYWAY_PASSWORD",
                "MIGRATE_DATABASE_URL", "MIGRATION_REVIEW_BATCH_SIZE",
                "MIGRATION_REVIEW_BATCH_DELAY_MS", "MIGRATION_LEGACY_WRITERS_QUIESCED")
        flags = [item for key in dict.fromkeys(keys) for item in ("-e", key)]
        override = ["--entrypoint", entrypoint] if entrypoint else []
        result = self.docker("run", "--rm", "--network", self.network, "--read-only",
                             "--tmpfs", "/tmp:rw,size=256m,mode=1777", *flags, *override,
                             self.image, *args, env=env, check=False)
        if failure is None and result.returncode:
            raise AssertionError(f"{self.name}: migration runner failed (output redacted)")
        if failure is not None and (result.returncode == 0 or failure not in result.stderr):
            raise AssertionError(f"{self.name}: expected runner diagnostic {failure!r}")

    def old_flyway(self, service, target):
        self.run(service, "migrate", entrypoint="/flyway/flyway", FLYWAY_TARGET=str(target),
                 FLYWAY_LOCATIONS="filesystem:/sql/java/" + service)


def legacy_user(f):
    f.sql("""
        CREATE TABLE public.user_profiles(id uuid PRIMARY KEY);
        CREATE TABLE public.schema_migrations(version bigint PRIMARY KEY, dirty boolean NOT NULL);
        INSERT INTO public.schema_migrations VALUES (3, false);
    """)
    f.run("user-service", failure="Legacy User schema detected")
    f.sql("SELECT version, dirty FROM public.schema_migrations;", expected="3|f")
    f.sql("ALTER TABLE public.user_profiles RENAME TO displaced_profiles;")
    f.run("user-service", failure="User schema verification failed")
    f.sql("SELECT version, dirty FROM public.schema_migrations;", expected="3|f")


def user_consent_upgrade(f):
    f.run("user-service", "-path", "/sql/go/user-service", "-database",
          f.env["MIGRATE_DATABASE_URL"], "up", "1", entrypoint="/usr/local/bin/migrate")
    f.run("user-service", failure="user-service: pending migration is incompatible")
    f.sql("SELECT version, dirty FROM schema_migrations;", expected="1|f")
    f.run("user-service", MIGRATION_LEGACY_WRITERS_QUIESCED="true")
    f.sql("""
        SELECT column_default FROM information_schema.columns
        WHERE table_schema = 'user' AND table_name = 'user_preferences' AND column_name = 'marketing_enabled';
    """, expected="false")


def legacy_product(f):
    f.env["FLYWAY_URL"] = f.env["FLYWAY_URL"].removesuffix("?sslmode=disable")
    f.sql("""
        CREATE TABLE flyway_schema_history(script text NOT NULL, success boolean NOT NULL);
        INSERT INTO flyway_schema_history VALUES ('V1__initial_schema.sql', true);
    """)
    f.run("product-service", failure="Legacy Product Flyway history detected")
    f.sql("SELECT script, success FROM flyway_schema_history;", expected="V1__initial_schema.sql|t")


def order_upgrade(f):
    f.old_flyway("order-service", 1)
    f.run("order-service", failure="order-service: pending migration is incompatible")
    f.sql("""
        INSERT INTO orders (
            id, order_code, user_id, checkout_token, pricing_hash, items_hash,
            promotion_campaign_revision, total_amount_minor, total_discount_minor, final_amount_minor,
            inventory_allocation_plan_id, status, payment_status, saga_phase, payment_deadline_at
        ) VALUES (1, 'MIGRATION', gen_random_uuid(), 'migration', 'hash', 'hash', 0, 1, 0, 1,
                  'plan', 'COMPLETED', 'SUCCESS', 'DONE', now());
        INSERT INTO order_items (id, order_id, warehouse_id, status, delivery_address_snapshot)
        VALUES (1, 1, 'warehouse', 'DELIVERED', '{}');
        INSERT INTO order_item_lines (
            id, order_id, order_item_id, inventory_allocation_plan_id, allocation_plan_line_reference,
            allocated_warehouse_id, sku_id, product_id, quantity, unit_price_minor, discount_share_minor,
            net_amount_minor, fulfillment_status, snapshot_name, snapshot_name_search, delivered_at, delivery_proof_id
        ) VALUES (1, 1, 1, 'plan', 'line-1', 'warehouse', 'sku-1', 'product', 1, 1, 0, 1,
                  'DELIVERED', 'Product', 'product', '2025-01-01T00:00:00Z', 'legacy-proof');
        SELECT max(version) FROM flyway_schema_history WHERE success;
    """, expected="1")
    f.run("order-service", MIGRATION_LEGACY_WRITERS_QUIESCED="true")
    f.sql("""
        SELECT delivery_reference, delivery_confirmation_legacy,
               delivered_at = '2025-01-01T00:00:00Z'::timestamptz
        FROM order_item_lines WHERE id = 1;
    """, expected="legacy-proof|t|t")


def notification_upgrade(f):
    f.run("notification-service", "-path", "/sql/go/notification-service", "-database",
          f.env["MIGRATE_DATABASE_URL"], "up", "3", entrypoint="/usr/local/bin/migrate")
    f.run("notification-service", failure="notification-service: pending migration is incompatible")
    f.sql("""
        INSERT INTO notification_request (id, source, event_id, event_type, input_kind, decision)
        VALUES ('00000000-0000-0000-0000-000000000001', '/services/order', 'order-1', 'event', 'fact', 'DECIDED');
        INSERT INTO notification_delivery (id, request_id, lane, channel, template, status, next_attempt_at, expires_at)
        VALUES (gen_random_uuid(), '00000000-0000-0000-0000-000000000001',
                'transactional', 'in_app', 'order-status', 'PENDING', now(), now() + interval '1 day');
        SELECT version, dirty FROM schema_migrations;
    """, expected="3|f")
    f.run("notification-service", MIGRATION_LEGACY_WRITERS_QUIESCED="true")
    f.sql("SELECT source FROM notification_delivery;", expected="/services/order")


def promotion_receipts(f):
    f.old_flyway("promotion-service", 1)
    f.sql((ROOT / "fixtures/promotion-legacy-receipt.sql").read_text(encoding="utf-8"))
    f.run("promotion-service", failure="promotion-service: pending migration is incompatible")
    f.run("promotion-service", MIGRATION_LEGACY_WRITERS_QUIESCED="true")
    f.sql("""
        UPDATE promotion_command_receipts SET redis_finalized_at = now()
        WHERE idempotency_key = 'legacy-cancel';
        SELECT redis_finalized_at IS NOT NULL FROM promotion_command_receipts;
    """, expected="t")
    f.sql("""
        INSERT INTO promotion_command_receipts (
            id, operation_type, idempotency_key, promotion_id, order_id, wallet_id,
            request_hash, amount_vnd, result_code, resulting_wallet_status, response_payload,
            completed_at, retain_until
        ) VALUES (gen_random_uuid(), 'CANCEL_CONFIRMED', 'new-cancel', 1, 2, 1,
                  repeat('a', 64), 100, 'APPLIED', 'SAVED', '{}', now(), now() + interval '1 day');
    """, failure="23514")
    f.sql("""
        UPDATE promotion_command_receipts SET migration_record_id = gen_random_uuid();
    """, failure="23514")
    f.sql("""
        INSERT INTO promotion_command_receipts (
            id, operation_type, idempotency_key, promotion_id, order_id, wallet_id,
            request_hash, amount_vnd, result_code, resulting_wallet_status, response_payload,
            completed_at, retain_until, migration_record_id, pre_watermark_evidence_sha256
        ) VALUES (gen_random_uuid(), 'CANCEL_CONFIRMED', 'new-valid-cancel', 1, 2, 1,
                  repeat('a', 64), 100, 'APPLIED', 'SAVED', '{}', now(), now() + interval '1 day',
                  gen_random_uuid(), repeat('b', 64));
    """)


def review_lock_timeout(f):
    f.old_flyway("review-service", 3)
    with subprocess.Popen(
        ["docker", "exec", "-i", f.database, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
         "-U", "postgres", "-d", f.name],
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
    ) as reader:
        try:
            reader.stdin.write(
                "SET idle_in_transaction_session_timeout = '15s';"
                "BEGIN; LOCK TABLE review.reviews IN ACCESS SHARE MODE; SELECT 'locked';\n"
            )
            reader.stdin.flush()
            if reader.stdout.readline().strip() != "locked":
                raise AssertionError("Review fixture failed to acquire its read lock")
            f.run("review-service", failure="Flyway migration failed")
            f.sql("SELECT max(version) FROM flyway_schema_history WHERE success;", expected="3")
        finally:
            if reader.poll() is None:
                reader.communicate("ROLLBACK;\n\\q\n", timeout=5)
    f.run("review-service")


def prepare_review(f):
    f.sql("CREATE SCHEMA review;")
    f.env["FLYWAY_URL"] += "&currentSchema=review,public"
    f.old_flyway("review-service", 5)
    f.sql((ROOT / "fixtures/review-content-edits.sql").read_text(encoding="utf-8"))
    f.old_flyway("review-service", 6)


def review_backfill(f):
    prepare_review(f)
    f.sql("""
        BEGIN;
        UPDATE review.reviews SET content = 'legacy rolling edit', edit_count = 1
        WHERE id = '00000000-0000-0000-0000-000000000004';
        SELECT review_test_append_edit(4, 4, 4);
        COMMIT;
        SELECT content_edited_at = date_trunc('day', now()) + interval '4 seconds'
        FROM review.reviews WHERE id = '00000000-0000-0000-0000-000000000004';
    """, expected="t")
    f.sql("""
        DO $$
        BEGIN
            WHILE (SELECT phase FROM review.backfill_content_edits(1)) = 'collect' LOOP
            END LOOP;
        END $$;
        BEGIN;
        DO $$ BEGIN PERFORM review.backfill_content_edits(1); END $$;
        ROLLBACK;
        SELECT last_review_id IS NULL, repaired FROM review.content_edit_backfill_progress;
        SELECT content_edited_at IS NULL FROM review.reviews
        WHERE id = '00000000-0000-0000-0000-000000000001';
    """, expected="t|0\nt")
    f.run("review-service")
    f.sql("SELECT phase, repaired, unresolved, conflicts FROM review.content_edit_backfill_progress;",
          expected="done|1|2|0")
    f.sql("""
        SELECT content_edited_at = date_trunc('day', now()) + interval '1 second',
               updated_at = '2025-01-01T00:00:00Z'::timestamptz
        FROM review.reviews WHERE id = '00000000-0000-0000-0000-000000000001';
        SELECT count(*) FROM review.content_edit_backfill_evidence;
    """, expected="t|t\n0")
    f.run("review-service")


def review_conflict(f):
    prepare_review(f)
    f.sql("""
        UPDATE review.reviews SET content_edited_at = '2025-01-01T00:00:00Z'
        WHERE id = '00000000-0000-0000-0000-000000000001';
    """)
    f.run("review-service", failure="Review backfill found conflicting timestamps")
    f.sql("SELECT phase, conflicts FROM review.content_edit_backfill_progress;", expected="done|1")
