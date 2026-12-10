package com.platform.productservice.infrastructure.cache;

import com.ecommerce.contracts.product.v1.Sku;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.productservice.service.support.BuyerDetailAssembler;
import com.platform.productservice.service.support.CategoryTreeService;
import com.platform.productservice.service.support.VariantNameResolver;
import com.platform.productservice.web.dto.BuyerDtos;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Two-tier (L1 in-process + optional Redis L2 + Pub/Sub invalidation) read-through cache for
 * Product hot read paths:
 * <ul>
 *   <li>{@code GET /internal/v1/product-details/{slug}} (L1 30s &gt; BFF 10s, Redis L2 120s)</li>
 *   <li>gRPC {@code ProductService/GetSku} &amp; {@code GetBatchSkus} (L1 30s, Redis L2 120s)</li>
 * </ul>
 *
 * <p>Redis is strictly an acceleration layer: if disabled or transiently unavailable, reads fall back
 * cleanly to L1 + PostgreSQL without ever failing requests or readiness probes.
 */
@Component
public class ProductCacheStore {

    private static final Logger log = LoggerFactory.getLogger(ProductCacheStore.class);

    public static final String INVALIDATION_CHANNEL = "product:v1:invalidate";
    private static final String BUYER_KEY_PREFIX = "product:v1:buyer:";
    private static final String SKU_KEY_PREFIX = "product:v1:sku:";

    private static final long L1_TTL_NANOS = Duration.ofSeconds(30).toNanos();
    private static final Duration L2_TTL = Duration.ofSeconds(120);
    private static final int MAX_L1_BUYER_ENTRIES = 4096;
    private static final int MAX_L1_SKU_ENTRIES = 16384;

    public enum SkuEntryKind { ACTIVE, UNAVAILABLE, NOT_FOUND }

    public record SkuCacheEntry(SkuEntryKind kind, Sku proto) {
        public static SkuCacheEntry active(Sku proto) {
            return new SkuCacheEntry(SkuEntryKind.ACTIVE, proto);
        }
        public static SkuCacheEntry unavailable() {
            return new SkuCacheEntry(SkuEntryKind.UNAVAILABLE, null);
        }
        public static SkuCacheEntry notFound() {
            return new SkuCacheEntry(SkuEntryKind.NOT_FOUND, null);
        }
    }

    private record Timed<T>(T value, long expiresAtNanos) {
        boolean alive(long nowNanos) {
            return nowNanos < expiresAtNanos;
        }
    }

    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redis;
    private final RedisConnectionFactory connectionFactory;
    private final boolean redisEnabled;
    private final MeterRegistry meters;
    private final BuyerDetailAssembler buyerAssembler;
    private final CategoryTreeService categoryTree;
    private final VariantNameResolver variantNames;

    private final ConcurrentHashMap<String, Timed<BuyerDtos.BuyerProductDetail>> buyerL1 = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<BuyerDtos.BuyerProductDetail>> buyerInFlight = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<UUID, Timed<SkuCacheEntry>> skuL1 = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, CompletableFuture<SkuCacheEntry>> skuInFlight = new ConcurrentHashMap<>();

    private RedisMessageListenerContainer listenerContainer;

    public ProductCacheStore(
            ObjectMapper objectMapper,
            ObjectProvider<StringRedisTemplate> redisProvider,
            ObjectProvider<RedisConnectionFactory> connectionFactoryProvider,
            ObjectProvider<MeterRegistry> metersProvider,
            BuyerDetailAssembler buyerAssembler,
            CategoryTreeService categoryTree,
            VariantNameResolver variantNames,
            @Value("${product.cache.redis.enabled:false}") boolean redisEnabled) {
        this.objectMapper = objectMapper;
        this.redisEnabled = redisEnabled;
        this.redis = redisEnabled ? redisProvider.getIfAvailable() : null;
        this.connectionFactory = redisEnabled ? connectionFactoryProvider.getIfAvailable() : null;
        this.meters = metersProvider.getIfAvailable();
        this.buyerAssembler = buyerAssembler;
        this.categoryTree = categoryTree;
        this.variantNames = variantNames;
    }

