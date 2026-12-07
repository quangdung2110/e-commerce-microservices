package com.ecommerce.inventory.worker;

import com.ecommerce.inventory.common.Ids;
import com.ecommerce.inventory.config.InventoryProperties;
import com.ecommerce.inventory.config.PoolContext;
import com.ecommerce.inventory.service.AvailabilityProjection;
import com.ecommerce.inventory.service.EventFactory;
import com.ecommerce.inventory.store.AvailabilityStore;
import com.ecommerce.inventory.store.AvailabilityStore.BatchEvaluationItem;
import com.ecommerce.inventory.store.AvailabilityStore.PublicationTask;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Publishes the current availability snapshot for each readiness registration task, even
 * without a subsequent stock mutation. Uses set-based SQL batching with strict SKU lock
 * ordering and per-task fallback on stale leases or lock contention.
 */
@Component
public class ReadinessPublisher {

    private static final Logger log = LoggerFactory.getLogger(ReadinessPublisher.class);

    private final AvailabilityStore store;
    private final AvailabilityProjection projection;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final InventoryProperties.Workers settings;
    private final ExecutorService extraWorkers;
    private final Timer claimDuration;
    private final Timer beforeClaim;
    private final Timer afterClaim;
    private final Timer publicationDuration;
    private final Counter completed;
    private final Counter failed;
    private final Counter staleClaims;
    private final Counter batchFallbacks;
    private final AtomicInteger active = new AtomicInteger();

    public ReadinessPublisher(AvailabilityStore store, AvailabilityProjection projection,
                              TransactionTemplate transactions, Clock clock, InventoryProperties properties,
                              MeterRegistry meters) {
        this.store = store;
        this.projection = projection;
        this.transactions = transactions;
        this.clock = clock;
        this.settings = properties.workers();
        int helperCount = settings.readinessParallelism() - 1;
        extraWorkers = helperCount > 0
                ? Executors.newFixedThreadPool(helperCount,
                        Thread.ofPlatform().daemon().name("inventory-readiness-worker-", 1).factory())
                : null;
        claimDuration = timer(meters, "claim.duration");
        beforeClaim = timer(meters, "wait.before.claim");
        afterClaim = timer(meters, "wait.after.claim");
        publicationDuration = timer(meters, "publication.duration");
        completed = meters.counter("inventory.readiness.task.completed");
        failed = meters.counter("inventory.readiness.task.failed");
        staleClaims = meters.counter("inventory.readiness.claim.stale");
        batchFallbacks = meters.counter("inventory.readiness.batch.fallbacks");
        meters.gauge("inventory.readiness.active", active);
    }

    /** @return number of tasks completed */
    public synchronized int runOnce() {
        List<PublicationTask> tasks = claimDuration.record(() -> PoolContext.useWorker(() ->
                transactions.execute(status -> {
                    if (settings.asyncCommit()) {
                        store.enableLocalAsyncCommit();
                    }
                    Instant now = now();
                    return store.claimPublicationTasks(settings.readinessBatchSize(), now, now.plus(settings.claimTtl()));
                })));
        if (tasks == null || tasks.isEmpty()) {
            return 0;
        }
        long readyAt = System.nanoTime();
        Instant committedAt = clock.instant();
        for (PublicationTask task : tasks) {
            Duration age = Duration.between(task.createdAt(), committedAt);
            beforeClaim.record(age.isNegative() ? Duration.ZERO : age);
        }

        int workersInBatch = Math.min(settings.readinessParallelism(), tasks.size());
        int commitBatchSize = Math.min(settings.readinessCommitBatchSize(),
                Math.ceilDiv(tasks.size(), workersInBatch));
        List<List<PublicationTask>> chunks = partitionDistinctSkuChunks(tasks, commitBatchSize);
        AtomicInteger nextChunk = new AtomicInteger();

        if (extraWorkers == null || workersInBatch < 2 || chunks.size() < 2) {
            return drainChunks(chunks, nextChunk, readyAt);
        }
        int helpers = Math.min(workersInBatch - 1, chunks.size() - 1);
        List<CompletableFuture<Integer>> futures = new ArrayList<>(helpers);
        for (int i = 0; i < helpers; i++) {
            futures.add(CompletableFuture.supplyAsync(() -> drainChunks(chunks, nextChunk, readyAt), extraWorkers));
        }
        int done = drainChunks(chunks, nextChunk, readyAt);
        for (CompletableFuture<Integer> future : futures) {
            done += future.join();
        }
        return done;
    }

    /** Splits tasks into chunks of at most {@code maxSize} where every SKU is distinct inside a chunk. */
    static List<List<PublicationTask>> partitionDistinctSkuChunks(List<PublicationTask> tasks, int maxSize) {
        List<List<PublicationTask>> chunks = new ArrayList<>();
        List<PublicationTask> current = new ArrayList<>(Math.min(maxSize, tasks.size()));
        Set<String> seenSkus = new HashSet<>();
        for (PublicationTask task : tasks) {
            if (current.size() >= maxSize || !seenSkus.add(task.skuId())) {
                chunks.add(current);
                current = new ArrayList<>(Math.min(maxSize, tasks.size()));
                seenSkus.clear();
                seenSkus.add(task.skuId());
            }
            current.add(task);
        }
        if (!current.isEmpty()) {
            chunks.add(current);
        }
        return chunks;
    }

