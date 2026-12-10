package com.platform.productservice.infrastructure.cache;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Domain-internal signal emitted during catalog writes and handled strictly AFTER_COMMIT
 * so L1 + Redis L2 caches never observe uncommitted rows and always stay consistent across replicas.
 */
public record CatalogMutatedEvent(
        boolean flushAll,
        String slug,
        List<UUID> skuIds) {

    public static CatalogMutatedEvent all() {
        return new CatalogMutatedEvent(true, null, List.of());
    }

    public static CatalogMutatedEvent forProduct(String slug, Collection<UUID> skuIds) {
        return new CatalogMutatedEvent(false, slug, skuIds == null ? List.of() : List.copyOf(skuIds));
    }

    public static CatalogMutatedEvent forSkus(Collection<UUID> skuIds) {
        return new CatalogMutatedEvent(false, null, skuIds == null ? List.of() : List.copyOf(skuIds));
    }
}
