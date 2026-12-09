package com.platform.productservice.service.support;

import com.platform.productservice.domain.entity.AttributeEntity;
import com.platform.productservice.domain.entity.AttributeOptionEntity;
import com.platform.productservice.domain.entity.SkuEntity;
import com.platform.productservice.domain.enums.AttributeValueType;
import com.platform.productservice.infrastructure.persistence.AttributeOptionRepository;
import com.platform.productservice.infrastructure.persistence.AttributeRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Resolves variant labels from a short-TTL L1 snapshot of attribute definitions and options
 * (0 SQL on warm path; falls back to DB if an unknown code appears).
 */
@Component
@RequiredArgsConstructor
public class VariantNameResolver {
    private static final long CACHE_TTL_NANOS = Duration.ofSeconds(30).toNanos();

    private final AttributeRepository attributes;
    private final AttributeOptionRepository options;

    private record MetadataSnapshot(Map<String, AttributeEntity> definitions,
                                    Map<UUID, Map<String, String>> labels,
                                    long expiresAtNanos) {
    }

    private volatile MetadataSnapshot cache;

    public void evictCache() {
        cache = null;
    }

    private MetadataSnapshot loadSnapshot() {
        long now = System.nanoTime();
        MetadataSnapshot cached = cache;
        if (cached != null && now < cached.expiresAtNanos()) {
            return cached;
        }
        List<AttributeEntity> allAttributes = attributes.findAll();
        Map<String, AttributeEntity> definitions = allAttributes.stream()
                .collect(Collectors.toUnmodifiableMap(AttributeEntity::getCode, Function.identity()));
        List<UUID> selectIds = allAttributes.stream()
                .filter(attribute -> attribute.getValueType() == AttributeValueType.SELECT)
                .map(AttributeEntity::getAttributeId).toList();
        Map<UUID, Map<String, String>> labels = selectIds.isEmpty() ? Map.of()
                : options.findByAttributeIdInOrderBySortOrderAscCodeAsc(selectIds).stream()
                .collect(Collectors.groupingBy(AttributeOptionEntity::getAttributeId,
                        Collectors.toMap(AttributeOptionEntity::getCode, AttributeOptionEntity::getLabel)));
        MetadataSnapshot fresh = new MetadataSnapshot(definitions, labels, now + CACHE_TTL_NANOS);
        cache = fresh;
        return fresh;
    }

    public Map<UUID, String> resolve(Collection<SkuEntity> skus) {
        Set<String> codes = skus.stream().flatMap(sku -> sku.getVariantAttributes().keySet().stream())
                .collect(Collectors.toSet());
        if (codes.isEmpty()) return Map.of();
        MetadataSnapshot snap = loadSnapshot();
        Map<String, AttributeEntity> definitions = snap.definitions();
        Map<UUID, Map<String, String>> labels = snap.labels();
        return skus.stream().collect(Collectors.toMap(SkuEntity::getSkuId, sku ->
                sku.getVariantAttributes().entrySet().stream().sorted(Map.Entry.comparingByKey())
                        .filter(entry -> entry.getValue() != null && definitions.containsKey(entry.getKey()))
                        .map(entry -> {
                            AttributeEntity attribute = definitions.get(entry.getKey());
                            Object value = entry.getValue();
                            String display = value instanceof Boolean flag ? (flag ? "Có" : "Không") : String.valueOf(value);
                            if (attribute.getValueType() == AttributeValueType.SELECT) {
                                display = labels.getOrDefault(attribute.getAttributeId(), Map.of())
                                        .getOrDefault(String.valueOf(value), display);
                            }
                            return attribute.getName() + ": " + display;
                        }).collect(Collectors.joining(" · "))));
    }
}
