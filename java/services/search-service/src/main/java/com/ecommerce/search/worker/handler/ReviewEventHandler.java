package com.ecommerce.search.worker.handler;

import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation;
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem;
import com.ecommerce.search.common.SearchMetrics;
import com.ecommerce.search.common.Timestamps;
import com.ecommerce.search.domain.event.CatalogPayloads;
import com.ecommerce.search.domain.event.CloudEventEnvelope;
import com.ecommerce.search.repository.es.ProjectionWriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@code WF-SEARCH-008} — projects the Review rating aggregate.
 *
 * <p>Rating is owned per product but stored on every SKU of that product, so this is the
 * one write path that uses {@code _update_by_query}. It runs synchronously per event
 * rather than through the batch, because the operation is a query, not a bulk item.
 *
 * <p>Matching no document is not a failure: the product may have no indexed SKU yet.
 */
@Component
public class ReviewEventHandler {

    private static final Logger log = LoggerFactory.getLogger(ReviewEventHandler.class);

    private final ObjectMapper objectMapper;
    private final ProjectionWriter writer;
    private final SearchMetrics metrics;

    public ReviewEventHandler(ObjectMapper esObjectMapper, ProjectionWriter writer, SearchMetrics metrics) {
        this.objectMapper = esObjectMapper;
        this.writer = writer;
        this.metrics = metrics;
    }

    /**
     * @return false when the write hit a transient failure and the offset must not be
     *         committed
     */
    public boolean handle(String topic, CloudEventEnvelope event, String targetIndex) {
        CatalogPayloads.RatingAggregate payload;
        try {
            payload = objectMapper.treeToValue(event.data(), CatalogPayloads.RatingAggregate.class);
        } catch (Exception e) {
            invalid(topic, event, "payload does not bind to a rating aggregate: " + e.getMessage());
            return true;
        }
        Long revision = Optional.ofNullable(payload.reviewRevision()).orElse(event.sequence());
        if (payload.productId() == null || payload.productId().isBlank() || revision == null) {
            invalid(topic, event, "rating aggregate is missing product_id or review_revision");
            return true;
        }

        double ratingAvg = payload.averageRating() == null ? 0.0 : payload.averageRating();
        long ratingCount = payload.totalReviews() == null ? 0L : payload.totalReviews();

        try {
            var response = writer.reviewMetricsPatch(targetIndex, payload.productId(), ratingAvg, ratingCount,
                    revision, Timestamps.nowIso(), event.id());
            if (response.updated() != null && response.updated() == 0) {
                metrics.documentMissing(topic, event.type());
            }
            metrics.indexing(topic, event.type(), "applied");
            if (event.time() != null) {
                metrics.indexingLag(topic, java.time.Duration.between(event.time(), Instant.now()));
            }
            return true;
        } catch (IOException | ElasticsearchException e) {
            if (e instanceof ElasticsearchException es && !isRetryable(es)) {
                invalid(topic, event, "non-retryable Elasticsearch error: " + es.getMessage());
                return true;
            }
            log.warn("rating projection for product {} failed transiently: {}", payload.productId(), e.getMessage());
            metrics.indexing(topic, event.type(), "retry");
            return false;
        }
    }

