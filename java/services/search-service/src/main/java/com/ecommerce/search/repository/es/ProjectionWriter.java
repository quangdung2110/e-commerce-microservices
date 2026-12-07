package com.ecommerce.search.repository.es;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Conflicts;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.InlineScript;
import co.elastic.clients.elasticsearch._types.Script;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.UpdateByQueryResponse;
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation;
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem;
import co.elastic.clients.json.JsonData;
import com.ecommerce.search.config.SearchProperties;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The only place that turns a projection intent into an Elasticsearch write.
 *
 * <p>Every write goes through a canonical painless script so the revision guard runs
 * inside Elasticsearch with no read-modify-write gap ({@code SEARCH-INV-004}), and every
 * write goes through a write alias ({@code SEARCH-INV-007}) — except the catch-up phase of
 * a reindex and its snapshot/tombstone build, which is why the target index is a parameter rather than a constant.
 *
 * <p>Availability and review writes never use {@code scripted_upsert}: a source that does
 * not own the catalog must not be able to create a document ({@code SEARCH-INV-005}).
 */
@Component
public class ProjectionWriter {

    /** Refresh-and-repeat rounds for an update-by-query that hit version conflicts. */
    static final int MAX_CONFLICT_RETRIES = 3;
    /** Atomic per-document translog retries on bulk review updates (no full-index refresh). */
    static final int BULK_REVIEW_CONFLICT_RETRIES = 5;
    private static final int PRODUCT_LOOKUP_CHUNK = 500;
    private static final int SKU_LOOKUP_PAGE_SIZE = 2000;

    private final ElasticsearchClient client;
    private final PainlessScripts scripts;
    private final SearchProperties properties;

    public ProjectionWriter(ElasticsearchClient client, PainlessScripts scripts, SearchProperties properties) {
        this.client = client;
        this.scripts = scripts;
        this.properties = properties;
    }

    /** Upserts one SKU from a catalog snapshot. Creates the document when absent. */
    public BulkOperation catalogUpsert(String index, String skuId, Map<String, Object> fields,
                                       long catalogRevision, String indexedAt, String eventId) {
        Script script = script(PainlessScripts.CATALOG_UPSERT, Map.of(
                "catalog_revision", JsonData.of(catalogRevision),
                "indexed_at", JsonData.of(indexedAt),
                "event_id", JsonData.of(eventId),
                "fields", JsonData.of(fields)));
        return BulkOperation.of(op -> op.update(update -> update
                .index(index)
                .id(skuId)
                .action(action -> action
                        .script(script)
                        .scriptedUpsert(true)
                        .upsert(Map.of()))));
    }

    /** Full-reindex-only copy of an established SKU/category tombstone into a new generation. */
    public BulkOperation preserveTombstone(String index, String id, Map<String, Object> fields, String revisionField) {
        Script script = script(PainlessScripts.REINDEX_TOMBSTONE_COPY, Map.of(
                "fields", JsonData.of(fields), "revision_field", JsonData.of(revisionField)));
        return BulkOperation.of(op -> op.update(u -> u.index(index).id(id)
                .action(a -> a.script(script).scriptedUpsert(true).upsert(Map.of()))));
    }

    /** Tombstones one SKU from an event. A missing target remains a no-op, never an upsert. */
    public BulkOperation catalogTombstone(String index, String skuId, long catalogRevision,
                                          String deletedAt, String indexedAt, String eventId) {
        Script script = script(PainlessScripts.CATALOG_TOMBSTONE, Map.of(
                "catalog_revision", JsonData.of(catalogRevision),
                "deleted_at", JsonData.of(deletedAt),
                "indexed_at", JsonData.of(indexedAt),
                "event_id", JsonData.of(eventId)));
        return BulkOperation.of(op -> op.update(update -> update
                .index(index)
                .id(skuId)
                .action(action -> action.script(script))));
    }

    /**
     * Copies one Inventory-owned availability boolean. Never upserts ({@code SEARCH-BR-010}).
     *
     * <p>Inventory computes the boolean over every warehouse position it owns, so Search
     * takes {@code is_in_stock} as given rather than deriving it from a quantity (ADR-019).
     */
    public BulkOperation availabilityPatch(String index, String skuId, boolean isInStock,
                                           long availabilityRevision, String observedAt, String indexedAt,
                                           String eventId) {
        Script script = script(PainlessScripts.AVAILABILITY_PATCH, Map.of(
                "availability_revision", JsonData.of(availabilityRevision),
                "is_in_stock", JsonData.of(isInStock),
                "observed_at", JsonData.of(observedAt),
                "indexed_at", JsonData.of(indexedAt),
                "event_id", JsonData.of(eventId)));
        return BulkOperation.of(op -> op.update(update -> update
                .index(index)
                .id(skuId)
                .action(action -> action.script(script))));
    }

