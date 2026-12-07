package com.ecommerce.inventory.worker;

import com.ecommerce.inventory.config.InventoryProperties;
import com.ecommerce.inventory.config.PoolContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Leased in-service workers (ADR-023). They never serve HTTP and never bypass domain
 * commands; {@code WORKERS_ENABLED=false} runs an API-only process profile of the same
 * artifact. Hot queues drain continuously while full batches are returned instead of
 * sleeping between batches.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(prefix = "inventory.workers", name = "enabled", havingValue = "true")
public class WorkerScheduler {

    private static final Logger log = LoggerFactory.getLogger(WorkerScheduler.class);

    private final WarehouseFanoutWorker fanout;
    private final ReadinessPublisher readiness;
    private final ExportSequencer sequencer;
    private final Reconciliation reconciliation;
    private final InventoryProperties.Workers settings;

    public WorkerScheduler(WarehouseFanoutWorker fanout, ReadinessPublisher readiness,
                           ExportSequencer sequencer, Reconciliation reconciliation,
                           InventoryProperties properties) {
        this.fanout = fanout;
        this.readiness = readiness;
        this.sequencer = sequencer;
        this.reconciliation = reconciliation;
        this.settings = properties.workers();
    }

    @Scheduled(fixedDelayString = "${inventory.workers.fanout-interval}")
    public void fanOut() {
        guarded("fan-out", () -> {
            while (!Thread.currentThread().isInterrupted() && fanout.runOnce()) {
                // drain active fanout jobs continuously
            }
        });
    }

    @Scheduled(fixedDelayString = "${inventory.workers.readiness-interval}")
    public void publishReadiness() {
        guarded("readiness", () -> {
            while (!Thread.currentThread().isInterrupted()
                    && readiness.runOnce() >= settings.readinessBatchSize()) {
                // drain backlog without idle sleep between full batches
            }
        });
    }

    @Scheduled(fixedDelayString = "${inventory.workers.sequencer-interval}")
    public void sequence() {
        guarded("sequencer", () -> {
            while (!Thread.currentThread().isInterrupted()
                    && sequencer.runOnce() >= settings.sequencerBatchSize()) {
                // drain unsequenced outbox without waiting for the next tick
            }
        });
    }

    @Scheduled(fixedDelayString = "${inventory.workers.orphan-scan-interval}")
    public void scanOrphans() {
        guarded("orphan-scan", reconciliation::scanOrphans);
    }

    @Scheduled(fixedDelayString = "${inventory.workers.bucket-scan-interval}")
    public void scanBuckets() {
        guarded("bucket-scan", reconciliation::scanBuckets);
    }

    @Scheduled(fixedDelayString = "${inventory.workers.availability-audit-interval}")
    public void auditAvailability() {
        guarded("availability-audit", reconciliation::auditAvailability);
    }

    @Scheduled(cron = "${inventory.workers.ledger-replay-cron}")
    public void replayLedger() {
        guarded("ledger-replay", reconciliation::replayLedger);
    }

    @Scheduled(fixedDelayString = "${inventory.workers.retention-interval}")
    public void applyRetention() {
        guarded("retention", reconciliation::applyRetention);
    }

    private static void guarded(String worker, Runnable work) {
        try {
            PoolContext.useWorker(work);
        } catch (RuntimeException e) {
            log.warn("{} worker pass failed; it retries on the next tick", worker, e);
        }
    }
}
