package com.ecommerce.order.config;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.temporal.worker.MetricsType;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class TemporalMetricsTest {

    @Test
    void reportsWorkflowMetricsWithQueueTagsAndLeavesRegistryOpen() throws Exception {
        var registry = new SimpleMeterRegistry();
        try {
            try (var scope = new TemporalConfig().temporalMetricsScope(registry)) {
                var workflow = scope.tagged(Map.of("task_queue", "order-checkout-queue", "worker_type", "WorkflowWorker"));
                workflow.gauge(MetricsType.WORKER_TASK_SLOTS_USED).update(7);
                workflow.timer(MetricsType.WORKFLOW_TASK_SCHEDULE_TO_START_LATENCY)
                        .record(com.uber.m3.util.Duration.ofSeconds(2));

                await().atMost(Duration.ofSeconds(4)).untilAsserted(() -> {
                    var slots = registry.find(MetricsType.WORKER_TASK_SLOTS_USED)
                            .tag("task_queue", "order-checkout-queue").gauge();
                    var latency = registry.find(MetricsType.WORKFLOW_TASK_SCHEDULE_TO_START_LATENCY)
                            .tag("task_queue", "order-checkout-queue").timer();
                    assertThat(slots).isNotNull();
                    assertThat(latency).isNotNull();
                    assertThat(slots.value()).isEqualTo(7);
                    assertThat(latency.count()).isEqualTo(1);
                });
            }
            assertThat(registry.isClosed()).isFalse();
        } finally {
            registry.close();
        }
    }
}
