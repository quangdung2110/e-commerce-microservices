package com.ecommerce.order.messaging;

import com.ecommerce.order.common.Json;
import com.ecommerce.order.domain.OrderStatus;
import com.ecommerce.order.domain.PaymentStatus;
import com.ecommerce.order.service.ReconciliationLedger;
import com.ecommerce.order.service.WorkflowEnqueuer;
import com.ecommerce.order.store.InboxStore;
import com.ecommerce.order.store.OrderStore;
import com.ecommerce.order.store.OrderStore.OrderRow;
import com.ecommerce.order.store.PaymentAttemptStore;
import com.ecommerce.order.store.PaymentAttemptStore.AttemptRow;
import com.ecommerce.order.store.RefundStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PaymentIntakeOptimizationTest {

    @Test
    void inboxInsertFastPathUsesSingleUpdateWithoutPreSelects() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.update(anyString(), any(MapSqlParameterSource.class))).thenReturn(1);
        InboxStore store = new InboxStore(jdbc);

        InboxStore.InsertResult result = store.insert("/services/payment", "ev-1", "t", 100L, "TXN_1", 1L,
                "sha1", "{}", "RECEIVED");

        assertEquals(InboxStore.InsertResult.INSERTED, result);
        verify(jdbc, times(1)).update(anyString(), any(MapSqlParameterSource.class));
        verify(jdbc, never()).query(anyString(), anyMap(), any(RowMapper.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void inboxInsertConflictClassifiesDuplicateAndSemanticCollision() {
        NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
        when(jdbc.update(anyString(), any(MapSqlParameterSource.class))).thenReturn(0, 1);
        InboxStore.InboxRow existing = new InboxStore.InboxRow("/services/payment", "ev-0", "t", 100L, "TXN_1", 1L,
                "sha-other", "{}", "ROUTED");
        // First query (find by eventId) empty -> second query (findSemantic) returns conflicting row
        when(jdbc.query(anyString(), anyMap(), any(RowMapper.class))).thenReturn(List.of(), List.of(existing));

        InboxStore store = new InboxStore(jdbc);
        InboxStore.InsertResult result = store.insert("/services/payment", "ev-2", "t", 100L, "TXN_1", 1L,
                "sha-new", "{}", "RECEIVED");

        assertEquals(InboxStore.InsertResult.SEMANTIC_COLLISION, result);
        verify(jdbc, times(2)).update(anyString(), any(MapSqlParameterSource.class));
    }

    @Test
    void paymentIntakeReusesLockedOrderRowWithoutSecondFind() {
        InboxStore inbox = mock(InboxStore.class);
        OrderStore orders = mock(OrderStore.class);
        PaymentAttemptStore attempts = mock(PaymentAttemptStore.class);
        RefundStore refunds = mock(RefundStore.class);
        ReconciliationLedger reconciliation = mock(ReconciliationLedger.class);
        WorkflowEnqueuer enqueuer = mock(WorkflowEnqueuer.class);
        TransactionTemplate tx = new TransactionTemplate(new NoOpTransactionManager());
        Json json = new Json(new ObjectMapper());
        SimpleMeterRegistry meters = new SimpleMeterRegistry();

        String txn = "TXN_00000000000000000000000001";
        OrderRow row = new OrderRow(
                100L, "ORD-100", UUID.randomUUID(), "chk-100", "sha256:0", "sha256:0", 0L,
                500000L, 0L, 500000L, "plan-100", OrderStatus.PENDING_PAYMENT, PaymentStatus.PENDING,
                "WAITING_PAYMENT", 1, txn, null, null, Instant.now().plusSeconds(600), null,
                null, null, null, null, 0L, 0L, null, null, null, null, Instant.now(), Instant.now());

        when(orders.lock(100L)).thenReturn(Optional.of(row));
        when(inbox.insert(anyString(), anyString(), anyString(), eq(100L), eq(txn), eq(1L), anyString(), anyString(), eq("RECEIVED")))
                .thenReturn(InboxStore.InsertResult.INSERTED);
        when(attempts.findByTransaction(txn)).thenReturn(Optional.of(
                new AttemptRow(100L, 1, txn, 500000L, "VND", null, null, 0L, null, Instant.now(), null)));
        when(attempts.acceptFinancialVersion(100L, txn, "transaction", txn, 1L)).thenReturn(true);
        when(enqueuer.checkout("chk-100")).thenReturn(
                new WorkflowEnqueuer.Start("wf-chk-100", "CheckoutWorkflow", "order-checkout-queue", Map.of()));

        String payload = """
                {
                  "specversion": "1.0",
                  "id": "11111111-1111-4111-8111-111111111111",
                  "source": "/services/payment",
                  "type": "com.ecommerce.payment.transaction.succeeded.v2",
                  "dataschema": "/contracts/events/payment/v2/schemas/payment-succeeded.schema.json",
                  "subject": "payments/TXN_00000000000000000000000001",
                  "time": "2026-12-07T00:00:00Z",
                  "datacontenttype": "application/json",
                  "data": {
                    "schema_version": 2,
                    "order_id": "100",
                    "payment_transaction_id": "TXN_00000000000000000000000001",
                    "payment_attempt_number": 1,
                    "financial_state_version": 1,
                    "amount": {"amount_minor": 500000, "currency": "VND"},
                    "occurred_at": "2026-12-07T00:00:00Z"
                  }
                }
                """;

        PaymentIntake intake = new PaymentIntake(inbox, orders, attempts, refunds, reconciliation, enqueuer, tx, json, meters);
        intake.handle("100", payload);

        verify(orders, times(1)).lock(100L);
        verify(orders, never()).find(anyLong());
        verify(inbox).setStatus("/services/payment", "11111111-1111-4111-8111-111111111111", "ROUTED", null);
    }

    private static final class NoOpTransactionManager implements PlatformTransactionManager {
        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {
        }

        @Override
        public void rollback(TransactionStatus status) {
        }
    }
}
