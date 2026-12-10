package com.ecommerce.inventory.worker;

import com.ecommerce.inventory.common.Ids;
import com.ecommerce.inventory.config.InventoryProperties;
import com.ecommerce.inventory.config.PoolContext;
import com.ecommerce.inventory.service.AvailabilityProjection;
import com.ecommerce.inventory.service.AvailabilityReadService;
import com.ecommerce.inventory.service.EventFactory;
import com.ecommerce.inventory.store.AvailabilityStore;
import com.ecommerce.inventory.store.AvailabilityStore.BatchEvaluationItem;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Claims durable dirty SKUs and recomputes them outside any command transaction (ADR-016).
 * Leases make a crashed worker's claims reclaimable.
 */
@Component
public class AvailabilityProjector {

    private static final Logger log = LoggerFactory.getLogger(AvailabilityProjector.class);

    private final AvailabilityStore store;
    private final AvailabilityProjection projection;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final InventoryProperties.Workers settings;
    private final AvailabilityReadService readService;
    private final Timer claimDuration;
    private final Timer beforeClaimWait;
    private final Timer afterClaimWait;
    private final Timer recomputeDuration;
    private final Timer commitBatchDuration;
    private final Counter batchFallbacks;
    private final Counter staleClaims;
    private final AtomicInteger active = new AtomicInteger();
    private final AtomicInteger peakActive = new AtomicInteger();
    private final AtomicInteger largestBatch = new AtomicInteger();

    public AvailabilityProjector(AvailabilityStore store, AvailabilityProjection projection,
                                  TransactionTemplate transactions, Clock clock, InventoryProperties properties,
                                  MeterRegistry meters) {
        this(store, projection, transactions, clock, properties, meters, (AvailabilityReadService) null);
    }

    @Autowired
    public AvailabilityProjector(AvailabilityStore store, AvailabilityProjection projection,
                                  TransactionTemplate transactions, Clock clock, InventoryProperties properties,
                                  MeterRegistry meters, ObjectProvider<AvailabilityReadService> readServiceProvider) {
        this(store, projection, transactions, clock, properties, meters, readServiceProvider.getIfAvailable());
    }

    private AvailabilityProjector(AvailabilityStore store, AvailabilityProjection projection,
                                  TransactionTemplate transactions, Clock clock, InventoryProperties properties,
                                  MeterRegistry meters, AvailabilityReadService readService) {
        this.store = store;
        this.projection = projection;
        this.transactions = transactions;
        this.clock = clock;
        this.settings = properties.workers();
        this.readService = readService;
        claimDuration = meters.timer("inventory.projector.claim.duration");
        beforeClaimWait = waitTimer(meters, "before.claim");
        afterClaimWait = waitTimer(meters, "after.claim");
        recomputeDuration = meters.timer("inventory.projector.recompute.duration");
        commitBatchDuration = meters.timer("inventory.projector.commit.batch.duration");
        batchFallbacks = meters.counter("inventory.projector.commit.batch.fallbacks");
        staleClaims = meters.counter("inventory.projector.stale.claims");
        meters.gauge("inventory.projector.active", active);
        meters.gauge("inventory.projector.active.peak", peakActive);
        meters.gauge("inventory.projector.claim.size.peak", largestBatch);
    }

    /** Drives one batch synchronously when the background runner is disabled. */
    public int runOnce() {
        List<AvailabilityStore.DirtyClaim> claims = claimBatch();
        long queuedAt = System.nanoTime();
        int done = 0;
        int batchSize = settings.projectorCommitBatchSize();
        for (int start = 0; start < claims.size(); start += batchSize) {
            done += recomputeBatch(claims.subList(start, Math.min(start + batchSize, claims.size())), queuedAt);
        }
        return done;
    }

    List<AvailabilityStore.DirtyClaim> claimBatch() {
        List<AvailabilityStore.DirtyClaim> claims = claimDuration.record(() -> PoolContext.useWorker(() ->
                transactions.execute(status -> {
                    if (settings.asyncCommit()) {
                        store.enableLocalAsyncCommit();
                    }
                    Instant startedAt = now();
                    return store.claimDirty(settings.projectorBatchSize(), startedAt, startedAt.plus(settings.claimTtl()));
                })));
        largestBatch.accumulateAndGet(claims.size(), Math::max);
        Instant committedAt = clock.instant();
        for (AvailabilityStore.DirtyClaim claim : claims) {
            Duration age = Duration.between(claim.firstMarkedAt(), committedAt);
            beforeClaimWait.record(age.isNegative() ? Duration.ZERO : age);
        }
        return claims;
    }

