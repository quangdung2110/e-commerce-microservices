package com.platform.promotionservice.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.promotionservice.domain.entity.CampaignEntity;
import com.platform.promotionservice.domain.entity.PromotionEntity;
import com.platform.promotionservice.domain.rule.RuleNode;
import com.platform.promotionservice.infrastructure.persistence.CampaignRepository;
import com.platform.promotionservice.infrastructure.persistence.PromotionRepository;
import com.platform.promotionservice.infrastructure.redis.SnapshotCache;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Multi-tier cache-aside snapshot:
 * <ul>
 *   <li>L1 JVM short-TTL cache for {@link PromotionView} keyed by {@code (version, promotionId)},
 *       parsed immutable {@link RuleNode} ASTs, and active public promotion IDs.</li>
 *   <li>L2 Redis snapshot cache with version fence; miss reads PostgreSQL without holding a DB
 *       transaction across Redis or JSON work.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PromotionSnapshotService {

    private static final long VERSION_L1_TTL_NANOS = Duration.ofSeconds(2).toNanos();
    private static final long VIEW_L1_TTL_NANOS = Duration.ofSeconds(30).toNanos();
    private static final long PUBLIC_IDS_L1_TTL_NANOS = Duration.ofSeconds(3).toNanos();
    private static final int MAX_L1_ENTRIES = 4096;

    private final SnapshotCache cache;
    private final PromotionRepository promotions;
    private final CampaignRepository campaigns;
    private final ObjectMapper objectMapper;

    private record CachedView(PromotionView view, long version, long expiresAtNanos) {
    }

    private record CachedPublicIds(List<Long> ids, long expiresAtNanos) {
    }

    private final ConcurrentHashMap<Long, CachedView> viewL1 = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, RuleNode> astL1 = new ConcurrentHashMap<>();
    private volatile long cachedVersion = Long.MIN_VALUE;
    private volatile long cachedVersionExpiresAtNanos = 0L;
    private volatile CachedPublicIds publicIdsL1 = null;

    private long currentVersionFast() {
        long now = System.nanoTime();
        long ver = cachedVersion;
        if (ver != Long.MIN_VALUE && now < cachedVersionExpiresAtNanos) {
            return ver;
        }
        long fresh = cache.currentVersion();
        if (fresh != ver && ver != Long.MIN_VALUE) {
            viewL1.clear();
            publicIdsL1 = null;
        }
        cachedVersion = fresh;
        cachedVersionExpiresAtNanos = now + VERSION_L1_TTL_NANOS;
        return fresh;
    }

    public List<Long> findActivePublicIds(Instant now) {
        long nowNanos = System.nanoTime();
        CachedPublicIds cached = publicIdsL1;
        if (cached != null && nowNanos < cached.expiresAtNanos()) {
            return cached.ids();
        }
        List<Long> fresh = List.copyOf(promotions.findAllPublicActiveIds(now));
        publicIdsL1 = new CachedPublicIds(fresh, nowNanos + PUBLIC_IDS_L1_TTL_NANOS);
        return fresh;
    }

    public Optional<PromotionView> find(long promotionId) {
        long version = currentVersionFast();
        long nowNanos = System.nanoTime();
        if (version >= 0) {
            CachedView l1 = viewL1.get(promotionId);
            if (l1 != null && l1.version() == version && nowNanos < l1.expiresAtNanos()) {
                return Optional.of(l1.view());
            }
            Optional<PromotionView> cached = cache.get(promotionId).flatMap(this::parse)
                    .filter(view -> view.cacheVersion() == version);
            if (cached.isPresent()) {
                putL1(promotionId, cached.get(), version, nowNanos);
                return cached;
            }
        }
        Optional<PromotionEntity> promotion = promotions.findById(promotionId);
        if (promotion.isEmpty()) {
            return Optional.empty();
        }
        CampaignEntity campaign = campaigns.findById(promotion.get().getCampaignId()).orElseThrow();
        PromotionView view = PromotionView.of(promotion.get(), campaign, Math.max(version, 0));
        if (version >= 0) {
            write(view);
            putL1(promotionId, view, version, nowNanos);
        }
        return Optional.of(view);
    }

    public RuleNode parseRule(String json) {
        RuleNode cached = astL1.get(json);
        if (cached != null) {
            return cached;
        }
        try {
            RuleNode parsed = objectMapper.readValue(json, RuleNode.class);
            if (astL1.size() >= MAX_L1_ENTRIES) {
                astL1.clear();
            }
            astL1.putIfAbsent(json, parsed);
            return parsed;
        } catch (Exception e) {
            throw new IllegalStateException("stored conditions_rule is not a valid AST", e);
        }
    }

    /** L1 first, then one L2 Redis pipeline for L1 misses, then one DB projection query for L2 misses. */
    public Map<Long, PromotionView> findAll(List<Long> promotionIds) {
        if (promotionIds.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = promotionIds.stream().distinct().toList();
        long version = currentVersionFast();
        long nowNanos = System.nanoTime();
        Map<Long, PromotionView> result = new LinkedHashMap<>();
        List<Long> l1Misses = ids;
        if (version >= 0) {
            List<Long> misses = new java.util.ArrayList<>();
            for (Long id : ids) {
                CachedView l1 = viewL1.get(id);
                if (l1 != null && l1.version() == version && nowNanos < l1.expiresAtNanos()) {
                    result.put(id, l1.view());
                } else {
                    misses.add(id);
                }
            }
            l1Misses = misses;
            if (!l1Misses.isEmpty()) {
                cache.getAll(l1Misses).forEach((id, json) -> parse(json)
                        .filter(view -> view.cacheVersion() == version && view.promotionId() == id)
                        .ifPresent(view -> {
                            result.put(id, view);
                            putL1(id, view, version, nowNanos);
                        }));
            }
        }
        List<Long> missing = l1Misses.stream().filter(id -> !result.containsKey(id)).toList();
        if (!missing.isEmpty()) {
            Map<Long, String> writes = new LinkedHashMap<>();
            for (PromotionView view : promotions.findSnapshotViews(missing, Math.max(version, 0))) {
                result.put(view.promotionId(), view);
                if (version >= 0) {
                    putL1(view.promotionId(), view, version, nowNanos);
                    try {
                        writes.put(view.promotionId(), objectMapper.writeValueAsString(view));
                    } catch (Exception e) {
                        log.debug("Snapshot serialization failed: {}", e.getMessage());
                    }
                }
            }
            if (!writes.isEmpty()) {
                cache.putAll(writes);
            }
        }
        return result;
    }

    /** Sau commit admin mutation: evict snapshot của mọi promotion trong campaign + bump fence. */
    public void invalidateCampaign(long campaignId) {
        viewL1.clear();
        publicIdsL1 = null;
        cachedVersionExpiresAtNanos = 0L;
        try {
            promotions.findByCampaignIdOrderByIdAsc(campaignId).forEach(p -> cache.evict(p.getId()));
            cache.bumpVersion();
        } catch (RuntimeException e) {
            // Không fail-open mutation đã commit: snapshot stale tối đa đến TTL (ADR-002).
            log.warn("Snapshot invalidation failed for campaign {}: {}", campaignId, e.getMessage());
        }
    }

    private void putL1(long promotionId, PromotionView view, long version, long nowNanos) {
        if (viewL1.size() >= MAX_L1_ENTRIES) {
            viewL1.clear();
        }
        viewL1.put(promotionId, new CachedView(view, version, nowNanos + VIEW_L1_TTL_NANOS));
    }

    private Optional<PromotionView> parse(String json) {
        try {
            return Optional.of(objectMapper.readValue(json, PromotionView.class));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private void write(PromotionView view) {
        try {
            cache.put(view.promotionId(), objectMapper.writeValueAsString(view));
        } catch (Exception e) {
            log.debug("Snapshot serialization failed: {}", e.getMessage());
        }
    }
}
