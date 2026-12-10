package com.ecommerce.pdp.compose;

import com.ecommerce.pdp.client.InventoryPayload;
import com.ecommerce.pdp.client.ProductPayload;
import com.ecommerce.pdp.client.ReviewPayload;
import com.ecommerce.pdp.config.PdpProjectionProperties;
import com.ecommerce.pdp.resilience.CallResult;
import com.ecommerce.pdp.resilience.Deadline;
import com.ecommerce.pdp.resilience.Outcome;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.ReactiveSubscription;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Reactive, BlockHound-safe L1 Caffeine + L2 Redis Read Model for PDP composition.
 *
 * <p>Eliminates synchronous 3-service fan-out on every page view by serving hot Catalog,
 * Inventory availability and Review summary from memory/Redis while keeping freshness through
 * Kafka/Debezium event projection and Redis Pub/Sub invalidation. Any Redis error degrades
 * transparently to live downstream HTTP calls with singleflight coalescing.
 */
@Component
public class PdpReadModelStore {

    private static final Logger log = LoggerFactory.getLogger(PdpReadModelStore.class);

    private static final String CATALOG_PREFIX = "pdp:v1:catalog:";
    private static final String INV_PREFIX = "pdp:v1:inv:";
    private static final String REV_PREFIX = "pdp:v1:rev:";
    private static final String PRODUCT_INVALIDATION_CHANNEL = "product:v1:invalidate";

    private final PdpProjectionProperties props;
    private final ReactiveStringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meters;

    private final Cache<String, InventoryPayload.Item> invL1;
    private final Cache<String, ReviewPayload> revL1;
    private final ConcurrentHashMap<List<String>, CompletableFuture<CallResult<InventoryPayload>>> invInFlight =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<CallResult<ReviewPayload>>> revInFlight =
            new ConcurrentHashMap<>();

    private volatile Runnable catalogEvictAllHook = () -> {};
    private volatile java.util.function.Consumer<String> catalogEvictSlugHook = s -> {};
    private Disposable pubSubSubscription;

    public PdpReadModelStore(
            PdpProjectionProperties props,
            ObjectProvider<ReactiveStringRedisTemplate> redisProvider,
            ObjectMapper objectMapper,
            MeterRegistry meters) {
        this.props = props;
        this.redis = props.enabled() ? redisProvider.getIfAvailable() : null;
        this.objectMapper = objectMapper;
        this.meters = meters;
        this.invL1 = Caffeine.newBuilder()
                .expireAfterWrite(props.inventoryL1Ttl())
                .maximumSize(16_384)
                .build();
        this.revL1 = Caffeine.newBuilder()
                .expireAfterWrite(props.reviewL1Ttl())
                .maximumSize(16_384)
                .build();
    }

    public boolean isEnabled() {
        return props.enabled();
    }

    void registerCatalogEvictionHooks(Runnable evictAll, java.util.function.Consumer<String> evictSlug) {
        this.catalogEvictAllHook = evictAll;
        this.catalogEvictSlugHook = evictSlug;
    }

    @PostConstruct
    void subscribeProductInvalidations() {
        if (!props.enabled() || redis == null) {
            return;
        }
        try {
            this.pubSubSubscription = redis.listenTo(ChannelTopic.of(PRODUCT_INVALIDATION_CHANNEL))
                    .map(ReactiveSubscription.Message::getMessage)
                    .subscribe(
                            this::handleProductInvalidationMessage,
                            err -> log.warn("PDP Redis invalidation stream error (will rely on TTL/Kafka): {}", err.getMessage())
                    );
        } catch (Exception e) {
            log.warn("Could not subscribe PDP Redis invalidation channel: {}", e.getMessage());
        }
    }

    @PreDestroy
    void close() {
        if (pubSubSubscription != null) {
            pubSubSubscription.dispose();
        }
    }

    // ── Catalog L2 helpers (used by CatalogCache on L1 miss) ──────────────────

    public Mono<Optional<ProductPayload>> readCatalogL2(String slug) {
        if (!props.enabled() || redis == null) {
            return Mono.just(Optional.empty());
        }
        return redis.opsForValue().get(CATALOG_PREFIX + slug)
                .timeout(props.redisTimeout())
                .mapNotNull(raw -> {
                    try {
                        ProductPayload parsed = objectMapper.readValue(raw, ProductPayload.class);
                        count("catalog", "l2_hit");
                        return Optional.of(parsed);
                    } catch (Exception e) {
                        return Optional.<ProductPayload>empty();
                    }
                })
                .defaultIfEmpty(Optional.empty())
                .onErrorReturn(Optional.empty());
    }

