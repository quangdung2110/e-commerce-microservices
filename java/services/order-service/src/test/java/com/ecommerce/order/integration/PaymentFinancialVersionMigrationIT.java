package com.ecommerce.order.integration;

import com.ecommerce.order.store.PaymentAttemptStore;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class PaymentFinancialVersionMigrationIT {

    private static final String PAYMENT = "TXN_00000000000000000000000001";
    private static final String REFUND = "RFD_00000000000000000000000001";
    private static final String DISPUTE = "DSP_00000000000000000000000001";
    private static final String OTHER_DISPUTE = "DSP_00000000000000000000000002";

    @Test
    void upgradeUsesAcceptedV3FactsAndOnlyRecoversAnUnambiguousLatestRefundResult() {
        String external = System.getenv("TEST_DB_URL");
        try (PostgreSQLContainer<?> postgres = external == null
                ? new PostgreSQLContainer<>("postgres:16-alpine") : null) {
            if (postgres != null) {
                postgres.start();
            }
            String url = postgres == null ? external : postgres.getJdbcUrl();
            String user = postgres == null ? System.getenv().getOrDefault("DB_USERNAME", "postgres") : postgres.getUsername();
            String password = postgres == null ? System.getenv().getOrDefault("DB_PASSWORD", "postgres") : postgres.getPassword();
            String schema = "payment_version_migration_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
            admin.execute("CREATE EXTENSION IF NOT EXISTS pg_trgm WITH SCHEMA public");
            admin.execute("CREATE SCHEMA " + schema);
            try {
                Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema)
                        .target("3").load().migrate();
                String scopedUrl = url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema + ",public";
                JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(scopedUrl, user, password));
                seedCase(jdbc);
                insertFact(jdbc, "transaction.succeeded", 2, "ROUTED", null, "VND");
                insertFact(jdbc, "refund.processing", 10, "ROUTED", null, "VND");
                insertFact(jdbc, "dispute.opened", 20, "APPLIED", null, "VND");
                String rejectedSuccess = insertFact(jdbc, "refund.succeeded", 15, "REJECTED", "STALE_FINANCIAL_VERSION", "VND");
                String anomaly = insertFact(jdbc, "dispute.lost", 19, "APPLIED", null, "VND");
                insertDisputeAnomaly(jdbc, anomaly);

                Flyway flyway = Flyway.configure().dataSource(url, user, password).schemas(schema)
                        .defaultSchema(schema).target("4").load();
                assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
                flyway.validate();
                assertThat(flyway.migrate().migrationsExecuted).isZero();
                assertThat(jdbc.queryForList("SELECT financial_state_version FROM order_accepted_payment_facts ORDER BY 1",
                        Long.class)).containsExactly(2L, 10L, 20L);
                assertThat(recoverable(jdbc)).containsExactly(rejectedSuccess);

                insertFact(jdbc, "refund.reversed", 16, "REJECTED", "REFUND_AMOUNT_MISMATCH", "USD");
                assertThat(recoverable(jdbc)).containsExactly(rejectedSuccess);
                String rejectedReversal = insertFact(jdbc, "refund.reversed", 17, "REJECTED", "STALE_FINANCIAL_VERSION", "VND");
                assertThat(recoverable(jdbc)).containsExactly(rejectedReversal);
                String conflictingResult = insertFact(jdbc, "refund.failed", 17, "REJECTED", "STALE_FINANCIAL_VERSION", "VND");
                assertThat(recoverable(jdbc)).isEmpty();
                jdbc.update("UPDATE order_consumed_events SET reject_reason = 'REFUND_AMOUNT_MISMATCH' WHERE event_id = ?",
                        conflictingResult);
                assertThat(recoverable(jdbc)).containsExactly(rejectedReversal);

                PaymentAttemptStore attempts = new PaymentAttemptStore(new NamedParameterJdbcTemplate(jdbc));
                assertThat(attempts.acceptFinancialVersion(1, PAYMENT, "transaction", PAYMENT, 1)).isFalse();
                assertThat(attempts.acceptFinancialVersion(1, PAYMENT, "refund", REFUND, 9)).isFalse();
                assertThat(attempts.acceptFinancialVersion(1, PAYMENT, "dispute", DISPUTE, 19)).isFalse();
                assertThat(attempts.acceptFinancialVersion(1, PAYMENT, "dispute", OTHER_DISPUTE, 20)).isFalse();
                assertThat(attempts.acceptFinancialVersion(1, PAYMENT, "dispute", OTHER_DISPUTE, 19)).isTrue();
                assertThat(attempts.findByTransaction(PAYMENT).orElseThrow().lastFinancialStateVersion()).isEqualTo(20L);

                // A V3 worker still writing during a roll becomes visible through the retained inbox.
                jdbc.update("UPDATE order_payment_attempts SET last_financial_state_version = 21 WHERE order_id = 1");
                insertFact(jdbc, "refund.reversed", 21, "ROUTED", null, "VND");
                assertThat(recoverable(jdbc)).isEmpty();
                assertThat(attempts.acceptFinancialVersion(1, PAYMENT, "refund", REFUND, 18)).isFalse();
            } finally {
                admin.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    private static void seedCase(JdbcTemplate jdbc) {
        jdbc.update("""
                INSERT INTO orders (id, order_code, user_id, checkout_token, pricing_hash, items_hash,
                    promotion_campaign_revision, total_amount_minor, total_discount_minor, final_amount_minor,
                    inventory_allocation_plan_id, status, payment_status, saga_phase, payment_deadline_at,
                    captured_payment_transaction_id)
                VALUES (1, 'PAYMENT-MIGRATION', '11111111-1111-4111-8111-111111111111', 'migration', 'hash', 'hash',
                    0, 100, 0, 100, 'plan', 'RETURN_REQUESTED', 'REFUNDING', 'DONE', NOW(), ?)
                """, PAYMENT);
        jdbc.update("""
                INSERT INTO order_payment_attempts (order_id, payment_attempt_number, payment_transaction_id,
                    amount_minor, last_financial_state_version)
                VALUES (1, 1, ?, 100, 20)
                """, PAYMENT);
        jdbc.update("""
                INSERT INTO order_refund_cases (order_id, refund_request_id, workflow_id, trigger_source, reason_code,
                    request_principal_id, request_idempotency_key, request_digest, case_status, refund_mode,
                    refund_amount_locked_minor, refund_command_id, refund_transaction_id)
                VALUES (1, 'refund-req-1', 'order-refund-1', 'API_RETURN', 'DAMAGED', 'buyer', 'idempotency', 'digest',
                    'WAITING_PAYMENT_REFUND_RESULT', 'BUYER_RETURN_SELECTED_LINES', 50, 'command-1', ?)
                """, REFUND);
    }

    private static String insertFact(JdbcTemplate jdbc, String type, long version, String status, String reason,
                                     String currency) {
        String eventId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO order_consumed_events (source, event_id, event_type, order_id, stream_id, source_revision,
                    payload_sha256, payload, status, reject_reason)
                VALUES ('/services/payment', ?, ?, 1, ?, ?, ?, jsonb_build_object('data', jsonb_build_object(
                    'payment_attempt_number', 1, 'amount', jsonb_build_object('amount_minor', 100, 'currency', 'VND'),
                    'refund_amount', jsonb_build_object('amount_minor', 50, 'currency', ?::text),
                    'refund_transaction_id', ?::text, 'dispute_transaction_id', ?::text)), ?, ?)
                """, eventId, "com.ecommerce.payment." + type + ".v2", PAYMENT, version,
                (eventId + eventId).substring(0, 64), currency, REFUND, DISPUTE, status, reason);
        return eventId;
    }

    private static void insertDisputeAnomaly(JdbcTemplate jdbc, String eventId) {
        UUID caseId = UUID.randomUUID();
        UUID obligationId = UUID.randomUUID();
        jdbc.update("INSERT INTO order_financial_reconciliation_cases (order_id, case_id, case_status) VALUES (1, ?, 'OPEN')",
                caseId);
        jdbc.update("""
                INSERT INTO order_reconciliation_obligations (obligation_id, case_id, order_id, obligation_type,
                    resource_id, status)
                VALUES (?, ?, 1, 'CAPTURE_AFTER_TERMINAL_NON_CAPTURE', ?, 'OPEN')
                """, obligationId, caseId, PAYMENT);
        jdbc.update("""
                INSERT INTO order_reconciliation_evidence (evidence_id, obligation_id, source, reference, sha256)
                VALUES (?, ?, 'PAYMENT_RECONCILIATION', ?, ?)
                """, UUID.randomUUID(), obligationId, "payment-event/" + eventId, "a".repeat(64));
    }

    private static List<String> recoverable(JdbcTemplate jdbc) {
        return jdbc.queryForList("SELECT event_id FROM order_recoverable_refund_facts", String.class);
    }
}