    @PostConstruct
    void startInvalidationListener() {
        if (!redisEnabled || connectionFactory == null) {
            return;
        }
        try {
            RedisMessageListenerContainer container = new RedisMessageListenerContainer();
            container.setConnectionFactory(connectionFactory);
            container.addMessageListener(new MessageListener() {
                @Override
                public void onMessage(Message message, byte[] pattern) {
                    handleRemoteInvalidation(new String(message.getBody(), StandardCharsets.UTF_8));
                }
            }, new ChannelTopic(INVALIDATION_CHANNEL));
            container.afterPropertiesSet();
            container.start();
            this.listenerContainer = container;
            log.info("Product Redis L2 cache + Pub/Sub invalidation listener started");
        } catch (Exception e) {
            log.warn("Failed to start Product Redis invalidation listener; continuing with local L1 fallback", e);
        }
    }

    @PreDestroy
    void stopInvalidationListener() {
        if (listenerContainer != null) {
            try {
                listenerContainer.stop();
                listenerContainer.destroy();
            } catch (Exception ignored) {
            }
        }
    }

    // ── Buyer Detail (PDP) ────────────────────────────────────────────────────

    public BuyerDtos.BuyerProductDetail getOrLoadBuyerDetail(String slug, Supplier<BuyerDtos.BuyerProductDetail> loader) {
        long now = System.nanoTime();
        Timed<BuyerDtos.BuyerProductDetail> hit = buyerL1.get(slug);
        if (hit != null && hit.alive(now)) {
            count("buyer_detail", "l1_hit");
            return hit.value();
        }
        CompletableFuture<BuyerDtos.BuyerProductDetail> mine = new CompletableFuture<>();
        CompletableFuture<BuyerDtos.BuyerProductDetail> existing = buyerInFlight.putIfAbsent(slug, mine);
        if (existing != null) {
            count("buyer_detail", "coalesced");
            return joinUnchecked(existing);
        }
        try {
            BuyerDtos.BuyerProductDetail fromL2 = readBuyerL2(slug);
            if (fromL2 != null) {
                count("buyer_detail", "l2_hit");
                putBuyerL1(slug, fromL2);
                mine.complete(fromL2);
                return fromL2;
            }
            count("buyer_detail", "db_miss");
            BuyerDtos.BuyerProductDetail loaded = loader.get();
            if (loaded != null) {
                putBuyerL1(slug, loaded);
                writeBuyerL2(slug, loaded);
            }
            mine.complete(loaded);
            return loaded;
        } catch (Throwable t) {
            mine.completeExceptionally(t);
            throw t;
        } finally {
            buyerInFlight.remove(slug, mine);
        }
    }

    // ── gRPC SKU Point & Batch Read ───────────────────────────────────────────

    public SkuCacheEntry getOrLoadSku(UUID skuId, Supplier<SkuCacheEntry> loader) {
        long now = System.nanoTime();
        Timed<SkuCacheEntry> hit = skuL1.get(skuId);
        if (hit != null && hit.alive(now)) {
            count("grpc_sku", "l1_hit");
            return hit.value();
        }
        CompletableFuture<SkuCacheEntry> mine = new CompletableFuture<>();
        CompletableFuture<SkuCacheEntry> existing = skuInFlight.putIfAbsent(skuId, mine);
        if (existing != null) {
            count("grpc_sku", "coalesced");
            return joinUnchecked(existing);
        }
        try {
            SkuCacheEntry fromL2 = readSkuL2(skuId);
            if (fromL2 != null) {
                count("grpc_sku", "l2_hit");
                putSkuL1(skuId, fromL2);
                mine.complete(fromL2);
                return fromL2;
            }
            count("grpc_sku", "db_miss");
            SkuCacheEntry loaded = loader.get();
            if (loaded != null && loaded.kind() != SkuEntryKind.NOT_FOUND) {
                putSkuL1(skuId, loaded);
                writeSkuL2(skuId, loaded);
            }
            mine.complete(loaded);
            return loaded;
        } catch (Throwable t) {
            mine.completeExceptionally(t);
            throw t;
        } finally {
            skuInFlight.remove(skuId, mine);
        }
    }