    public void writeCatalogL2Async(String slug, ProductPayload payload) {
        if (!props.enabled() || redis == null || payload == null) {
            return;
        }
        try {
            String json = objectMapper.writeValueAsString(payload);
            redis.opsForValue().set(CATALOG_PREFIX + slug, json, props.catalogL2Ttl())
                    .timeout(props.redisTimeout())
                    .subscribe(ignored -> {}, err -> {});
        } catch (Exception ignored) {
        }
    }

    // ── Inventory Read Model (L1 -> L2 MGET -> Singleflight Live Fetch) ───────

    public Mono<CallResult<InventoryPayload>> lookupInventory(
            List<String> skuIds,
            Deadline deadline,
            Supplier<Mono<CallResult<InventoryPayload>>> liveFetch) {
        return lookupInventory(skuIds, deadline, Duration.ofMillis(300), Duration.ofMillis(50), liveFetch);
    }

    public Mono<CallResult<InventoryPayload>> lookupInventory(
            List<String> skuIds,
            Deadline deadline,
            Duration sectionTimeout,
            Duration composeReserve,
            Supplier<Mono<CallResult<InventoryPayload>>> liveFetch) {
        if (!props.enabled() || skuIds.isEmpty()) {
            return liveFetch.get();
        }
        List<InventoryPayload.Item> l1Items = new ArrayList<>(skuIds.size());
        boolean allL1Hit = true;
        for (String skuId : skuIds) {
            InventoryPayload.Item item = invL1.getIfPresent(skuId);
            if (item == null) {
                allL1Hit = false;
                break;
            }
            l1Items.add(item);
        }
        if (allL1Hit) {
            count("inventory", "l1_hit");
            return Mono.just(CallResult.success(new InventoryPayload(l1Items)));
        }

        Mono<Optional<InventoryPayload>> l2Lookup = readInventoryL2(skuIds);
        return l2Lookup.flatMap(opt -> {
            if (opt.isPresent()) {
                count("inventory", "l2_hit");
                for (InventoryPayload.Item item : opt.get().items()) {
                    invL1.put(item.skuId(), item);
                }
                return Mono.just(CallResult.success(opt.get()));
            }
            return coalesceInventory(List.copyOf(skuIds), deadline, sectionTimeout, composeReserve, liveFetch);
        });
    }

    private Mono<Optional<InventoryPayload>> readInventoryL2(List<String> skuIds) {
        if (redis == null) {
            return Mono.just(Optional.empty());
        }
        List<String> keys = skuIds.stream().map(id -> INV_PREFIX + id).toList();
        return redis.opsForValue().multiGet(keys)
                .timeout(props.redisTimeout())
                .map(values -> {
                    if (values == null || values.size() != skuIds.size()) {
                        return Optional.<InventoryPayload>empty();
                    }
                    List<InventoryPayload.Item> items = new ArrayList<>(skuIds.size());
                    for (String raw : values) {
                        if (raw == null || raw.isEmpty()) {
                            return Optional.<InventoryPayload>empty();
                        }
                        try {
                            items.add(objectMapper.readValue(raw, InventoryPayload.Item.class));
                        } catch (Exception e) {
                            return Optional.<InventoryPayload>empty();
                        }
                    }
                    return Optional.of(new InventoryPayload(items));
                })
                .defaultIfEmpty(Optional.empty())
                .onErrorReturn(Optional.empty());
    }

    private Mono<CallResult<InventoryPayload>> coalesceInventory(
            List<String> key,
            Deadline deadline,
            Duration sectionTimeout,
            Duration composeReserve,
            Supplier<Mono<CallResult<InventoryPayload>>> liveFetch) {
        return Mono.deferContextual(ctxView -> {
            Duration remainingForSection = deadline.remaining().minus(composeReserve);
            if (remainingForSection.isNegative() || remainingForSection.isZero()) {
                return Mono.just(CallResult.failure(Outcome.BUDGET_SKIPPED));
            }
            Duration wait = sectionTimeout.compareTo(remainingForSection) < 0 ? sectionTimeout : remainingForSection;
            boolean[] leader = {false};
            CompletableFuture<CallResult<InventoryPayload>> shared = invInFlight.computeIfAbsent(key, k -> {
                leader[0] = true;
                return new CompletableFuture<>();
            });
            if (leader[0]) {
                count("inventory", "miss");
                Duration leaderCap = sectionTimeout.plusMillis(200);
                try {
                    liveFetch.get()
                            .timeout(leaderCap)
                            .contextWrite(c -> c.putAll(ctxView))
                            .doFinally(sig -> {
                                invInFlight.remove(key, shared);
                                if (!shared.isDone()) {
                                    shared.complete(CallResult.failure(Outcome.TIMEOUT));
                                }
                            })
                            .subscribe(result -> {
                                try {
                                    if (result != null && result.isSuccess() && result.value() != null
                                            && result.value().items() != null) {
                                        writeInventoryCaches(result.value());
                                    }
                                } catch (Throwable ignored) {
                                } finally {
                                    invInFlight.remove(key, shared);
                                    shared.complete(result != null ? result : CallResult.failure(Outcome.CONNECT_ERROR));
                                }
                            }, err -> {
                                invInFlight.remove(key, shared);
                                shared.complete(CallResult.failure(
                                        err instanceof TimeoutException ? Outcome.TIMEOUT : Outcome.CONNECT_ERROR));
                            });
                } catch (Throwable t) {
                    invInFlight.remove(key, shared);
                    shared.complete(CallResult.failure(Outcome.CONNECT_ERROR));
                }
            } else {
                count("inventory", "coalesced");
            }
            return Mono.fromFuture(shared, true)
                    .timeout(wait)
                    .onErrorResume(TimeoutException.class, e -> Mono.just(CallResult.failure(Outcome.TIMEOUT)));
        });
    }

