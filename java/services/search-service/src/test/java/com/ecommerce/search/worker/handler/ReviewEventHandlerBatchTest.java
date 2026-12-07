package com.ecommerce.search.worker.handler;

import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.ErrorResponse;
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation;
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem;
import com.ecommerce.search.common.SearchMetrics;
import com.ecommerce.search.domain.event.CloudEventEnvelope;
import com.ecommerce.search.repository.es.ProjectionWriter;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReviewEventHandlerBatchTest {

    private ObjectMapper mapper;
    private ProjectionWriter writer;
    private SimpleMeterRegistry registry;
    private ReviewEventHandler handler;

    @BeforeEach
    void setUp() {
        mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        writer = mock(ProjectionWriter.class);
        registry = new SimpleMeterRegistry();
        handler = new ReviewEventHandler(mapper, writer, new SearchMetrics(registry));
    }

    @Test
    void coalescesDuplicateProductEventsToHighestRevisionAndAppliesViaBulk() throws Exception {
        when(writer.findSkuIdsByProductIds(eq("products_write"), any()))
                .thenReturn(Map.of("prod-1", List.of("sku-1a", "sku-1b")));
        when(writer.reviewMetricsBulkPatch(anyString(), anyString(), anyDouble(), anyLong(), anyLong(), anyString(), anyString()))
                .thenReturn(mock(BulkOperation.class));
        BulkResponseItem okItem = mock(BulkResponseItem.class);
        when(okItem.error()).thenReturn(null);
        when(writer.executeBulk(any())).thenReturn(List.of(okItem, okItem));

        CloudEventEnvelope rev5 = reviewEvent("evt-5", "prod-1", 4.2, 10, 5);
        CloudEventEnvelope rev9 = reviewEvent("evt-9", "prod-1", 4.8, 25, 9);
        CloudEventEnvelope rev7 = reviewEvent("evt-7", "prod-1", 4.5, 18, 7);

        boolean ok = handler.handleBatch("t.review.events", List.of(rev5, rev9, rev7), "products_write");

        assertThat(ok).isTrue();
        // Only the winning revision (9) is applied to the 2 SKUs of prod-1.
        verify(writer, times(1)).reviewMetricsBulkPatch(eq("products_write"), eq("sku-1a"), eq(4.8), eq(25L), eq(9L), anyString(), eq("evt-9"));
        verify(writer, times(1)).reviewMetricsBulkPatch(eq("products_write"), eq("sku-1b"), eq(4.8), eq(25L), eq(9L), anyString(), eq("evt-9"));
        verify(writer, times(1)).executeBulk(any());
    }

    @Test
    void retriesOnTransientElasticsearch503InsteadOfDiscardingBatch() throws Exception {
        ErrorResponse errorResponse = ErrorResponse.of(b -> b
                .status(503)
                .error(e -> e.type("es_rejected_execution_exception").reason("busy")));
        ElasticsearchException es503 = new ElasticsearchException("bulk", errorResponse);
        when(writer.findSkuIdsByProductIds(anyString(), any())).thenThrow(es503);

        boolean ok = handler.handleBatch("t.review.events",
                List.of(reviewEvent("evt-1", "prod-1", 4.5, 12, 3)), "products_write");

        assertThat(ok).isFalse();
        assertThat(registry.get("search_indexing_total").tag("status", "retry").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    void retriesOnIOExceptionDuringBulkExecution() throws Exception {
        when(writer.findSkuIdsByProductIds(anyString(), any()))
                .thenReturn(Map.of("prod-1", List.of("sku-1a")));
        when(writer.reviewMetricsBulkPatch(anyString(), anyString(), anyDouble(), anyLong(), anyLong(), anyString(), anyString()))
                .thenReturn(mock(BulkOperation.class));
        when(writer.executeBulk(any())).thenThrow(new IOException("connection reset"));

        boolean ok = handler.handleBatch("t.review.events",
                List.of(reviewEvent("evt-1", "prod-1", 4.5, 12, 3)), "products_write");

        assertThat(ok).isFalse();
    }

    private CloudEventEnvelope reviewEvent(String id, String productId, double avg, long count, long rev) throws Exception {
        String json = """
                {"specversion":"1.0","id":"%s","type":"com.ecommerce.review.metrics-updated.v1",
                 "source":"/services/review","subject":"products/%s","time":"2026-12-07T10:00:00Z",
                 "datacontenttype":"application/json",
                 "data":{"product_id":"%s","average_rating":%s,"total_reviews":%d,"review_revision":%d}}
                """.formatted(id, productId, productId, avg, count, rev);
        return mapper.readValue(json, CloudEventEnvelope.class);
    }
}
