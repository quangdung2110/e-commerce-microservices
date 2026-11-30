package com.ecommerce.order.integration;

import com.ecommerce.order.support.AbstractIntegrationTest;
import com.ecommerce.order.support.Fixtures;
import com.ecommerce.order.workflow.CheckoutWorkflowImpl;
import com.ecommerce.order.workflow.WorkflowNames;
import io.temporal.api.enums.v1.EventType;
import io.temporal.common.WorkflowExecutionHistory;
import io.temporal.testing.WorkflowReplayer;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;

@TestPropertySource(properties = {
        "order.temporal.local-checkout-activities=true",
        "order.temporal.parallel-reserve=true"
})
class CheckoutOptimizationsIT extends AbstractIntegrationTest {

    @Test
    void localCheckpointsAndParallelRegularReservationsReplayAfterPayment() throws Exception {
        var request = Fixtures.submission(Fixtures.defaultLines(), 50_000, "promo-" + UUID.randomUUID());
        long orderId = paidOrder(request);
        String workflowId = WorkflowNames.checkout(request.checkoutToken());
        await("successful checkout workflow completion", () -> history(workflowId).getEvents().stream()
                .anyMatch(e -> e.getEventType() == EventType.EVENT_TYPE_WORKFLOW_EXECUTION_COMPLETED));

        WorkflowExecutionHistory history = history(workflowId);
        var scheduled = history.getEvents().stream()
                .filter(e -> e.getEventType() == EventType.EVENT_TYPE_ACTIVITY_TASK_SCHEDULED)
                .map(e -> e.getActivityTaskScheduledEventAttributes()).toList();
        List<String> regularNames = scheduled.stream().map(e -> e.getActivityType().getName()).toList();
        assertThat(regularNames).contains("ReserveInventoryActivity", "ReservePromotionActivity", "InitiatePaymentActivity")
                .doesNotContain("CreateOrderActivity", "MarkPaymentReadyActivity", "CompletePostPaymentActivity");
        assertThat(scheduled.stream().filter(e -> e.getActivityType().getName().startsWith("Reserve"))
                .map(e -> e.getWorkflowTaskCompletedEventId()).distinct()).hasSize(1);
        assertThat(history.getEvents().stream()
                .filter(e -> "LocalActivity".equals(e.getMarkerRecordedEventAttributes().getMarkerName()))).hasSize(3);
        assertThat(outbox(orderId, "com.ecommerce.order.paid.v1")).hasSize(1);
        WorkflowReplayer.replayWorkflowExecution(history, CheckoutWorkflowImpl.class);
    }

    @Test
    void promotionRejectIsCheckpointedWhileAnInventoryOutcomeIsUnknown() throws Exception {
        String user = UUID.randomUUID().toString();
        String token = UUID.randomUUID().toString();
        fakes.behaviour.put("promotion:" + user, "BUDGET_EXHAUSTED");
        var reserveCalls = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> {
            long orderId = call.getArgument(0);
            if (reserveCalls.incrementAndGet() == 1) {
                fakes.transportFailures.put("reserve:" + orderId, 1);
            }
            return call.callRealMethod();
        }).when(orderActivities).reserveInventory(anyLong());

        var request = Fixtures.submission(token, user, Fixtures.defaultLines(), 50_000, "promo-" + UUID.randomUUID());
        Response response = submit(request);
        assertThat(response.status()).isEqualTo(409);
        assertThat(response.body().path("code").asText()).isEqualTo("PROMOTION_RECALCULATION_NEEDED");
        long orderId = jdbc.queryForObject("SELECT id FROM orders WHERE checkout_token = ?", Long.class, token);
        awaitStatus(orderId, "CANCELLED");
        // Cleanup replays the frozen command inside CheckoutSaga, outside the preparation activity.
        assertThat(reserveCalls.get()).isEqualTo(1);
        assertThat(fakes.callsFor(orderId)).filteredOn(call -> call.startsWith("inventory.reserve")).hasSize(2);
        assertThat(fakes.callsFor(orderId)).contains("inventory.release:" + orderId + ":PRE_PAYMENT_SAGA_FAILED")
                .noneMatch(call -> call.startsWith("payment.initiate"));
    }

    @Test
    void inventoryRejectReleasesThePromotionWhichWasReservedInParallel() throws Exception {
        String user = UUID.randomUUID().toString();
        String token = UUID.randomUUID().toString();
        String promotionId = "promo-" + UUID.randomUUID();
        fakes.behaviour.put("reserve:plan-" + token, "REJECT_ALL");
        Response response = submit(Fixtures.submission(token, user, Fixtures.defaultLines(), 50_000, promotionId));
        assertThat(response.status()).isEqualTo(409);
        assertThat(response.body().path("code").asText()).isEqualTo("INVENTORY_RESERVATION_REJECTED");
        long orderId = jdbc.queryForObject("SELECT id FROM orders WHERE checkout_token = ?", Long.class, token);
        awaitStatus(orderId, "CANCELLED");
        assertThat(fakes.callsFor(orderId)).containsSubsequence(
                        "promotion.reserve:" + orderId + ":" + promotionId, "promotion.cancel:" + orderId + ":" + promotionId)
                .noneMatch(call -> call.startsWith("payment.initiate"));
    }

    private WorkflowExecutionHistory history(String workflowId) {
        return temporal.getWorkflowClient().fetchHistory(workflowId);
    }
}