    boolean recompute(AvailabilityStore.DirtyClaim claim, long queuedAt) {
        long startedAt = System.nanoTime();
        afterClaimWait.record(startedAt - queuedAt, TimeUnit.NANOSECONDS);
        peakActive.accumulateAndGet(active.incrementAndGet(), Math::max);
        try {
            boolean finished = Boolean.TRUE.equals(PoolContext.useWorker(() -> transactions.execute(status -> {
                if (settings.asyncCommit()) {
                    store.enableLocalAsyncCommit();
                }
                evaluate(claim);
                boolean owned = store.finishDirty(claim);
                if (!owned) {
                    status.setRollbackOnly();
                }
                return owned;
            })));
            if (!finished) {
                staleClaims.increment();
            } else if (readService != null) {
                readService.evictSkus(List.of(claim.skuId()));
            }
            return finished;
        } catch (RuntimeException e) {
            // The lease expires and another pass retries; the mark keeps its age.
            log.warn("availability recompute failed for sku {}", claim.skuId(), e);
            return false;
        } finally {
            active.decrementAndGet();
            recomputeDuration.record(System.nanoTime() - startedAt, TimeUnit.NANOSECONDS);
        }
    }

    int recomputeBatch(List<AvailabilityStore.DirtyClaim> claims, long queuedAt) {
        if (claims.size() > 1) {
            List<AvailabilityStore.DirtyClaim> sorted = claims.stream()
                    .sorted(Comparator.comparing(AvailabilityStore.DirtyClaim::skuId)).toList();
            if (commitBatch(sorted, queuedAt)) {
                return claims.size();
            }
            batchFallbacks.increment();
        }
        int completed = 0;
        for (AvailabilityStore.DirtyClaim claim : claims) {
            if (recompute(claim, queuedAt)) {
                completed++;
            }
        }
        return completed;
    }

    private boolean commitBatch(List<AvailabilityStore.DirtyClaim> claims, long queuedAt) {
        long startedAt = System.nanoTime();
        List<String> sortedSkus = claims.stream().map(AvailabilityStore.DirtyClaim::skuId).toList();
        List<BatchEvaluationItem> items = claims.stream()
                .map(c -> new BatchEvaluationItem(c.skuId(), Ids.uuid(),
                        traceId(c.correlationId()), traceId(c.causationId())))
                .toList();
        peakActive.accumulateAndGet(active.incrementAndGet(), Math::max);
        try {
            boolean committed = Boolean.TRUE.equals(PoolContext.useWorker(() -> transactions.execute(status -> {
                if (settings.asyncCommit()) {
                    store.enableLocalAsyncCommit();
                }
                store.limitProjectorBatchLockWait();
                store.lockSkus(sortedSkus);
                store.evaluateAndPublishBatch(items, false, EventFactory.STOCK_TOPIC,
                        EventFactory.SKU_AVAILABILITY_CHANGED, now());
                // Take dirty-row locks after all evaluations, in ascending SKU order.
                if (store.finishDirtyBatch(claims) != claims.size()) {
                    status.setRollbackOnly();
                    return false;
                }
                return true;
            })));
            if (committed) {
                if (readService != null) {
                    readService.evictSkus(sortedSkus);
                }
                long completedAt = System.nanoTime();
                long waitNanos = startedAt - queuedAt;
                long durNanos = completedAt - startedAt;
                for (int i = 0; i < claims.size(); i++) {
                    afterClaimWait.record(waitNanos, TimeUnit.NANOSECONDS);
                    recomputeDuration.record(durNanos, TimeUnit.NANOSECONDS);
                }
            }
            return committed;
        } catch (RuntimeException e) {
            log.debug("Availability batch failed, retrying its leases individually", e);
            return false;
        } finally {
            active.decrementAndGet();
            commitBatchDuration.record(System.nanoTime() - startedAt, TimeUnit.NANOSECONDS);
        }
    }

    private void evaluate(AvailabilityStore.DirtyClaim claim) {
        projection.evaluate(claim.skuId(), false, traceId(claim.correlationId()),
                traceId(claim.causationId()), now());
    }

    private static Timer waitTimer(MeterRegistry meters, String stage) {
        return Timer.builder("inventory.projector.wait." + stage)
                .publishPercentileHistogram()
                .maximumExpectedValue(Duration.ofMinutes(2))
                .register(meters);
    }

    static String traceId(String value) {
        return value != null && value.length() >= 8 ? value : "inv-availability-" + Ids.newId();
    }

    private Instant now() {
        return Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
    }
}
