package com.ecommerce.search.worker.handler;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.MgetRequest;
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem;
import co.elastic.clients.elasticsearch.core.mget.MultiGetOperation;
import com.ecommerce.search.common.SearchMetrics;
import com.ecommerce.search.worker.client.InventoryReadinessClient;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Sends one batch of projection writes and settles the readiness calls for the catalog revisions
 * that were applied, including revisions already applied on a previous delivery.
 *
 * <p>The classification is what replaces a dead-letter queue (ADR-005). A transient failure
 * leaves the offset uncommitted so Kafka redelivers; a non-recoverable data error is logged,
 * counted and acknowledged. A missing document is normally the first of those two — but not
 * for Inventory availability, where readiness has already guaranteed the document exists, so
 * a miss is a contract violation that must be redelivered and paged rather than swallowed
 * (ADR-019).
 */
@Component
public class BatchExecutor {

    private static final Logger log = LoggerFactory.getLogger(BatchExecutor.class);

    private final ElasticsearchClient client;
    private final InventoryReadinessClient readiness;
    private final SearchMetrics metrics;

    public BatchExecutor(ElasticsearchClient client, InventoryReadinessClient readiness, SearchMetrics metrics) {
        this.client = client;
        this.readiness = readiness;
        this.metrics = metrics;
    }

    /**
     * @return true when the offset may be committed — every record either applied, was
     *         classified as non-recoverable, and every readiness call it owed succeeded
     */
    public boolean execute(String topic, EventBatch batch) {
        if (batch.isEmpty()) {
            return !batch.hasRetryableFailure();
        }
        try {
            BulkResponse response = client.bulk(BulkRequest.of(builder -> builder.operations(batch.operations())));
            boolean commit = !batch.hasRetryableFailure();
            List<ReadinessCandidate> candidates = new ArrayList<>();
            Set<DocumentKey> lookups = new LinkedHashSet<>();

            List<BulkResponseItem> items = response.items();
            for (int i = 0; i < items.size(); i++) {
                BulkResponseItem item = items.get(i);
                EventBatch.Entry entry = batch.entryAt(i);
                if (!classify(topic, batch, item, entry)) {
                    commit = false;
                } else if (entry.readiness() != null && item.error() == null) {
                    DocumentKey lookup = null;
                    if ("noop".equals(item.result())) {
                        lookup = new DocumentKey(item.index(), item.id());
                        lookups.add(lookup);
                    }
                    candidates.add(new ReadinessCandidate(entry.readiness(), lookup));
                }
            }
            Map<DocumentKey, CatalogState> states = readCatalogStates(topic, lookups);
            Set<EventBatch.ReadinessIntent> owed = new LinkedHashSet<>();
            for (ReadinessCandidate candidate : candidates) {
                if (candidate.lookup() == null) {
                    owed.add(candidate.intent());
                    continue;
                }
                CatalogState state = states.get(candidate.lookup());
                boolean revoke = candidate.intent().operation() == EventBatch.ReadinessIntent.Operation.REVOKE;
                if (state == null || (state.revision() < candidate.intent().catalogRevision()
                        && (revoke || !state.deleted()))) {
                    commit = false;
                    metrics.indexing(topic, "batch", "readiness_lookup_retry");
                } else if (state.revision() == candidate.intent().catalogRevision() && state.deleted() == revoke) {
                    owed.add(candidate.intent());
                }
            }
            // Calls already determined are safe to settle even if another item requires a replay.
            boolean readinessSettled = settleReadiness(owed);
            return commit && readinessSettled;
        } catch (IOException e) {
            // Elasticsearch is unreachable or timed out: retry belongs to Kafka.
            log.warn("bulk write for {} failed transiently, offset will not be committed: {}",
                    topic, e.getMessage());
            metrics.indexing(topic, "batch", "retry");
            return false;
        }
    }