    private int drainChunks(List<List<PublicationTask>> chunks, AtomicInteger nextChunk, long readyAt) {
        int done = 0;
        int idx;
        while (!Thread.currentThread().isInterrupted() && (idx = nextChunk.getAndIncrement()) < chunks.size()) {
            done += publishChunk(chunks.get(idx), readyAt);
        }
        return done;
    }

    int publishChunk(List<PublicationTask> chunk, long readyAt) {
        if (chunk.size() == 1) {
            return publish(chunk.getFirst(), readyAt) ? 1 : 0;
        }
        Instant checkNow = now();
        boolean allUnexpired = true;
        for (PublicationTask task : chunk) {
            if (!task.claimedUntil().isAfter(checkNow)) {
                allUnexpired = false;
                break;
            }
        }
        if (allUnexpired) {
            List<PublicationTask> sorted = chunk.stream()
                    .sorted(Comparator.comparing(PublicationTask::skuId)
                            .thenComparingLong(PublicationTask::catalogRevision))
                    .toList();
            if (commitChunk(sorted, readyAt)) {
                return sorted.size();
            }
            batchFallbacks.increment();
        }
        int done = 0;
        for (PublicationTask task : chunk) {
            if (publish(task, readyAt)) {
                done++;
            }
        }
        return done;
    }

    private boolean commitChunk(List<PublicationTask> sortedTasks, long readyAt) {
        long startedAt = System.nanoTime();
        List<String> sortedSkus = sortedTasks.stream().map(PublicationTask::skuId).toList();
        List<BatchEvaluationItem> items = new ArrayList<>(sortedTasks.size());
        for (PublicationTask task : sortedTasks) {
            String trace = "inv-readiness-" + Ids.newId();
            items.add(new BatchEvaluationItem(task.skuId(), Ids.uuid(), trace, trace));
        }
        active.incrementAndGet();
        try {
            boolean committed = Boolean.TRUE.equals(PoolContext.useWorker(() -> transactions.execute(status -> {
                if (settings.asyncCommit()) {
                    store.enableLocalAsyncCommit();
                }
                store.limitProjectorBatchLockWait();
                store.lockSkus(sortedSkus);
                Instant txNow = now();
                store.evaluateAndPublishBatch(items, true, EventFactory.STOCK_TOPIC,
                        EventFactory.SKU_AVAILABILITY_CHANGED, txNow);
                if (store.completePublicationTasksBatch(sortedTasks, txNow) != sortedTasks.size()) {
                    status.setRollbackOnly();
                    return false;
                }
                return true;
            })));
            if (committed) {
                long durNanos = System.nanoTime() - startedAt;
                long waitNanos = startedAt - readyAt;
                completed.increment(sortedTasks.size());
                for (int i = 0; i < sortedTasks.size(); i++) {
                    afterClaim.record(waitNanos, TimeUnit.NANOSECONDS);
                    publicationDuration.record(durNanos, TimeUnit.NANOSECONDS);
                }
            }
            return committed;
        } catch (RuntimeException e) {
            log.debug("Readiness batch commit failed, retrying tasks individually", e);
            return false;
        } finally {
            active.decrementAndGet();
        }
    }

    boolean publish(PublicationTask task, long readyAt) {
        if (!task.claimedUntil().isAfter(now())) {
            staleClaims.increment();
            return false;
        }
        long startedAt = System.nanoTime();
        afterClaim.record(startedAt - readyAt, TimeUnit.NANOSECONDS);
        active.incrementAndGet();
        try {
            boolean finished = Boolean.TRUE.equals(PoolContext.useWorker(() -> transactions.execute(status -> {
                if (settings.asyncCommit()) {
                    store.enableLocalAsyncCommit();
                }
                String trace = "inv-readiness-" + Ids.newId();
                // evaluate() publishes only while readiness is active; a revoked SKU completes silently.
                projection.evaluate(task.skuId(), true, trace, trace, now());
                if (!store.completePublicationTask(task, now())) {
                    status.setRollbackOnly();
                    return false;
                }
                return true;
            })));
            if (finished) {
                completed.increment();
            } else {
                staleClaims.increment();
            }
            return finished;
        } catch (RuntimeException e) {
            failed.increment();
            log.warn("readiness publication failed for sku {}", task.skuId(), e);
            return false;
        } finally {
            active.decrementAndGet();
            publicationDuration.record(System.nanoTime() - startedAt, TimeUnit.NANOSECONDS);
        }
    }

    private static Timer timer(MeterRegistry meters, String name) {
        return Timer.builder("inventory.readiness." + name)
                .publishPercentileHistogram().maximumExpectedValue(Duration.ofMinutes(5)).register(meters);
    }

    @PreDestroy
    void stop() {
        if (extraWorkers != null) {
            extraWorkers.shutdown();
        }
    }

    private Instant now() {
        return Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
    }
}