    private void writeInventoryCaches(InventoryPayload payload) {
        Map<String, String> batch = redis != null ? new HashMap<>(payload.items().size() * 2) : null;
        for (InventoryPayload.Item item : payload.items()) {
            if ("UNKNOWN".equals(item.status())) {
                continue;
            }
            invL1.put(item.skuId(), item);
            if (batch != null) {
                try {
                    batch.put(INV_PREFIX + item.skuId(), objectMapper.writeValueAsString(item));
                } catch (Exception ignored) {
                }
            }
        }
        if (batch != null && !batch.isEmpty()) {
            try {
                for (Map.Entry<String, String> entry : batch.entrySet()) {
                    redis.opsForValue().set(entry.getKey(), entry.getValue(), props.inventoryL2Ttl())
                            .timeout(props.redisTimeout())
                            .subscribe(ignored -> {}, err -> {});
                }
            } catch (Throwable ignored) {
            }
        }
    }

    // ── Review Read Model (L1 -> L2 GET -> Singleflight Live Fetch) ───────────

    public Mono<CallResult<ReviewPayload>> lookupReview(
            String productId,
            Deadline deadline,
            Supplier<Mono<CallResult<ReviewPayload>>> liveFetch) {
        return lookupReview(productId, deadline, Duration.ofMillis(300), Duration.ofMillis(50), liveFetch);
    }

    public Mono<CallResult<ReviewPayload>> lookupReview(
            String productId,
            Deadline deadline,
            Duration sectionTimeout,
            Duration composeReserve,
            Supplier<Mono<CallResult<ReviewPayload>>> liveFetch) {
        if (!props.enabled() || productId == null) {
            return liveFetch.get();
        }
        ReviewPayload l1 = revL1.getIfPresent(productId);
        if (l1 != null) {
            count("review", "l1_hit");
            return Mono.just(CallResult.success(l1));
        }
        return readReviewL2(productId).flatMap(opt -> {
            if (opt.isPresent()) {
                count("review", "l2_hit");
                revL1.put(productId, opt.get());
                return Mono.just(CallResult.success(opt.get()));
            }
            return coalesceReview(productId, deadline, sectionTimeout, composeReserve, liveFetch);
        });
    }

    private Mono<Optional<ReviewPayload>> readReviewL2(String productId) {
        if (redis == null) {
            return Mono.just(Optional.empty());
        }
        return redis.opsForValue().get(REV_PREFIX + productId)
                .timeout(props.redisTimeout())
                .mapNotNull(raw -> {
                    try {
                        return Optional.of(objectMapper.readValue(raw, ReviewPayload.class));
                    } catch (Exception e) {
                        return Optional.<ReviewPayload>empty();
                    }
                })
                .defaultIfEmpty(Optional.empty())
                .onErrorReturn(Optional.empty());
    }