    /**
     * Projects a Kafka poll batch of {@code REVIEW_METRICS_UPDATED} events:
     * <ol>
     *   <li>Coalesces duplicate updates per {@code product_id}, keeping only the highest
     *       {@code review_revision} (since {@code REVIEW_METRICS_PATCH} is monotonic LWW).</li>
     *   <li>Resolves all matching SKU IDs in one lightweight docvalue search.</li>
     *   <li>Applies all SKU patches in chunked {@code _bulk} requests with ES-native
     *       {@code retry_on_conflict}, avoiding per-event {@code _update_by_query} overhead and
     *       full-index {@code _refresh} storms under concurrent catalog writes.</li>
     * </ol>
     *
     * @return {@code true} when the batch offset may be committed; {@code false} on transient ES
     *         failure so the caller hands the batch back via {@code nack}.
     */
    public boolean handleBatch(String topic, List<CloudEventEnvelope> events, String targetIndex) {
        if (events == null || events.isEmpty()) {
            return true;
        }
        Map<String, ParsedRating> coalesced = new LinkedHashMap<>();
        List<CloudEventEnvelope> validEvents = new ArrayList<>(events.size());
        for (CloudEventEnvelope event : events) {
            ParsedRating parsed = parse(topic, event);
            if (parsed == null) {
                continue;
            }
            validEvents.add(event);
            coalesced.merge(parsed.productId(), parsed, (prev, curr) ->
                    curr.revision() >= prev.revision() ? curr : prev);
        }
        if (coalesced.isEmpty()) {
            return true;
        }

        String indexedAt = Timestamps.nowIso();
        try {
            Map<String, List<String>> skusByProduct = writer.findSkuIdsByProductIds(targetIndex, coalesced.keySet());
            List<BulkOperation> ops = new ArrayList<>();
            for (ParsedRating rating : coalesced.values()) {
                List<String> skuIds = skusByProduct.get(rating.productId());
                if (skuIds == null || skuIds.isEmpty()) {
                    metrics.documentMissing(topic, rating.eventType());
                    continue;
                }
                for (String skuId : skuIds) {
                    ops.add(writer.reviewMetricsBulkPatch(
                            targetIndex, skuId, rating.ratingAvg(), rating.ratingCount(),
                            rating.revision(), indexedAt, rating.eventId()));
                }
            }
            if (!ops.isEmpty()) {
                List<BulkResponseItem> items = writer.executeBulk(ops);
                for (BulkResponseItem item : items) {
                    if (item.error() == null) {
                        continue;
                    }
                    int status = item.status();
                    if (status == 404) {
                        // Document deleted concurrently between SKU lookup and bulk update; matches _update_by_query.
                        continue;
                    }
                    if (isRetryableStatus(status)) {
                        log.warn("bulk rating projection on {} sku {} failed transiently (HTTP {}): {}",
                                topic, item.id(), status, item.error().reason());
                        metrics.indexing(topic, "com.ecommerce.review.metrics-updated.v1", "retry");
                        return false;
                    }
                    log.error("non-retryable bulk rating error on {} sku {} (HTTP {}): {}",
                            topic, item.id(), status, item.error().reason());
                    metrics.indexing(topic, "com.ecommerce.review.metrics-updated.v1", "invalid");
                }
            }
            Instant now = Instant.now();
            for (CloudEventEnvelope event : validEvents) {
                metrics.indexing(topic, event.type(), "applied");
                if (event.time() != null) {
                    metrics.indexingLag(topic, Duration.between(event.time(), now));
                }
            }
            return true;
        } catch (IOException | ElasticsearchException e) {
            if (e instanceof ElasticsearchException es && !isRetryable(es)) {
                log.error("non-retryable Elasticsearch error for review batch on {}: {}", topic, es.getMessage());
                metrics.indexing(topic, "com.ecommerce.review.metrics-updated.v1", "invalid");
                return true;
            }
            log.warn("bulk rating projection for {} ({} coalesced products) failed transiently: {}",
                    topic, coalesced.size(), e.getMessage());
            metrics.indexing(topic, "com.ecommerce.review.metrics-updated.v1", "retry");
            return false;
        }
    }

    private ParsedRating parse(String topic, CloudEventEnvelope event) {
        CatalogPayloads.RatingAggregate payload;
        try {
            payload = objectMapper.treeToValue(event.data(), CatalogPayloads.RatingAggregate.class);
        } catch (Exception e) {
            invalid(topic, event, "payload does not bind to a rating aggregate: " + e.getMessage());
            return null;
        }
        Long revision = Optional.ofNullable(payload.reviewRevision()).orElse(event.sequence());
        if (payload.productId() == null || payload.productId().isBlank() || revision == null) {
            invalid(topic, event, "rating aggregate is missing product_id or review_revision");
            return null;
        }
        double ratingAvg = payload.averageRating() == null ? 0.0 : payload.averageRating();
        long ratingCount = payload.totalReviews() == null ? 0L : payload.totalReviews();
        return new ParsedRating(payload.productId(), ratingAvg, ratingCount, revision, event.id(), event.type());
    }

    private static boolean isRetryable(ElasticsearchException e) {
        return isRetryableStatus(e.status());
    }

    private static boolean isRetryableStatus(int status) {
        return status == 408 || status == 409 || status == 429 || status >= 500 || status == 0;
    }

    private record ParsedRating(String productId, double ratingAvg, long ratingCount,
                                long revision, String eventId, String eventType) {
    }

    private void invalid(String topic, CloudEventEnvelope event, String reason) {
        log.error("contract violation on {} event {}: {}", topic, event.id(), reason);
        metrics.payloadInvalid(topic, event.type());
        metrics.indexing(topic, event.type(), "invalid");
    }
}
