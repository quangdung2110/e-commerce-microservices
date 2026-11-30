package com.ecommerce.order.config;

import com.ecommerce.order.worker.TemporalWorkflowGateway;
import com.ecommerce.order.worker.WorkflowGateway;
import com.ecommerce.order.workflow.CheckoutWorkflowImpl;
import com.ecommerce.order.workflow.FinalizationWorkflowImpl;
import com.ecommerce.order.workflow.OrderActivities;
import com.ecommerce.order.workflow.ReconciliationWorkflowImpl;
import com.ecommerce.order.workflow.RefundWorkflowImpl;
import com.uber.m3.tally.RootScopeBuilder;
import com.uber.m3.tally.Scope;
import io.micrometer.core.instrument.MeterRegistry;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowClientOptions;
import io.temporal.common.reporter.MicrometerClientStatsReporter;
import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;
import io.temporal.worker.WorkerOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.List;

/** Temporal client and the worker for the three Order task queues (operations.md §8). */
@Configuration
@ConditionalOnProperty(prefix = "order.temporal", name = "enabled", havingValue = "true", matchIfMissing = true)
public class TemporalConfig {

    @Bean(destroyMethod = "shutdown")
    public WorkflowServiceStubs workflowServiceStubs(
            OrderProperties properties,
            @Qualifier("temporalMetricsScope") ObjectProvider<Scope> metrics,
            @Value("${order.temporal.health-check-attempt-timeout}") Duration healthCheckAttemptTimeout) {
        // The SDK uses this deadline when WorkerFactory.start() fetches server capabilities.
        var options = WorkflowServiceStubsOptions.newBuilder()
                .setTarget(properties.temporal().target())
                .setHealthCheckAttemptTimeout(healthCheckAttemptTimeout);
        metrics.ifAvailable(options::setMetricsScope);
        return WorkflowServiceStubs.newServiceStubs(options.build());
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "order.temporal", name = "metrics-enabled", havingValue = "true")
    public Scope temporalMetricsScope(MeterRegistry registry) {
        var reporter = new MicrometerClientStatsReporter(registry) {
            @Override
            public void close() {
                // Spring owns the shared registry and closes it when the application stops.
            }
        };
        return new RootScopeBuilder().reporter(reporter)
                .reportEvery(com.uber.m3.util.Duration.ofSeconds(1));
    }

    @Bean
    public WorkflowClient workflowClient(WorkflowServiceStubs stubs, OrderProperties properties) {
        return WorkflowClient.newInstance(stubs, WorkflowClientOptions.newBuilder()
                .setNamespace(properties.temporal().namespace())
                .build());
    }

    @Bean
    public WorkflowGateway workflowGateway(WorkflowClient client) {
        return new TemporalWorkflowGateway(client);
    }

    @Bean
    public WorkerFactory workerFactory(WorkflowClient client, OrderProperties properties, OrderActivities activities) {
        WorkerFactory factory = WorkerFactory.newInstance(client);
        if (properties.temporal().workerEnabled()) {
            registerWorkers(factory, properties, activities);
        }
        return factory;
    }

    /** Registers every workflow type and the activity bean on all three queues. */
    public static void registerWorkers(WorkerFactory factory, OrderProperties properties, OrderActivities activities) {
        var temporal = properties.temporal();
        WorkerOptions workerOptions = WorkerOptions.newBuilder()
                .setMaxConcurrentWorkflowTaskPollers(temporal.workflowPollers())
                .setMaxConcurrentActivityTaskPollers(temporal.activityPollers())
                .setMaxConcurrentWorkflowTaskExecutionSize(temporal.maxConcurrentWorkflowTasks())
                .setMaxConcurrentActivityExecutionSize(temporal.maxConcurrentActivities())
                .setMaxConcurrentLocalActivityExecutionSize(temporal.maxConcurrentLocalActivities())
                .build();
        for (String queue : List.of(temporal.checkoutQueue(), temporal.refundQueue(),
                temporal.reconciliationQueue())) {
            Worker worker = factory.newWorker(queue, workerOptions);
            worker.registerWorkflowImplementationTypes(CheckoutWorkflowImpl.class, RefundWorkflowImpl.class,
                    FinalizationWorkflowImpl.class, ReconciliationWorkflowImpl.class);
            worker.registerActivitiesImplementations(activities);
        }
    }

    @Bean
    public SmartLifecycle temporalWorkerLifecycle(WorkerFactory factory, OrderProperties properties) {
        return new SmartLifecycle() {
            private volatile boolean running;

            @Override
            public void start() {
                if (properties.temporal().workerEnabled()) {
                    factory.start();
                }
                running = true;
            }

            @Override
            public void stop() {
                if (properties.temporal().workerEnabled()) {
                    factory.shutdown();
                }
                running = false;
            }

            @Override
            public boolean isRunning() {
                return running;
            }
        };
    }
}
