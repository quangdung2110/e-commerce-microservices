package com.ecommerce.inventory.worker;

import com.ecommerce.inventory.config.InventoryProperties;
import com.ecommerce.inventory.store.AvailabilityStore.DirtyClaim;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** One coordinator claims a batch, lets the workers drain it, then claims the next batch. */
@Component
@ConditionalOnProperty(prefix = "inventory.workers", name = "enabled", havingValue = "true")
class AvailabilityProjectorRunner implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(AvailabilityProjectorRunner.class);
    private static final Duration SHUTDOWN_WAIT = Duration.ofSeconds(5);

    private final AvailabilityProjector projector;
    private final InventoryProperties.Workers settings;
    private volatile boolean running;
    private Thread coordinator;
    private ThreadPoolExecutor workers;

    AvailabilityProjectorRunner(AvailabilityProjector projector, InventoryProperties properties) {
        this.projector = projector;
        this.settings = properties.workers();
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        if (coordinator != null && (coordinator.isAlive() || !workers.isTerminated())) {
            throw new IllegalStateException("Previous availability projector batch is still stopping");
        }
        int parallelism = settings.projectorParallelism();
        ThreadPoolExecutor executor = new ThreadPoolExecutor(parallelism, parallelism, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(parallelism),
                Thread.ofPlatform().daemon().name("inventory-projector-worker-", 1).factory());
        workers = executor;
        coordinator = Thread.ofPlatform().daemon().name("inventory-projector-coordinator")
                .unstarted(() -> loop(executor));
        running = true;
        coordinator.start();
    }

    private static final long MAX_IDLE_SLEEP_MS = 500;

    private void loop(ThreadPoolExecutor executor) {
        long baseSleepMs = Math.max(10L, settings.projectorInterval().toMillis());
        long maxSleepMs = Math.max(baseSleepMs, MAX_IDLE_SLEEP_MS);
        long idleSleepMs = baseSleepMs;
        try {
            while (running) {
                try {
                    List<DirtyClaim> claims = projector.claimBatch();
                    if (!claims.isEmpty()) {
                        idleSleepMs = baseSleepMs;
                        processBatch(executor, claims);
                        continue;
                    }
                } catch (RuntimeException e) {
                    log.warn("Availability projector pass failed", e);
                }
                Thread.sleep(idleSleepMs);
                idleSleepMs = Math.min(maxSleepMs, idleSleepMs * 2);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            running = false;
            executor.shutdown();
        }
    }

    private void processBatch(ThreadPoolExecutor executor, List<DirtyClaim> claims) throws InterruptedException {
        long queuedAt = System.nanoTime();
        AtomicInteger next = new AtomicInteger();
        int workersInBatch = Math.min(settings.projectorParallelism(), claims.size());
        int commitBatchSize = Math.min(settings.projectorCommitBatchSize(), Math.ceilDiv(claims.size(), workersInBatch));
        Callable<Void> drain = () -> {
            int index;
            while (!Thread.currentThread().isInterrupted() && (index = next.getAndAdd(commitBatchSize)) < claims.size()) {
                projector.recomputeBatch(claims.subList(index, Math.min(index + commitBatchSize, claims.size())), queuedAt);
            }
            return null;
        };
        List<Callable<Void>> tasks = Collections.nCopies(workersInBatch, drain);
        for (var task : executor.invokeAll(tasks)) {
            try {
                task.get();
            } catch (ExecutionException e) {
                log.error("Unexpected availability projector worker failure", e.getCause());
            }
        }
    }

    @Override
    public synchronized void stop() {
        running = false;
        if (coordinator == null) {
            return;
        }
        try {
            coordinator.join(SHUTDOWN_WAIT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (coordinator.isAlive()) {
                coordinator.interrupt();
                workers.shutdownNow();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