    private Mono<CallResult<ReviewPayload>> coalesceReview(
            String productId,
            Deadline deadline,
            Duration sectionTimeout,
            Duration composeReserve,
            Supplier<Mono<CallResult<ReviewPayload>>> liveFetch) {
        return Mono.deferContextual(ctxView -> {
            Duration remainingForSection = deadline.remaining().minus(composeReserve);
            if (remainingForSection.isNegative() || remainingForSection.isZero()) {
                return Mono.just(CallResult.failure(Outcome.BUDGET_SKIPPED));
            }
            Duration wait = sectionTimeout.compareTo(remainingForSection) < 0 ? sectionTimeout : remainingForSection;
            boolean[] leader = {false};
            CompletableFuture<CallResult<ReviewPayload>> shared = revInFlight.computeIfAbsent(productId, k -> {
                leader[0] = true;
                return new CompletableFuture<>();
            });
            if (leader[0]) {
                count("review", "miss");
                Duration leaderCap = sectionTimeout.plusMillis(200);
                try {
                    liveFetch.get()
                            .timeout(leaderCap)
                            .contextWrite(c -> c.putAll(ctxView))
                            .doFinally(sig -> {
                                revInFlight.remove(productId, shared);
                                if (!shared.isDone()) {
                                    shared.complete(CallResult.failure(Outcome.TIMEOUT));
                                }
                            })
                            .subscribe(result -> {
                                try {
                                    if (result != null && result.isSuccess() && result.value() != null) {
                                        revL1.put(productId, result.value());
                                        writeReviewL2Async(productId, result.value());
                                    }
                                } catch (Throwable ignored) {
                                } finally {
                                    revInFlight.remove(productId, shared);
                                    shared.complete(result != null ? result : CallResult.failure(Outcome.CONNECT_ERROR));
                                }
                            }, err -> {
                                revInFlight.remove(productId, shared);
                                shared.complete(CallResult.failure(
                                        err instanceof TimeoutException ? Outcome.TIMEOUT : Outcome.CONNECT_ERROR));
                            });
                } catch (Throwable t) {
                    revInFlight.remove(productId, shared);
                    shared.complete(CallResult.failure(Outcome.CONNECT_ERROR));
                }
            } else {
                count("review", "coalesced");
            }
            return Mono.fromFuture(shared, true)
                    .timeout(wait)
                    .onErrorResume(TimeoutException.class, e -> Mono.just(CallResult.failure(Outcome.TIMEOUT)));
        });
    }

    private void writeReviewL2Async(String productId, ReviewPayload payload) {
        if (redis == null) {
            return;
        }
        try {
            String json = objectMapper.writeValueAsString(payload);
            redis.opsForValue().set(REV_PREFIX + productId, json, props.reviewL2Ttl())
                    .timeout(props.redisTimeout())
                    .subscribe(ignored -> {}, err -> {});
        } catch (Exception ignored) {
        }
    }

    // ── Event-Driven Projection & Invalidation API ────────────────────────────

    /** Directly projects a Kafka {@code sku-availability-changed} event into L1 + Redis L2. */
    public void applyInventoryEvent(String skuId, boolean inStock, Long revision, OffsetDateTime observedAt) {
        if (skuId == null || skuId.isBlank()) {
            return;
        }
        InventoryPayload.Item existing = invL1.getIfPresent(skuId);
        if (existing != null && existing.availabilityRevision() != null && revision != null
                && revision < existing.availabilityRevision()) {
            return;
        }
        InventoryPayload.Item projected = new InventoryPayload.Item(
                skuId, inStock ? "IN_STOCK" : "OUT_OF_STOCK", revision, observedAt);
        invL1.put(skuId, projected);
        if (redis != null) {
            try {
                redis.opsForValue().set(INV_PREFIX + skuId, objectMapper.writeValueAsString(projected), props.inventoryL2Ttl())
                        .timeout(props.redisTimeout())
                        .subscribe(ignored -> {}, err -> {});
            } catch (Exception ignored) {
            }
        }
        count("inventory", "event_projected");
    }

    public void evictReview(String productId) {
        if (productId == null || productId.isBlank()) {
            return;
        }
        revL1.invalidate(productId);
        if (redis != null) {
            redis.delete(REV_PREFIX + productId).timeout(props.redisTimeout()).subscribe(ignored -> {}, err -> {});
        }
        count("review", "event_evicted");
    }

    public void evictCatalogSlug(String slug) {
        if (slug == null || slug.isBlank()) {
            evictAllCatalog();
            return;
        }
        catalogEvictSlugHook.accept(slug);
        if (redis != null) {
            redis.delete(CATALOG_PREFIX + slug).timeout(props.redisTimeout()).subscribe(ignored -> {}, err -> {});
        }
        count("catalog", "event_evicted");
    }

    public void evictAllCatalog() {
        catalogEvictAllHook.run();
        count("catalog", "event_evicted_all");
    }

    private void handleProductInvalidationMessage(String msg) {
        if (msg == null || msg.isBlank()) {
            return;
        }
        if ("ALL".equals(msg) || "BUYERS".equals(msg)) {
            evictAllCatalog();
        } else if (msg.startsWith("SLUG:")) {
            evictCatalogSlug(msg.substring(5));
        }
    }

    private void count(String section, String result) {
        meters.counter("pdp.read_model.requests", "section", section, "result", result).increment();
    }
}