    /** Upserts one Category node from the Product snapshot. */
    public BulkOperation categoryUpsert(String index, String categoryId, Map<String, Object> fields,
                                        long categoryRevision, String indexedAt, String eventId) {
        Script script = script(PainlessScripts.CATEGORY_UPSERT, Map.of(
                "category_revision", JsonData.of(categoryRevision),
                "indexed_at", JsonData.of(indexedAt),
                "event_id", JsonData.of(eventId),
                "fields", JsonData.of(fields)));
        return BulkOperation.of(op -> op.update(update -> update
                .index(index)
                .id(categoryId)
                .action(action -> action
                        .script(script)
                        .scriptedUpsert(true)
                        .upsert(Map.of()))));
    }

    public BulkOperation categoryTombstone(String index, String categoryId, long categoryRevision,
                                           String deletedAt, String indexedAt, String eventId) {
        Script script = script(PainlessScripts.CATEGORY_TOMBSTONE, Map.of(
                "category_revision", JsonData.of(categoryRevision),
                "deleted_at", JsonData.of(deletedAt),
                "indexed_at", JsonData.of(indexedAt),
                "event_id", JsonData.of(eventId)));
        return BulkOperation.of(op -> op.update(update -> update
                .index(index)
                .id(categoryId)
                .action(action -> action.script(script))));
    }

    /** Writes an absolute recomputed count; the job never increments ({@code ADR-008}). */
    public BulkOperation categoryProductCount(String index, String categoryId, long productCount,
                                              String computedAt) {
        Script script = script(PainlessScripts.CATEGORY_PRODUCT_COUNT, Map.of(
                "product_count", JsonData.of(productCount),
                "computed_at", JsonData.of(computedAt)));
        return BulkOperation.of(op -> op.update(update -> update
                .index(index)
                .id(categoryId)
                .action(action -> action.script(script))));
    }

    /**
     * Applies a Review rating aggregate to every SKU of a product.
     *
     * <p>This is the only {@code _update_by_query} in the write path. It runs with
     * {@code conflicts=proceed} and a throttle: version conflicts from concurrent catalog
     * writes are tolerated because the guard, not the ES version, decides what wins
     * ({@code docs/search/architecture.md §5}).
     */
    public UpdateByQueryResponse reviewMetricsPatch(String index, String productId, double ratingAvg,
                                                    long ratingCount, long reviewRevision, String indexedAt,
                                                    String eventId) throws IOException {
        Script script = script(PainlessScripts.REVIEW_METRICS_PATCH, Map.of(
                "review_revision", JsonData.of(reviewRevision),
                "product_rating_avg", JsonData.of(ratingAvg),
                "product_rating_count", JsonData.of(ratingCount),
                "indexed_at", JsonData.of(indexedAt),
                "event_id", JsonData.of(eventId == null ? "" : eventId)));
        UpdateByQueryResponse response = null;
        for (int attempt = 0; attempt <= MAX_CONFLICT_RETRIES; attempt++) {
            response = client.updateByQuery(builder -> builder
                    .index(index)
                    .query(query -> query.term(term -> term.field("product_id").value(productId)))
                    .script(script)
                    .conflicts(Conflicts.Proceed)
                    .requestsPerSecond(properties.bulk().taskRequestsPerSecond())
                    .refresh(false)
                    .timeout(timeout -> timeout.time(properties.query().updateByQueryTimeout().toMillis() + "ms")));
            if (response.versionConflicts() == null || response.versionConflicts() == 0) {
                return response;
            }
            // An update-by-query works on the last refreshed view of the index. A SKU written
            // since (a catalog or availability update inside the refresh interval) is seen at
            // its old version, so its update conflicts and, with conflicts=proceed, is silently
            // dropped. The guard makes repeating safe; refreshing first makes the repeat see the
            // current version.
            client.indices().refresh(refresh -> refresh.index(index));
        }
        throw new IOException("rating update for product " + productId + " still had version conflicts after "
                + MAX_CONFLICT_RETRIES + " refreshes: " + response.versionConflicts());
    }

