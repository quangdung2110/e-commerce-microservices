package com.platform.paymentservice.integration;

import com.platform.paymentservice.application.port.out.RetentionPort;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.platform.paymentservice.adapter.in.kafka.OutboxReceiptListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class RetentionTrimmerIT extends AbstractPaymentIT {
    private static final Instant NOW = Instant.parse("2026-09-25T10:00:00Z");
    private static final RetentionPort.Policy POLICY = new RetentionPort.Policy(15, 90, 12, 12, 7);
    private static final String TOPIC = "t.payment.events.v2";

    @Test
    void latest_freeze_survives_the_technical_retention_period() {
        reconciliation.setFreeze(true, "finance-ops", "INC-old", NOW.minusSeconds(800L * 86400));
        reconciliation.setFreeze(false, "finance-ops", "INC-new", NOW.minusSeconds(790L * 86400));
        retention.trim(POLICY, NOW, 100);
        assertThat(reconciliation.currentFreeze(true)).isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reconciliation_runs WHERE lane='CONTROL'", Integer.class)).isEqualTo(1);
    }

    @Test
    void expired_command_slot_survives_until_its_provider_operation_is_terminal() {
        String key = "retention-active-command";
        jdbc.update("""
                INSERT INTO payment_transactions
                  (id,order_id,payment_attempt_number,user_id,amount_minor,currency,status,expires_at)
                VALUES ('TXN_RETENTION_ACTIVE',999,1,?,100,'VND','INITIATING',now()+interval '15 minutes')
                """, UUID.randomUUID());
        idempotency.claim(key, com.platform.paymentservice.application.IdempotencyAction.INITIATE,
                "f".repeat(64), "old-worker", NOW.minusSeconds(86400), java.time.Duration.ofSeconds(45), NOW.minusSeconds(1));
        var operation = new com.platform.paymentservice.domain.ProviderOperation("POP_RETENTION_ACTIVE", "TXN_RETENTION_ACTIVE", null,
                com.platform.paymentservice.domain.ProviderOperationType.CREATE, "pay:create:TXN_RETENTION_ACTIVE", key,
                "{}", com.platform.paymentservice.domain.ProviderOperationStatus.REQUESTED, null, 0, null, null,
                NOW.plusSeconds(7 * 86400), NOW);
        var claim = (com.platform.paymentservice.application.port.out.ProviderOperationClaim.Acquired)
                providerOperations.createOrClaim(operation, "recovery-worker", NOW, java.time.Duration.ofSeconds(45));
        retention.trim(POLICY, NOW, 100);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_idempotency WHERE idempotency_key=?", Integer.class, key)).isEqualTo(1);
        assertThat(providerOperations.finish(operation.id(), "recovery-worker", claim.leaseToken(),
                new com.platform.paymentservice.application.port.out.ProviderOperationResult.Rejected(null, "{}"), NOW, null)).isTrue();
        retention.trim(POLICY, NOW, 100);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_idempotency WHERE idempotency_key=?", Integer.class, key)).isZero();
    }

    @Test
    void trims_eligible_technical_data_but_holds_outbox_without_kafka_receipt() {
        jdbc.update("""
                INSERT INTO payment_transactions
                  (id,order_id,payment_attempt_number,user_id,amount_minor,currency,
                   provider_transaction_id,status,expires_at,client_secret_ciphertext,
                   client_secret_key_id,client_expires_at)
                VALUES ('TXN_RETENTION',900,1,?,100,'VND','pi_retention','PENDING',
                        ?::timestamptz,decode('0102','hex'),'key-v1',?::timestamptz)
                """, UUID.randomUUID(), "2025-01-01T00:00:00Z", "2025-01-01T00:00:00Z");
        jdbc.update("""
                INSERT INTO webhook_logs
                  (stripe_event_id,event_type,event_created_at,livemode,raw_body_ciphertext,
                   raw_body_key_id,raw_body_sha256,stripe_signature_ciphertext,signing_secret_id,
                   verified_at,status,received_at,processed_at,payment_transaction_id)
                VALUES ('evt_retention','payment_intent.succeeded',?::timestamptz,false,
                        decode('0102','hex'),'key-v1',repeat('a',64),decode('0304','hex'),
                        'whsec-v1',?::timestamptz,'PROCESSED',?::timestamptz,
                        ?::timestamptz,'TXN_RETENTION')
                """, "2025-01-01T00:00:00Z", "2025-01-01T00:00:00Z",
                "2025-01-01T00:00:00Z", "2025-01-01T00:00:00Z");
        jdbc.update("""
                INSERT INTO payment_idempotency
                  (idempotency_key,action,request_fingerprint,status,resource_id,response_code,
                   response_body,created_at,completed_at,expires_at)
                VALUES ('expired-retention-key','INITIATE',repeat('b',64),'COMPLETED',
                        'TXN_RETENTION',200,'{}',?::timestamptz,?::timestamptz,?::timestamptz)
                """, "2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z", "2025-01-01T00:00:00Z");
        jdbc.update("""
                INSERT INTO reconciliation_runs
                  (lane,window_from,window_to,status,finished_at,started_at)
                VALUES ('OBJECT_STATE',?::timestamptz,?::timestamptz,'COMPLETED',
                        ?::timestamptz,?::timestamptz)
                """, "2024-01-01T00:00:00Z", "2024-01-02T00:00:00Z",
                "2024-01-02T00:00:00Z", "2024-01-01T00:00:00Z");
        jdbc.update("""
                INSERT INTO outbox_events
                  (event_id,aggregate_id,event_type,partition_key,headers,payload,created_at)
                VALUES (?::uuid,'TXN_RETENTION','test.event','900','{}','{}',?::timestamptz)
                """, "00000000-0000-4000-8000-000000000900", "2024-01-01T00:00:00Z");

        RetentionPort.Result result = retention.trim(POLICY, NOW, 5000);

        assertThat(result.clientSecretsShredded()).isEqualTo(1);
        assertThat(result.webhookMetadataDeleted()).isEqualTo(1);
        assertThat(result.idempotencyDeleted()).isEqualTo(1);
        assertThat(result.reconciliationRunsDeleted()).isEqualTo(1);
        assertThat(result.oldestExpiredOutboxWithoutReceipt()).isEqualTo(Instant.parse("2024-01-01T00:00:00Z"));
        assertThat(result.outboxDeleted()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT client_secret_ciphertext IS NULL FROM payment_transactions WHERE id='TXN_RETENTION'", Boolean.class)).isTrue();
    }

    @Test
    void seven_year_financial_delete_requires_export_manifest_and_no_legal_hold() {
        jdbc.update("""
                INSERT INTO payment_transactions
                  (id,order_id,payment_attempt_number,user_id,amount_minor,currency,
                   provider_transaction_id,status,expires_at,succeeded_at,updated_at)
                VALUES ('TXN_ARCHIVE',901,1,?,100,'VND','pi_archive','SUCCESS',
                        ?::timestamptz,?::timestamptz,?::timestamptz)
                """, UUID.randomUUID(), "2018-01-01T00:00:00Z",
                "2018-01-01T00:00:00Z", "2018-01-01T00:00:00Z");
        jdbc.update("""
                INSERT INTO payment_status_history
                  (payment_transaction_id,transaction_type,transition_id,old_status,new_status,
                   financial_state_version,triggered_by,created_at)
                VALUES ('TXN_ARCHIVE','PAYMENT','T2','PENDING','SUCCESS',1,'WEBHOOK',
                        ?::timestamptz)
                """, "2018-01-01T00:00:00Z");
        assertThat(retention.trim(POLICY, NOW, 5000).financialPaymentsDeleted()).isZero();
        jdbc.update("""
                UPDATE payment_transactions SET financial_export_manifest_id='manifest-2018-01',
                       legal_hold_until=?::timestamptz WHERE id='TXN_ARCHIVE'
                """, "2026-09-26T00:00:00Z");
        assertThat(retention.trim(POLICY, NOW, 5000).financialPaymentsDeleted()).isZero();
        jdbc.update("UPDATE payment_transactions SET legal_hold_until=NULL WHERE id='TXN_ARCHIVE'");

        assertThat(retention.trim(POLICY, NOW, 5000).financialPaymentsDeleted()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_transactions WHERE id='TXN_ARCHIVE'", Integer.class))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_status_history WHERE payment_transaction_id='TXN_ARCHIVE'", Integer.class))
                .isZero();
    }

    @Test
    void receipt_requires_matching_topic_key_and_payload_and_only_deletes_its_old_outbox_row() {
        var listener = new OutboxReceiptListener(JsonMapper.builder().build(), jdbc, transactions.getTransactionManager());
        UUID observed = UUID.randomUUID();
        UUID missing = UUID.randomUUID();
        UUID fresh = UUID.randomUUID();
        String matching = payload(observed);
        insertOutbox(observed, "2024-01-01T00:00:00Z");
        insertOutbox(missing, "2024-01-01T00:00:00Z");
        insertOutbox(fresh, "2026-09-24T00:00:00Z");
        listener.observe(List.of(
                new ConsumerRecord<>("foreign-topic", 0, 0, "900", matching),
                new ConsumerRecord<>(TOPIC, 0, 1, "other-key", matching),
                new ConsumerRecord<>(TOPIC, 0, 2, "900", matching.replace("\"900\"", "\"999\""))));
        assertThat(retention.trim(POLICY, NOW, 100).outboxDeleted()).isZero();
        assertThat(jdbc.update("DELETE FROM outbox_events WHERE event_id=?", missing)).isZero();

        listener.observe(List.of(
                new ConsumerRecord<>(TOPIC, 0, 3, "900", matching),
                new ConsumerRecord<>(TOPIC, 0, 4, "900", matching),
                new ConsumerRecord<>(TOPIC, 0, 5, "900", payload(fresh))));
        assertThat(jdbc.queryForObject("SELECT kafka_offset FROM outbox_delivery_receipts WHERE event_id=?",
                Long.class, observed)).isEqualTo(3L);
        assertThat(retention.trim(POLICY, NOW, 100).outboxDeleted()).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT event_id FROM outbox_events", UUID.class))
                .containsExactlyInAnyOrder(missing, fresh);
        assertThat(jdbc.queryForList("SELECT event_id FROM outbox_delivery_receipts", UUID.class))
                .containsExactly(fresh);
    }

    private void insertOutbox(UUID id, String createdAt) {
        jdbc.update("""
                INSERT INTO outbox_events(event_id,aggregate_id,event_type,partition_key,headers,payload,created_at)
                VALUES (?,'fixture','test.event','900','{}',CAST(? AS jsonb),CAST(? AS timestamptz))
                """, id, payload(id).replace("\"data\":{", "\"data\":{\"nullable\":null,"), createdAt);
    }

    private static String payload(UUID id) {
        return """
                {"id":"%s","source":"/services/payment","data":{"order_id":"900"}}
                """.formatted(id);
    }
}