    private Map<DocumentKey, CatalogState> readCatalogStates(String topic, Set<DocumentKey> lookups) {
        if (lookups.isEmpty()) {
            return Map.of();
        }
        List<MultiGetOperation> documents = lookups.stream()
                .map(key -> MultiGetOperation.of(doc -> doc.index(key.index()).id(key.id())))
                .toList();
        MgetRequest request = MgetRequest.of(builder -> builder.realtime(true).docs(documents)
                .sourceIncludes("catalog_revision", "is_deleted"));
        Map<DocumentKey, CatalogState> states = new HashMap<>();
        try {
            for (var item : client.mget(request, JsonNode.class).docs()) {
                if (item.isFailure()) {
                    log.warn("readiness lookup for document {} on {} failed: {}",
                            item.failure().id(), topic, item.failure().error().type());
                    continue;
                }
                var result = item.result();
                JsonNode source = result.source();
                if (result.found() && source != null && source.path("catalog_revision").isIntegralNumber()
                        && source.path("is_deleted").isBoolean()) {
                    states.put(new DocumentKey(result.index(), result.id()), new CatalogState(
                            source.path("catalog_revision").longValue(), source.path("is_deleted").booleanValue()));
                } else {
                    log.warn("readiness lookup for document {} on {} returned no catalog state", result.id(), topic);
                }
            }
        } catch (IOException | ElasticsearchException e) {
            log.warn("readiness lookup for {} failed; unresolved catalog offsets will be retried: {}",
                    topic, e.getMessage());
        }
        return states;
    }

    private record DocumentKey(String index, String id) { }

    private record CatalogState(long revision, boolean deleted) { }

    private record ReadinessCandidate(EventBatch.ReadinessIntent intent, DocumentKey lookup) { }

    private static boolean isDocumentMissing(BulkResponseItem item) {
        return item.error() != null && String.valueOf(item.error().type()).contains("document_missing");
    }

    /**
     * Groups consecutive registrations of distinct SKUs. Flush before a revoke or another
     * revision of the same SKU to preserve that SKU's readiness operation order.
     *
     * @return true when the offset may be committed
     */
    private boolean settleReadiness(Set<EventBatch.ReadinessIntent> owed) {
        var registrations = new LinkedHashMap<String, Long>();
        for (EventBatch.ReadinessIntent intent : owed) {
            boolean revoke = intent.operation() == EventBatch.ReadinessIntent.Operation.REVOKE;
            if (revoke || registrations.size() == InventoryReadinessClient.MAX_BATCH_REGISTRATIONS
                    || registrations.containsKey(intent.skuId())) {
                if (!settleRegistrations(registrations)) {
                    return false;
                }
                registrations = new LinkedHashMap<>();
            }
            if (revoke) {
                if (readiness.revoke(intent.skuId(), intent.catalogRevision()) == InventoryReadinessClient.Outcome.FAILED) {
                    return false;
                }
            } else {
                registrations.put(intent.skuId(), intent.catalogRevision());
            }
        }
        return settleRegistrations(registrations);
    }

    private boolean settleRegistrations(LinkedHashMap<String, Long> registrations) {
        if (registrations.isEmpty()) {
            return true;
        }
        var first = registrations.firstEntry();
        var outcome = registrations.size() == 1
                ? readiness.register(first.getKey(), first.getValue())
                : readiness.registerBatch(registrations);
        return outcome != InventoryReadinessClient.Outcome.FAILED;
    }

    /** @return false when the item must cause a redelivery */
    private boolean classify(String topic, EventBatch batch, BulkResponseItem item, EventBatch.Entry entry) {
        if (entry.missingDocument() == EventBatch.MissingDocument.CONTRACT_VIOLATION) {
            batch.recordAvailabilityOutcome(item.id(), isDocumentMissing(item));
        }
        if (item.error() == null) {
            if ("noop".equals(item.result())) {
                // The canonical scripts signal both a stale revision and a tombstoned
                // document with ctx.op = 'none', so the bulk response cannot tell the two
                // apart; both are counted here as a guard block.
                metrics.indexing(topic, "batch", "guard_blocked");
            }
            return true;
        }
        String errorType = String.valueOf(item.error().type());
        if (errorType.contains("document_missing")) {
            metrics.documentMissing(topic, "batch");
            if (entry.missingDocument() == EventBatch.MissingDocument.CONTRACT_VIOLATION) {
                log.error("availability write for document {} on {} found no document; readiness was "
                        + "registered before inventory published, so this is a contract violation: "
                        + "not acknowledging and not upserting", item.id(), topic);
                metrics.indexing(topic, "batch", "readiness_violation");
                return false;
            }
            // A catalog or category tombstone may find nothing: the SKU was never indexed
            // or has already been purged.
            return true;
        }
        if (item.status() == 429 || item.status() == 503) {
            metrics.indexing(topic, "batch", "retry");
            return false;
        }
        log.error("non-recoverable write error on {} for document {}: {} {}",
                topic, item.id(), errorType, item.error().reason());
        metrics.payloadInvalid(topic, "batch");
        metrics.indexing(topic, "batch", "fail");
        return true;
    }
}
