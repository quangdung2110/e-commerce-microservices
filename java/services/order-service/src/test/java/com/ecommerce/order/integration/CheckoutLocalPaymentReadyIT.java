package com.ecommerce.order.integration;

import com.ecommerce.order.support.AbstractIntegrationTest;
import com.ecommerce.order.support.Fixtures;
import com.ecommerce.order.workflow.ActivityResults.Ready;
import com.ecommerce.order.workflow.CheckoutWorkflowImpl;
import com.ecommerce.order.workflow.WorkflowNames;
import io.temporal.api.enums.v1.EventType;
import io.temporal.common.WorkflowExecutionHistory;
import io.temporal.failure.ApplicationFailure;
import io.temporal.testing.WorkflowReplayer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;

@TestPropertySource(properties = "order.temporal.local-payment-ready=true")
class CheckoutLocalPaymentReadyIT extends AbstractIntegrationTest {

    @Test
    void retriesAfterCommitAndReplaysTheLocalActivityHistory() throws Exception {
        var first = new AtomicReference<Ready>();
        var retry = new AtomicReference<Ready>();
        doAnswer(call -> {
            Ready ready = (Ready) call.callRealMethod();
            if (first.compareAndSet(null, ready)) {
                throw ApplicationFailure.newFailure("Injected failure after commit", "TestPostCommitFailure");
            }
            retry.set(ready);
            return ready;
        }).when(orderActivities).markPaymentReady(anyLong());

        var request = Fixtures.submission(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                Fixtures.defaultLines(), 0, null);
        var response = submit(request);
        assertThat(response.status()).isEqualTo(201);
        long orderId = response.body().path("order_id").asLong();
        String workflowId = WorkflowNames.checkout(request.checkoutToken());

        Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(first.get()).isNotNull();
            assertThat(retry.get()).isEqualTo(first.get());
            assertThat(history(workflowId).getEvents()).anyMatch(e ->
                    e.getEventType() == EventType.EVENT_TYPE_MARKER_RECORDED
                            && "LocalActivity".equals(e.getMarkerRecordedEventAttributes().getMarkerName()));
        });
        var history = history(workflowId);
        assertThat(history.getEvents()).noneMatch(e ->
                e.getEventType() == EventType.EVENT_TYPE_ACTIVITY_TASK_SCHEDULED
                        && "MarkPaymentReadyActivity".equals(e.getActivityTaskScheduledEventAttributes().getActivityType().getName()));
        WorkflowReplayer.replayWorkflowExecution(history, CheckoutWorkflowImpl.class);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders WHERE checkout_token = ?",
                Integer.class, request.checkoutToken())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT state FROM order_checkout_submissions WHERE checkout_token = CAST(? AS uuid)",
                String.class, request.checkoutToken())).isEqualTo("PAYMENT_READY");
        var replay = submit(request);
        assertThat(replay.status()).isEqualTo(200);
        assertThat(replay.body().path("order_id").asLong()).isEqualTo(orderId);
    }

    private WorkflowExecutionHistory history(String workflowId) {
        return temporal.getWorkflowClient().fetchHistory(workflowId);
    }
}
