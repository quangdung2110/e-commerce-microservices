"""Upgrade fixtures for the production migration image against disposable PostgreSQL."""

import os
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parent


class Fixture:
    def __init__(self, docker, database, network, image, password, name):
        self.docker = docker
        self.database = database
        self.image = image
        self.network = network
        self.name = "upgrade_" + name
        self.owner = self.name + "_owner"
        self.env = {
            **os.environ,
            "FLYWAY_URL": f"jdbc:postgresql://database:5432/{self.name}?sslmode=disable",
            "FLYWAY_USER": self.owner,
            "FLYWAY_PASSWORD": password,
            "MIGRATE_DATABASE_URL": f"postgres://{self.owner}:{password}@database:5432/{self.name}?sslmode=disable",
            "MIGRATION_REVIEW_BATCH_SIZE": "1",
            "MIGRATION_REVIEW_BATCH_DELAY_MS": "0",
            "MIGRATION_LEGACY_WRITERS_QUIESCED": "false",
        }
        docker("exec", "-i", database, "psql", "-Xq", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
               input_text=f"CREATE ROLE {self.owner} LOGIN PASSWORD '{password}';\n"
                          f"CREATE DATABASE {self.name} OWNER {self.owner};\n")

    def sql(self, statement, expected=None, failure=None):
        result = self.docker(
            "exec", "-i", self.database, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
            "-v", "VERBOSITY=verbose", "-U", self.owner, "-d", self.name, "-f", "-",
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

    def old_go(self, service, count):
        self.run(service, "-path", "/sql/go/" + service, "-database",
                 self.env["MIGRATE_DATABASE_URL"], "up", str(count), entrypoint="/usr/local/bin/migrate")

    def verify_version(self, service, engine, version):
        if engine == "flyway":
            schema = "review" if service == "review-service" else "public"
            self.sql(f"""
                SELECT version FROM {schema}.flyway_schema_history
                WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1;
            """, expected=str(version))
        else:
            self.sql("SELECT version, dirty FROM public.schema_migrations;", expected=f"{version}|f")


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


def user_consent_upgrade(f, start):
    f.old_go("user-service", start)
    f.sql("""
        INSERT INTO "user".user_profiles (id, first_name, created_at)
        VALUES ('00000000-0000-0000-0000-000000000001', 'Untouched', '2025-01-01'),
               ('00000000-0000-0000-0000-000000000002', 'Changed', '2025-01-01');
        INSERT INTO "user".user_preferences (user_id, updated_at)
        VALUES ('00000000-0000-0000-0000-000000000001', '2025-01-01'),
               ('00000000-0000-0000-0000-000000000002', '2025-01-02');
    """)
    f.run("user-service", failure="user-service: pending migration is incompatible")
    f.sql("SELECT version, dirty FROM schema_migrations;", expected="1|f")
    f.run("user-service", MIGRATION_LEGACY_WRITERS_QUIESCED="true")
    f.sql("""
        SELECT column_default FROM information_schema.columns
        WHERE table_schema = 'user' AND table_name = 'user_preferences' AND column_name = 'marketing_enabled';
    """, expected="false")
    f.sql("""
        SELECT marketing_enabled, revision FROM "user".user_preferences ORDER BY user_id;
    """, expected="f|1\nt|1")
    f.sql("""
        UPDATE "user".user_preferences SET email_enabled = false
        WHERE user_id = '00000000-0000-0000-0000-000000000002'
        RETURNING email_enabled, marketing_enabled, revision;
    """, expected="f|t|2")


def legacy_product(f):
    f.env["FLYWAY_URL"] = f.env["FLYWAY_URL"].removesuffix("?sslmode=disable")
    f.sql("""
        CREATE TABLE flyway_schema_history(script text NOT NULL, success boolean NOT NULL);
        INSERT INTO flyway_schema_history VALUES ('V1__initial_schema.sql', true);
    """)
    f.run("product-service", failure="Legacy Product Flyway history detected")
    f.sql("SELECT script, success FROM flyway_schema_history;", expected="V1__initial_schema.sql|t")


def verify_outbox_recovery_schema(f, schema, outbox, replay_argument_types):
    f.sql(f"""
        SELECT EXISTS (
            SELECT FROM information_schema.columns
            WHERE table_schema = '{schema}' AND table_name = '{outbox}'
              AND column_name = 'cdc_replay_request_id' AND data_type = 'uuid'
        ), to_regclass('{schema}.outbox_delivery_receipts') IS NOT NULL,
           to_regprocedure('{schema}.request_outbox_replay({replay_argument_types})') IS NOT NULL;
    """, expected="t|t|t")


def order_upgrade(f, start):
    f.old_flyway("order-service", start)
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
                  'DELIVERED', 'Product', 'product', '2025-01-01T00:00:00Z', 'legacy-proof'),
                 (2, 1, 1, 'plan', 'line-2', 'warehouse', 'sku-2', 'product', 1, 1, 0, 1,
                  'DISPATCHED', 'Product', 'product', NULL, NULL);
        SELECT max(version) FROM flyway_schema_history WHERE success;
    """, expected="1")
    f.run("order-service", MIGRATION_LEGACY_WRITERS_QUIESCED="true")
    f.sql("""
        SELECT delivery_reference, delivery_confirmation_legacy,
               delivered_at = '2025-01-01T00:00:00Z'::timestamptz
        FROM order_item_lines WHERE id = 1;
    """, expected="legacy-proof|t|t")
    f.sql("""
        UPDATE order_item_lines SET fulfillment_status = 'DELIVERED',
            delivery_reference = 'new-confirmation',
            delivery_confirmed_by = '00000000-0000-0000-0000-000000000001',
            delivered_at = '2025-01-02T00:00:00Z', updated_at = now()
        WHERE id = 2 AND fulfillment_status = 'DISPATCHED'
        RETURNING delivery_reference, delivery_confirmation_legacy, delivery_confirmed_by IS NOT NULL;
    """, expected="new-confirmation|f|t")
    verify_outbox_recovery_schema(f, "public", "outbox_events", "uuid,uuid,uuid")


def notification_upgrade(f, start):
    f.old_go("notification-service", start)
    f.run("notification-service", failure="notification-service: pending migration is incompatible")
    f.sql("""
        INSERT INTO notification_request (id, source, event_id, event_type, input_kind, decision)
        VALUES ('00000000-0000-0000-0000-000000000001', '/services/order', 'order-1', 'event', 'fact', 'DECIDED');
        INSERT INTO notification_delivery (id, request_id, lane, channel, template, status, next_attempt_at, expires_at)
        VALUES (gen_random_uuid(), '00000000-0000-0000-0000-000000000001',
                'transactional', 'in_app', 'order-status', 'PENDING', now(), now() + interval '1 day');
        INSERT INTO user_preference (user_id, email_enabled, in_app_enabled, marketing_enabled, version)
        VALUES ('00000000-0000-0000-0000-000000000001', true, true, false, 7),
               ('00000000-0000-0000-0000-000000000002', true, true, true, 8);
        INSERT INTO outbox (id, aggregatetype, aggregateid, type, payload)
        VALUES ('00000000-0000-0000-0000-000000000001', 'Notification', 'order-1', 'event', '{}');
        SELECT version, dirty FROM schema_migrations;
    """, expected="3|f")
    f.run("notification-service", MIGRATION_LEGACY_WRITERS_QUIESCED="true")
    f.sql("SELECT source FROM notification_delivery;", expected="/services/order")
    f.sql("""
        SELECT marketing_enabled, source_revision, marketing_complaint_version
        FROM user_preference ORDER BY user_id;
    """, expected="f|0|7\nt|0|0")
    f.sql("""
        SELECT aggregateid, claimed_by IS NULL, claimed_until IS NULL FROM outbox;
    """, expected="order-1|t|t")


def verify_outbox_replay(f, table, setting):
    f.sql(f"""
        BEGIN;
        SELECT public.request_outbox_replay('00000000-0000-0000-0000-000000000010',
                                           '00000000-0000-0000-0000-000000000020');
        SELECT COALESCE(current_setting('{setting}', true), '') = '';
        DELETE FROM {table} WHERE event_id = '00000000-0000-0000-0000-000000000010' RETURNING event_id;
        SELECT cdc_replay_request_id FROM {table} WHERE event_id = '00000000-0000-0000-0000-000000000010';
        ROLLBACK;
    """, expected="requested\nt\n00000000-0000-0000-0000-000000000020")


def promotion_receipts(f, start):
    f.old_flyway("promotion-service", start)
    f.sql((ROOT / "fixtures/promotion-legacy-receipt.sql").read_text(encoding="utf-8"))
    f.sql("""
        INSERT INTO promotion_outbox_events (event_id, event_type, aggregate_type, aggregate_id,
                                             partition_key, dedup_key, payload)
        VALUES ('00000000-0000-0000-0000-000000000010', 'event', 'Promotion', '1', '1', 'legacy-event', '{}');
    """)
    f.run("promotion-service", failure="promotion-service: pending migration is incompatible")
    f.run("promotion-service", MIGRATION_LEGACY_WRITERS_QUIESCED="true")
    f.sql("SELECT to_regclass('public.idx_user_coupon_wallets_user_status_id') IS NOT NULL;", expected="t")
    f.sql("SELECT to_regclass('public.idx_user_coupon_wallets_updated_at') IS NOT NULL;", expected="t")
    f.sql("SELECT to_regclass('public.idx_promotion_command_receipts_completed_at') IS NOT NULL;", expected="t")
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
    verify_outbox_replay(f, "promotion_outbox_events", "promotion.outbox_replay_event")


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


def seed_review(f, start):
    f.sql("CREATE SCHEMA review;")
    f.env["FLYWAY_URL"] += "&currentSchema=review,public"
    f.old_flyway("review-service", start)
    f.sql((ROOT / "fixtures/review-content-edits.sql").read_text(encoding="utf-8"))


def review_upgrade(f, start):
    seed_review(f, start)
    f.run("review-service")
    f.sql("SELECT phase, repaired, unresolved, conflicts FROM review.content_edit_backfill_progress;",
          expected="done|1|2|0")
    f.sql("""
        SELECT content_edited_at = date_trunc('day', now()) + interval '1 second'
        FROM review.reviews WHERE id = '00000000-0000-0000-0000-000000000001';
    """, expected="t")
    verify_outbox_recovery_schema(f, "review", "review_outbox", "uuid,timestamptz,uuid,uuid")


def review_backfill(f):
    seed_review(f, 5)
    f.old_flyway("review-service", 6)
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
    seed_review(f, 5)
    f.old_flyway("review-service", 6)
    f.sql("""
        UPDATE review.reviews SET content_edited_at = '2025-01-01T00:00:00Z'
        WHERE id = '00000000-0000-0000-0000-000000000001';
    """)
    f.run("review-service", failure="Review backfill found conflicting timestamps")
    f.sql("SELECT phase, conflicts FROM review.content_edit_backfill_progress;", expected="done|1")



def auth_existing_accounts(f, start):
    f.old_go("auth-service", start)
    f.sql("""
        INSERT INTO auth.accounts (id, email, email_normalized, password_hash, status)
        VALUES ('00000000-0000-0000-0000-000000000001',
                'fixture@example.test', 'fixture@example.test', 'fixture-hash', 'ACTIVE');
        INSERT INTO auth.account_roles (account_id, role_code)
        VALUES ('00000000-0000-0000-0000-000000000001', 'USER');
    """)
    f.run("auth-service")
    f.sql("""
        UPDATE auth.accounts SET failed_login_count = failed_login_count + 1
        WHERE email_normalized = 'fixture@example.test';
        SELECT a.status, a.password_hash, a.failed_login_count, r.role_code
        FROM auth.accounts a JOIN auth.account_roles r ON r.account_id = a.id
        WHERE a.email_normalized = 'fixture@example.test';
    """, expected="ACTIVE|fixture-hash|1|USER")


def product_tombstone_upgrade(f, start):
    f.old_flyway("product-service", start)
    f.sql("""
        INSERT INTO categories (category_id, name, slug)
        VALUES ('00000000-0000-0000-0000-000000000001', 'Fixture category', 'fixture-category');
        INSERT INTO products (product_id, category_id, name, slug)
        VALUES ('00000000-0000-0000-0000-000000000011',
                '00000000-0000-0000-0000-000000000001', 'Active', 'fixture-active'),
               ('00000000-0000-0000-0000-000000000012',
                '00000000-0000-0000-0000-000000000001', 'Expired', 'fixture-expired');
        INSERT INTO product_markdown_projection (
            product_id, promotion_rule_id, source_revision, state,
            discount_type, discount_bps, starts_at, ends_at
        )
        SELECT product_id, CASE slug WHEN 'fixture-active' THEN 11 ELSE 12 END, 8,
               CASE slug WHEN 'fixture-active' THEN 'ACTIVE' ELSE 'INACTIVE' END,
               'PERCENTAGE', 500, '2025-01-01', '2025-01-10'
        FROM products;
    """)
    f.run("product-service", failure="product-service: pending migration is incompatible")
    f.verify_version("product-service", "flyway", 1)
    f.sql("SELECT count(*) FROM product_markdown_projection WHERE promotion_rule_id IS NOT NULL;", expected="2")
    f.run("product-service", MIGRATION_LEGACY_WRITERS_QUIESCED="true")
    f.sql("""
        SELECT state, promotion_rule_id, discount_bps, inactive_reason, source_revision,
               starts_at IS NULL AND ends_at IS NULL
        FROM product_markdown_projection ORDER BY product_id;
    """, expected="ACTIVE|11|500||8|f\nINACTIVE|||EXPIRED|8|t")
    f.sql("""
        UPDATE product_markdown_projection SET inactive_reason = 'ADMIN_DISABLED', source_revision = 9
        WHERE state = 'INACTIVE' RETURNING inactive_reason, source_revision;
    """, expected="ADMIN_DISABLED|9")
    verify_outbox_recovery_schema(f, "public", "product_outbox_events", "uuid,uuid,uuid")


def inventory_readiness_upgrade(f, start):
    f.old_flyway("inventory-service", start)
    f.sql("""
        INSERT INTO search_projection_readiness (sku_id, catalog_revision, registered_at, revoked_at)
        VALUES ('registered', 5, '2025-01-01', NULL), ('revoked', 7, '2025-01-01', '2025-01-02');
        INSERT INTO readiness_publication_task (sku_id, catalog_revision, created_at)
        VALUES ('registered', 5, '2025-01-01');
    """)
    f.run("inventory-service")
    f.sql("""
        SELECT sku_id, catalog_revision, registered_at IS NOT NULL, revoked_at IS NOT NULL
        FROM search_projection_readiness ORDER BY sku_id;
    """, expected="registered|5|t|f\nrevoked|7|t|t")
    f.sql("""
        SELECT sku_id, catalog_revision, claimed_at IS NULL, claim_token IS NULL
        FROM readiness_publication_task;
        SELECT to_regclass('public.idx_readiness_publication_task_claimable') IS NOT NULL;
    """, expected="registered|5|t|t\nt")
    f.sql("SELECT to_regclass('public.idx_stock_position_sku_covering') IS NOT NULL;", expected="t")
    f.sql("""
        INSERT INTO search_projection_readiness (sku_id, catalog_revision, registered_at)
        VALUES ('registered', 6, '2025-01-03')
        ON CONFLICT (sku_id) DO UPDATE SET catalog_revision = EXCLUDED.catalog_revision,
            registered_at = EXCLUDED.registered_at, revoked_at = NULL
        RETURNING catalog_revision;
        INSERT INTO search_projection_readiness (sku_id, catalog_revision, revoked_at)
        VALUES ('revoked-before-registration', 9, '2025-01-03')
        RETURNING registered_at IS NULL AND revoked_at IS NOT NULL;
    """, expected="6\nt")
    f.sql("""
        INSERT INTO search_projection_readiness (sku_id, catalog_revision)
        VALUES ('missing-both-timestamps', 10);
    """, failure="23514")


def payment_signed_reconciliation_upgrade(f, start):
    f.old_flyway("payment-service", start)
    f.sql("""
        INSERT INTO reconciliation_runs (
            lane, window_from, window_to, status, captured_amount_minor,
            refunded_amount_minor, fee_amount_minor, finished_at
        ) VALUES ('BALANCE_LEDGER', '2025-01-01', '2025-01-02', 'COMPLETED',
                  9000, 300, 50, '2025-01-02');
        INSERT INTO outbox_events (event_id, aggregate_id, event_type, partition_key, headers, payload)
        VALUES ('00000000-0000-0000-0000-000000000010', '1', 'event', '1', '{}', '{}');
    """)
    f.run("payment-service")
    f.sql("""
        SELECT captured_amount_minor, refunded_amount_minor, fee_amount_minor
        FROM reconciliation_runs WHERE window_from = '2025-01-01';
    """, expected="9000|300|50")
    f.sql("""
        INSERT INTO reconciliation_runs (lane, window_from, window_to, status)
        VALUES ('OBJECT_STATE', '2025-01-03', '2025-01-04', 'RUNNING')
        RETURNING refunded_amount_minor, fee_amount_minor;
    """, expected="0|0")
    f.sql("""
        INSERT INTO reconciliation_runs (
            lane, window_from, window_to, status, refunded_amount_minor, fee_amount_minor, finished_at
        ) VALUES ('BALANCE_LEDGER', '2025-01-02', '2025-01-03', 'COMPLETED', -300, -50, '2025-01-03')
        RETURNING refunded_amount_minor, fee_amount_minor;
    """, expected="-300|-50")
    f.sql("UPDATE reconciliation_runs SET captured_amount_minor = -1;", failure="23514")
    verify_outbox_replay(f, "outbox_events", "payment.outbox_replay_event")
    f.sql("SELECT to_regclass('public.idx_provider_operations_command_idempotency_key') IS NOT NULL;", expected="t")
    f.sql("SELECT to_regclass('public.idx_webhook_logs_received_at') IS NOT NULL;", expected="t")
    f.sql("SELECT to_regclass('public.idx_payment_transactions_client_expires_at') IS NOT NULL;", expected="t")


# The version on the right must match the schema reached on the populated fixture.
# Update its assertions for the new behavior whenever a migration advances that version.
UPGRADE_CASES = {
    "auth-service": (1, 1, "repeat", auth_existing_accounts),
    "inventory-service": (6, 10, "rolling-sql", inventory_readiness_upgrade),
    "notification-service": (3, 6, "maintenance", notification_upgrade),
    "order-service": (1, 9, "maintenance", order_upgrade),
    "payment-service": (2, 6, "rolling-sql", payment_signed_reconciliation_upgrade),
    "product-service": (1, 5, "maintenance", product_tombstone_upgrade),
    "promotion-service": (1, 7, "maintenance", promotion_receipts),
    "review-service": (5, 7, "rolling-sql", review_upgrade),
    "user-service": (1, 3, "maintenance", user_consent_upgrade),
}
ADDITIONAL_CASES = (legacy_user, legacy_product, review_lock_timeout, review_backfill, review_conflict)


def verify_compatibility(docker, database, network, image, password, engines):
    missing = sorted(set(engines) - UPGRADE_CASES.keys())
    obsolete = sorted(UPGRADE_CASES.keys() - set(engines))
    if missing or obsolete:
        raise RuntimeError(f"Upgrade fixtures must match the GitOps migration owners (missing={missing}, obsolete={obsolete})")

    results, upgrades = {}, {}
    for service, (start, target, mode, scenario) in UPGRADE_CASES.items():
        fixture = Fixture(docker, database, network, image, password, scenario.__name__)
        scenario(fixture, start)
        fixture.verify_version(service, engines[service], target)
        results[scenario.__name__] = "passed"
        upgrades[service] = {"from": start, "to": target, "mode": mode, "scenario": scenario.__name__}
        print(f"{service}: {start} -> {target} ({mode}) passed", flush=True)

    for scenario in ADDITIONAL_CASES:
        fixture = Fixture(docker, database, network, image, password, scenario.__name__)
        scenario(fixture)
        results[scenario.__name__] = "passed"
        print(f"migration compatibility: {scenario.__name__} passed", flush=True)
    return results, upgrades