    /**
     * Resolves all indexed SKU document IDs for the given product IDs using lightweight
     * docvalue-only paginated searches (no {@code _source} payload transferred).
     */
    public Map<String, List<String>> findSkuIdsByProductIds(String index, Collection<String> productIds)
            throws IOException {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (productIds == null || productIds.isEmpty()) {
            return result;
        }
        List<String> allIds = new ArrayList<>(productIds);
        for (int start = 0; start < allIds.size(); start += PRODUCT_LOOKUP_CHUNK) {
            List<FieldValue> chunk = allIds.subList(start, Math.min(start + PRODUCT_LOOKUP_CHUNK, allIds.size()))
                    .stream().map(FieldValue::of).toList();
            List<FieldValue> searchAfter = null;
            while (true) {
                List<FieldValue> cursor = searchAfter;
                SearchResponse<Void> response = client.search(s -> {
                    s.index(index)
                            .source(src -> src.fetch(false))
                            .docvalueFields(f -> f.field("product_id"))
                            .query(q -> q.terms(t -> t.field("product_id").terms(v -> v.value(chunk))))
                            .sort(sort -> sort.field(f -> f.field("sku_id").order(SortOrder.Asc)))
                            .size(SKU_LOOKUP_PAGE_SIZE);
                    if (cursor != null) {
                        s.searchAfter(cursor);
                    }
                    return s;
                }, Void.class);
                var hits = response.hits().hits();
                if (hits.isEmpty()) {
                    break;
                }
                for (var hit : hits) {
                    JsonData field = hit.fields().get("product_id");
                    if (field != null && hit.id() != null) {
                        var jsonVal = field.toJson();
                        if (jsonVal.getValueType() == jakarta.json.JsonValue.ValueType.ARRAY
                                && !jsonVal.asJsonArray().isEmpty()) {
                            String pid = jsonVal.asJsonArray().getString(0);
                            result.computeIfAbsent(pid, ignored -> new ArrayList<>()).add(hit.id());
                        }
                    }
                }
                if (hits.size() < SKU_LOOKUP_PAGE_SIZE) {
                    break;
                }
                searchAfter = hits.getLast().sort();
            }
        }
        return result;
    }

    /**
     * Builds a single bulk update for one SKU using the canonical {@code REVIEW_METRICS_PATCH}
     * script with ES-native {@code retry_on_conflict}. Never uses {@code scripted_upsert}
     * ({@code SEARCH-INV-005}) and never forces a full-index {@code _refresh}.
     */
    public BulkOperation reviewMetricsBulkPatch(String index, String skuId, double ratingAvg,
                                                long ratingCount, long reviewRevision, String indexedAt,
                                                String eventId) {
        Script script = script(PainlessScripts.REVIEW_METRICS_PATCH, Map.of(
                "review_revision", JsonData.of(reviewRevision),
                "product_rating_avg", JsonData.of(ratingAvg),
                "product_rating_count", JsonData.of(ratingCount),
                "indexed_at", JsonData.of(indexedAt),
                "event_id", JsonData.of(eventId == null ? "" : eventId)));
        return BulkOperation.of(op -> op.update(u -> u
                .index(index)
                .id(skuId)
                .retryOnConflict(BULK_REVIEW_CONFLICT_RETRIES)
                .action(a -> a.script(script))));
    }

    /** Executes bulk operations in chunks bounded by {@code search.bulk.max-actions}. */
    public List<BulkResponseItem> executeBulk(List<BulkOperation> operations) throws IOException {
        if (operations == null || operations.isEmpty()) {
            return List.of();
        }
        int maxActions = Math.max(1, properties.bulk().maxActions());
        List<BulkResponseItem> allItems = new ArrayList<>(operations.size());
        for (int start = 0; start < operations.size(); start += maxActions) {
            List<BulkOperation> slice = operations.subList(start, Math.min(start + maxActions, operations.size()));
            BulkResponse response = client.bulk(BulkRequest.of(b -> b.operations(slice)));
            allItems.addAll(response.items());
        }
        return allItems;
    }

    private Script script(String name, Map<String, JsonData> params) {
        return Script.of(builder -> builder.inline(
                InlineScript.of(inline -> inline.source(scripts.source(name)).params(params))));
    }
}