    public Map<UUID, SkuCacheEntry> getBatchCachedSkus(Collection<UUID> skuIds) {
        Map<UUID, SkuCacheEntry> resolved = new HashMap<>(skuIds.size() * 2);
        long now = System.nanoTime();
        List<UUID> l1Misses = new java.util.ArrayList<>();
        for (UUID id : skuIds) {
            Timed<SkuCacheEntry> hit = skuL1.get(id);
            if (hit != null && hit.alive(now)) {
                resolved.put(id, hit.value());
                count("grpc_batch_sku", "l1_hit");
            } else {
                l1Misses.add(id);
            }
        }
        if (!l1Misses.isEmpty() && redis != null) {
            try {
                List<String> keys = l1Misses.stream().map(id -> SKU_KEY_PREFIX + id).toList();
                List<String> rawValues = redis.opsForValue().multiGet(keys);
                if (rawValues != null) {
                    for (int i = 0; i < l1Misses.size() && i < rawValues.size(); i++) {
                        SkuCacheEntry decoded = decodeSku(rawValues.get(i));
                        if (decoded != null) {
                            UUID id = l1Misses.get(i);
                            resolved.put(id, decoded);
                            putSkuL1(id, decoded);
                            count("grpc_batch_sku", "l2_hit");
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("Redis L2 batch SKU read failed; falling back to PostgreSQL: {}", e.getMessage());
            }
        }
        return resolved;
    }

    public void putBatchSkus(Map<UUID, SkuCacheEntry> entries) {
        if (entries.isEmpty()) {
            return;
        }
        Map<String, String> l2Batch = redis != null ? new HashMap<>(entries.size() * 2) : null;
        for (Map.Entry<UUID, SkuCacheEntry> e : entries.entrySet()) {
            if (e.getValue() == null || e.getValue().kind() == SkuEntryKind.NOT_FOUND) {
                continue;
            }
            putSkuL1(e.getKey(), e.getValue());
            if (l2Batch != null) {
                String encoded = encodeSku(e.getValue());
                if (encoded != null) {
                    l2Batch.put(SKU_KEY_PREFIX + e.getKey(), encoded);
                }
            }
        }
        if (l2Batch != null && !l2Batch.isEmpty()) {
            try {
                for (Map.Entry<String, String> entry : l2Batch.entrySet()) {
                    redis.opsForValue().set(entry.getKey(), entry.getValue(), L2_TTL);
                }
            } catch (Exception e) {
                log.debug("Redis L2 batch SKU write failed: {}", e.getMessage());
            }
        }
    }

    // ── Eviction & Cross-Replica Coherency ────────────────────────────────────

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onCatalogMutated(CatalogMutatedEvent event) {
        if (event == null || event.flushAll()) {
            evictAllLocal();
            publishInvalidation("ALL");
            return;
        }
        if (event.slug() != null && !event.slug().isBlank()) {
            buyerL1.remove(event.slug());
            deleteRedisKey(BUYER_KEY_PREFIX + event.slug());
            publishInvalidation("SLUG:" + event.slug());
        } else {
            // Slug not known (e.g. SKU/product delete): clear local buyer map safely.
            buyerL1.clear();
            publishInvalidation("BUYERS");
        }
        if (event.skuIds() != null && !event.skuIds().isEmpty()) {
            for (UUID skuId : event.skuIds()) {
                skuL1.remove(skuId);
                deleteRedisKey(SKU_KEY_PREFIX + skuId);
                publishInvalidation("SKU:" + skuId);
            }
        }
    }

    public void evictAllLocal() {
        buyerL1.clear();
        skuL1.clear();
        buyerAssembler.evictCache();
        categoryTree.evictCache();
        variantNames.evictCache();
    }

    private void handleRemoteInvalidation(String msg) {
        if (msg == null || msg.isBlank()) {
            return;
        }
        if ("ALL".equals(msg)) {
            evictAllLocal();
        } else if ("BUYERS".equals(msg)) {
            buyerL1.clear();
        } else if (msg.startsWith("SLUG:")) {
            buyerL1.remove(msg.substring(5));
        } else if (msg.startsWith("SKU:")) {
            try {
                skuL1.remove(UUID.fromString(msg.substring(4)));
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    private void publishInvalidation(String payload) {
        if (redis == null) {
            return;
        }
        try {
            redis.convertAndSend(INVALIDATION_CHANNEL, payload);
        } catch (Exception e) {
            log.debug("Redis invalidation publish failed: {}", e.getMessage());
        }
    }

    private void deleteRedisKey(String key) {
        if (redis == null) {
            return;
        }
        try {
            redis.delete(key);
        } catch (Exception e) {
            log.debug("Redis key delete failed for {}: {}", key, e.getMessage());
        }
    }

    // ── Internal Serialization Helpers ────────────────────────────────────────

    private void putBuyerL1(String slug, BuyerDtos.BuyerProductDetail value) {
        if (buyerL1.size() >= MAX_L1_BUYER_ENTRIES) {
            buyerL1.clear();
        }
        buyerL1.put(slug, new Timed<>(value, System.nanoTime() + L1_TTL_NANOS));
    }

    private void putSkuL1(UUID skuId, SkuCacheEntry value) {
        if (skuL1.size() >= MAX_L1_SKU_ENTRIES) {
            skuL1.clear();
        }
        skuL1.put(skuId, new Timed<>(value, System.nanoTime() + L1_TTL_NANOS));
    }

    private BuyerDtos.BuyerProductDetail readBuyerL2(String slug) {
        if (redis == null) {
            return null;
        }
        try {
            String raw = redis.opsForValue().get(BUYER_KEY_PREFIX + slug);
            if (raw == null) {
                return null;
            }
            return objectMapper.readValue(raw, BuyerDtos.BuyerProductDetail.class);
        } catch (Exception e) {
            log.debug("Redis L2 buyer read failed for {}: {}", slug, e.getMessage());
            return null;
        }
    }

    private void writeBuyerL2(String slug, BuyerDtos.BuyerProductDetail value) {
        if (redis == null) {
            return;
        }
        try {
            redis.opsForValue().set(BUYER_KEY_PREFIX + slug, objectMapper.writeValueAsString(value), L2_TTL);
        } catch (Exception e) {
            log.debug("Redis L2 buyer write failed for {}: {}", slug, e.getMessage());
        }
    }

    private SkuCacheEntry readSkuL2(UUID skuId) {
        if (redis == null) {
            return null;
        }
        try {
            return decodeSku(redis.opsForValue().get(SKU_KEY_PREFIX + skuId));
        } catch (Exception e) {
            log.debug("Redis L2 SKU read failed for {}: {}", skuId, e.getMessage());
            return null;
        }
    }

    private void writeSkuL2(UUID skuId, SkuCacheEntry entry) {
        if (redis == null) {
            return;
        }
        String encoded = encodeSku(entry);
        if (encoded == null) {
            return;
        }
        try {
            redis.opsForValue().set(SKU_KEY_PREFIX + skuId, encoded, L2_TTL);
        } catch (Exception e) {
            log.debug("Redis L2 SKU write failed for {}: {}", skuId, e.getMessage());
        }
    }

    private static String encodeSku(SkuCacheEntry entry) {
        if (entry == null) {
            return null;
        }
        return switch (entry.kind()) {
            case ACTIVE -> "A:" + Base64.getEncoder().encodeToString(entry.proto().toByteArray());
            case UNAVAILABLE -> "U";
            case NOT_FOUND -> null;
        };
    }

    private static SkuCacheEntry decodeSku(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        if ("U".equals(raw)) {
            return SkuCacheEntry.unavailable();
        }
        if (raw.startsWith("A:")) {
            try {
                byte[] bytes = Base64.getDecoder().decode(raw.substring(2));
                return SkuCacheEntry.active(Sku.parseFrom(bytes));
            } catch (Exception ignored) {
                return null;
            }
        }
        return null;
    }

    private void count(String cache, String result) {
        if (meters != null) {
            meters.counter("product.cache.requests", "cache", cache, "result", result).increment();
        }
    }

    private static <T> T joinUnchecked(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw e;
        }
    }
}
