package com.ecommerce.search.worker.client;

import com.ecommerce.search.common.SearchMetrics;
import com.ecommerce.search.config.SearchProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * The Inventory readiness handshake, and the one synchronous outbound call Search makes
 * outside a reindex.
 *
 * <p>It sits in the catalog ingestion path on purpose (ADR-019). Inventory must never make
 * an availability fact visible for a SKU whose Search document does not exist yet, and only
 * Search knows when that document has been written — so the catalog consumer registers the
 * SKU here and commits its Kafka offset only afterwards. Registration is what makes
 * Inventory publish the current snapshot even when no stock mutation ever follows.
 *
 * <p>This is not the buyer read path: no API request ever reaches this class.
 */
@Component
public class InventoryReadinessClient {

    /** {@code operation} label of {@code search_inventory_readiness_total}. */
    public static final String REGISTER = "register";
    public static final String REVOKE = "revoke";
    public static final int MAX_BATCH_REGISTRATIONS = 200;

    private static final Logger log = LoggerFactory.getLogger(InventoryReadinessClient.class);
    private static final String PATH = "/exports/inventory/v1/search-projection-readiness/{sku_id}";
    private static final String BATCH_PATH = "/exports/inventory/v1/search-projection-readiness:batch-register";

    private final RestClient http;
    private final SearchProperties properties;
    private final SearchMetrics metrics;

    public InventoryReadinessClient(RestClient.Builder builder, SearchProperties properties,
                                    SearchMetrics metrics) {
        this.properties = properties;
        this.metrics = metrics;
        this.http = builder.build();
    }

    /**
     * Confirms that the Product-owned document for {@code skuId} exists, at the catalog
     * revision just applied. Idempotent: Inventory keeps the greatest revision.
     */
    public Outcome register(String skuId, long catalogRevision) {
        try {
            http.put()
                    .uri(uri(skuId))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("catalog_revision", catalogRevision))
                    .retrieve()
                    .toBodilessEntity();
            metrics.readiness(REGISTER, "ok");
            return Outcome.OK;
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 409) {
                log.warn("inventory rejected readiness registration for sku {} at revision {} after revocation",
                        skuId, catalogRevision);
                metrics.readiness(REGISTER, "conflict");
                return Outcome.CONFLICT;
            }
            return failed(REGISTER, skuId, "status " + e.getStatusCode().value());
        } catch (RestClientException e) {
            return failed(REGISTER, skuId, e.getMessage());
        }
    }

    /** Registers distinct SKUs in one Inventory transaction. Fenced SKUs are terminal per item. */
    public Outcome registerBatch(Map<String, Long> revisions) {
        var items = revisions.entrySet().stream()
                .map(entry -> new Registration(entry.getKey(), entry.getValue()))
                .toList();
        try {
            RegistrationBatchResult result = http.post()
                    .uri(UriComponentsBuilder.fromUriString(properties.export().inventoryBaseUrl())
                            .path(BATCH_PATH).build().toUri())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("items", items))
                    .retrieve()
                    .body(RegistrationBatchResult.class);
            if (result == null || result.conflictedSkuIds() == null) {
                return failedBatch(revisions.size(), "missing batch result");
            }
            var conflicts = new HashSet<>(result.conflictedSkuIds());
            if (conflicts.contains(null) || conflicts.size() != result.conflictedSkuIds().size()
                    || !revisions.keySet().containsAll(conflicts)) {
                return failedBatch(revisions.size(), "invalid batch conflict results");
            }
            if (!conflicts.isEmpty()) {
                log.warn("inventory rejected readiness registrations after revocation for SKUs {}", conflicts);
            }
            metrics.readiness(REGISTER, "ok", revisions.size() - conflicts.size());
            metrics.readiness(REGISTER, "conflict", conflicts.size());
            return Outcome.OK;
        } catch (RestClientResponseException e) {
            int status = e.getStatusCode().value();
            if (status == 404 || status == 405) {
                // An older Inventory deployment still supports the same idempotent single-SKU contract.
                return registerIndividually(revisions);
            }
            return failedBatch(revisions.size(), "status " + status);
        } catch (RestClientException e) {
            return failedBatch(revisions.size(), e.getMessage());
        }
    }

    private Outcome registerIndividually(Map<String, Long> revisions) {
        for (var entry : revisions.entrySet()) {
            if (register(entry.getKey(), entry.getValue()) == Outcome.FAILED) {
                return Outcome.FAILED;
            }
        }
        return Outcome.OK;
    }

    private Outcome failedBatch(int size, String reason) {
        log.warn("inventory readiness registration batch of {} failed; catalog offsets stay uncommitted: {}",
                size, reason);
        metrics.readiness(REGISTER, "fail", size);
        return Outcome.FAILED;
    }

    private record Registration(@JsonProperty("sku_id") String skuId,
                                @JsonProperty("catalog_revision") long catalogRevision) { }

    private record RegistrationBatchResult(@JsonProperty("conflicted_sku_ids") List<String> conflictedSkuIds) { }

    /**
     * Stops future availability publication for a tombstoned SKU. Must succeed before the
     * document is physically purged ({@code WF-SEARCH-012}).
     *
     * @return {@link Outcome#CONFLICT} when Inventory holds readiness at a newer catalog
     *         revision than the tombstone. Search's own {@code is_deleted} guard rules that
     *         state out, so it is a divergence to investigate, not a call to retry.
     */
    public Outcome revoke(String skuId, long catalogRevision) {
        try {
            http.delete()
                    .uri(uri(skuId, catalogRevision))
                    .retrieve()
                    .toBodilessEntity();
            metrics.readiness(REVOKE, "ok");
            return Outcome.OK;
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 409) {
                log.error("inventory holds readiness for sku {} at a catalog revision newer than the "
                        + "tombstone at {}; search and inventory have diverged", skuId, catalogRevision);
                metrics.readiness(REVOKE, "conflict");
                return Outcome.CONFLICT;
            }
            return failed(REVOKE, skuId, "status " + e.getStatusCode().value());
        } catch (RestClientException e) {
            return failed(REVOKE, skuId, e.getMessage());
        }
    }

    private Outcome failed(String operation, String skuId, String reason) {
        log.warn("inventory readiness {} for sku {} failed, the catalog offset stays uncommitted: {}",
                operation, skuId, reason);
        metrics.readiness(operation, "fail");
        return Outcome.FAILED;
    }

    private URI uri(String skuId) {
        return UriComponentsBuilder.fromUriString(properties.export().inventoryBaseUrl())
                .path(PATH)
                .buildAndExpand(skuId).encode().toUri();
    }

    private URI uri(String skuId, long catalogRevision) {
        return UriComponentsBuilder.fromUriString(properties.export().inventoryBaseUrl())
                .path(PATH)
                .queryParam("catalog_revision", catalogRevision)
                .buildAndExpand(skuId).encode().toUri();
    }

    /** What the caller must do next, which is the only thing an outcome has to express. */
    public enum Outcome {
        /** Registered or revoked; the offset may be committed. */
        OK,
        /** Search and Inventory disagree. Do not retry, do not purge, investigate. */
        CONFLICT,
        /** Leave the offset uncommitted so Kafka redelivers ({@code operations.md §5}). */
        FAILED
    }
}
