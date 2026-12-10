package com.ecommerce.inventory.service;

import com.ecommerce.inventory.common.ApiException;
import com.ecommerce.inventory.common.ErrorCode;
import com.ecommerce.inventory.common.RequestCorrelation;
import com.ecommerce.inventory.config.InventoryProperties;
import com.ecommerce.inventory.store.AvailabilityStore;
import com.ecommerce.inventory.web.dto.ReadDtos;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Product Detail BFF batch read (ADR-017, ADR-025). Read-only: it never writes state, never
 * depends on Search readiness and exposes no quantity, warehouse or reservation. A known
 * state is returned while the SKU's oldest pending work is at most 30 seconds old.
 *
 * <p>Uses a short-TTL (5s) micro-cache (actively evicted when AvailabilityProjector commits
 * state changes) and in-flight singleflight coalescing keyed by the canonical SKU list to
 * eliminate thundering-herd DB scans on hot product detail bursts.
 */
@Service
public class AvailabilityReadService {

    private static final long MICRO_CACHE_TTL_NANOS = Duration.ofSeconds(5).toNanos();
    private static final int MAX_CACHE_ENTRIES = 4096;

    private final AvailabilityStore store;
    private final Clock clock;
    private final Duration budget;
    private final MeterRegistry meters;

    private record CachedBatch(ReadDtos.BatchSkuAvailabilityResponse response, long expiresAtNanos) {
    }

    private final ConcurrentHashMap<List<String>, CachedBatch> microCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<List<String>, CompletableFuture<ReadDtos.BatchSkuAvailabilityResponse>> inFlight =
            new ConcurrentHashMap<>();

    public AvailabilityReadService(AvailabilityStore store, Clock clock, InventoryProperties properties,
                                   MeterRegistry meters) {
        this.store = store;
        this.clock = clock;
        this.budget = properties.availability().freshnessBudget();
        this.meters = meters;
    }

    public ReadDtos.BatchSkuAvailabilityResponse read(List<String> skuIds) {
        List<String> key = List.copyOf(skuIds);
        long nowNanos = System.nanoTime();
        CachedBatch cached = microCache.get(key);
        if (cached != null && nowNanos < cached.expiresAtNanos()) {
            return cached.response();
        }
        CompletableFuture<ReadDtos.BatchSkuAvailabilityResponse> mine = new CompletableFuture<>();
        CompletableFuture<ReadDtos.BatchSkuAvailabilityResponse> existing = inFlight.putIfAbsent(key, mine);
        if (existing != null) {
            try {
                return existing.join();
            } catch (CompletionException e) {
                if (e.getCause() instanceof RuntimeException re) {
                    throw re;
                }
                throw e;
            }
        }
        try {
            ReadDtos.BatchSkuAvailabilityResponse fresh = readFromStore(skuIds);
            if (microCache.size() >= MAX_CACHE_ENTRIES) {
                microCache.clear();
            }
            microCache.put(key, new CachedBatch(fresh, System.nanoTime() + MICRO_CACHE_TTL_NANOS));
            mine.complete(fresh);
            return fresh;
        } catch (Throwable t) {
            mine.completeExceptionally(t);
            throw t;
        } finally {
            inFlight.remove(key, mine);
        }
    }

    public void evictSkus(Collection<String> skuIds) {
        if (skuIds == null || skuIds.isEmpty() || microCache.isEmpty()) {
            return;
        }
        Set<String> target = skuIds instanceof Set<String> s ? s : new HashSet<>(skuIds);
        microCache.keySet().removeIf(keys -> {
            for (String sku : keys) {
                if (target.contains(sku)) {
                    return true;
                }
            }
            return false;
        });
    }

    private ReadDtos.BatchSkuAvailabilityResponse readFromStore(List<String> skuIds) {
        RequestCorrelation correlation = RequestCorrelation.current();
        if (correlation != null && correlation.deadlineExceeded()) {
            throw new ApiException(ErrorCode.INVENTORY_AVAILABILITY_UNAVAILABLE,
                    "Caller deadline exceeded before reading availability", List.of(), 1);
        }
        List<AvailabilityStore.ReadRow> rows;
        try {
            rows = store.readAvailability(skuIds);
        } catch (DataAccessException e) {
            throw new ApiException(ErrorCode.INVENTORY_AVAILABILITY_UNAVAILABLE,
                    "The availability read model is unavailable", List.of(), 5);
        }
        Instant staleBefore = Instant.now(clock).minus(budget);
        List<ReadDtos.SkuAvailabilityResult> items = rows.stream().map(row -> {
            boolean missing = row.inStock() == null;
            boolean stale = row.oldestPendingAt() != null && row.oldestPendingAt().isBefore(staleBefore);
            if (missing || stale) {
                meters.counter("inventory_availability_reads_total", "status", "UNKNOWN").increment();
                return new ReadDtos.SkuAvailabilityResult(row.skuId(), "UNKNOWN", null, null);
            }
            String status = row.inStock() ? "IN_STOCK" : "OUT_OF_STOCK";
            meters.counter("inventory_availability_reads_total", "status", status).increment();
            return new ReadDtos.SkuAvailabilityResult(row.skuId(), status, row.revision(), row.evaluatedAt());
        }).toList();
        return new ReadDtos.BatchSkuAvailabilityResponse(items);
    }
}
