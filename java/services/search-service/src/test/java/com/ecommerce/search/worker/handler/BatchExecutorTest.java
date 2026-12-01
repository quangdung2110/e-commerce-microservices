package com.ecommerce.search.worker.handler;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ErrorCause;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.MgetRequest;
import co.elastic.clients.elasticsearch.core.MgetResponse;
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation;
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem;
import co.elastic.clients.elasticsearch.core.bulk.OperationType;
import co.elastic.clients.elasticsearch.core.mget.MultiGetResponseItem;
import com.ecommerce.search.common.SearchMetrics;
import com.ecommerce.search.worker.client.InventoryReadinessClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static com.ecommerce.search.worker.client.InventoryReadinessClient.MAX_BATCH_REGISTRATIONS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * How one bulk response decides whether the offset moves.
 *
 * <p>The guard behaviour of the scripts is proven against a real Elasticsearch in
 * {@code CatalogProjectionIT}; what needs isolating here is the readiness settlement, since
 * it depends on outcomes an integration test cannot produce on demand.
 */
class BatchExecutorTest {

    private static final String INDEX = "products_write";
    private static final String CONCRETE_INDEX = "products_v1";
    private static final String TOPIC = "t.product.events";

    private ElasticsearchClient client;
    private InventoryReadinessClient readiness;
    private BatchExecutor executor;

    @BeforeEach
    void setUp() {
        client = mock(ElasticsearchClient.class);
        readiness = mock(InventoryReadinessClient.class);
        when(readiness.register(anyString(), anyLong())).thenReturn(InventoryReadinessClient.Outcome.OK);
        when(readiness.registerBatch(anyMap())).thenReturn(InventoryReadinessClient.Outcome.OK);
        when(readiness.revoke(anyString(), anyLong())).thenReturn(InventoryReadinessClient.Outcome.OK);
        executor = new BatchExecutor(client, readiness, new SearchMetrics(new SimpleMeterRegistry()));
    }

    @Test
    void registersReadinessOnlyAfterTheCatalogWriteLands() throws IOException {
        EventBatch batch = new EventBatch(INDEX);
        batch.addCatalogWrite(operation("sku-1"), EventBatch.ReadinessIntent.register("sku-1", 7L));
        respondWith(applied("sku-1"));

        assertThat(executor.execute(TOPIC, batch)).isTrue();
        verify(readiness).register("sku-1", 7L);
        verify(client, never()).mget(any(MgetRequest.class), eq(JsonNode.class));
    }

    @Test
    void doesNotRegisterReadinessForAGuardBlockedWrite() throws IOException {
        EventBatch batch = new EventBatch(INDEX);
        batch.addCatalogWrite(operation("sku-1"), EventBatch.ReadinessIntent.register("sku-1", 7L));
        batch.addCatalogWrite(operation("sku-2"), EventBatch.ReadinessIntent.register("sku-2", 7L));
        respondWith(noop("sku-1"), noop("sku-2"));
        respondWithCatalogState(state("sku-1", 8, false), state("sku-2", 6, true));

        assertThat(executor.execute(TOPIC, batch)).isTrue();
        verify(readiness, never()).register(anyString(), anyLong());
    }

    @Test
    void holdsTheOffsetWhenReadinessRegistrationFails() throws IOException {
        when(readiness.register(anyString(), anyLong())).thenReturn(InventoryReadinessClient.Outcome.FAILED);
        EventBatch batch = new EventBatch(INDEX);
        batch.addCatalogWrite(operation("sku-1"), EventBatch.ReadinessIntent.register("sku-1", 7L));
        respondWith(applied("sku-1"));

        assertThat(executor.execute(TOPIC, batch)).isFalse();
    }

    @Test
    void retriesABatchRegistrationAfterTheWritesBecomeNoops() throws IOException {
        Map<String, Long> registrations = Map.of("sku-1", 7L, "sku-2", 10L);
        when(readiness.registerBatch(registrations)).thenReturn(InventoryReadinessClient.Outcome.FAILED,
                InventoryReadinessClient.Outcome.OK);
        EventBatch batch = new EventBatch(INDEX);
        batch.addCatalogWrite(operation("sku-1"), EventBatch.ReadinessIntent.register("sku-1", 7L));
        batch.addCatalogWrite(operation("sku-2"), EventBatch.ReadinessIntent.register("sku-2", 10L));
        respondWith(applied("sku-1"), applied("sku-2"));
        assertThat(executor.execute(TOPIC, batch)).isFalse();
        verify(readiness, never()).register(anyString(), anyLong());

        respondWith(noop("sku-1"), noop("sku-2"));
        respondWithCatalogState(state("sku-1", 7, false), state("sku-2", 10, false));
        assertThat(executor.execute(TOPIC, batch)).isTrue();
        verify(readiness, times(2)).registerBatch(registrations);

        var lookup = ArgumentCaptor.forClass(MgetRequest.class);
        verify(client).mget(lookup.capture(), eq(JsonNode.class));
        assertThat(lookup.getValue().realtime()).isTrue();
        assertThat(lookup.getValue().docs()).extracting(doc -> doc.index()).containsOnly(CONCRETE_INDEX);
        assertThat(lookup.getValue().docs()).extracting(doc -> doc.id()).containsExactly("sku-1", "sku-2");
    }

    @Test
    void flushesRegistrationsBeforeRevocationAndBeforeAnotherRevisionOfTheSameSku() throws IOException {
        EventBatch batch = new EventBatch(INDEX);
        batch.addCatalogWrite(operation("sku-1"), EventBatch.ReadinessIntent.register("sku-1", 7L));
        batch.addCatalogWrite(operation("sku-2"), EventBatch.ReadinessIntent.register("sku-2", 8L));
        batch.addCatalogWrite(operation("sku-1"), EventBatch.ReadinessIntent.register("sku-1", 9L));
        batch.addCatalogWrite(operation("sku-1"), EventBatch.ReadinessIntent.revoke("sku-1", 10L));
        respondWith(applied("sku-1"), applied("sku-2"), applied("sku-1"), applied("sku-1"));

        assertThat(executor.execute(TOPIC, batch)).isTrue();
        var inOrder = inOrder(readiness);
        inOrder.verify(readiness).registerBatch(Map.of("sku-1", 7L, "sku-2", 8L));
        inOrder.verify(readiness).register("sku-1", 9L);
        inOrder.verify(readiness).revoke("sku-1", 10L);
    }

    @Test
    void stopsBeforeTheNextChunkWhenABatchRequestFails() throws IOException {
        EventBatch batch = new EventBatch(INDEX);
        BulkResponseItem[] response = IntStream.rangeClosed(0, MAX_BATCH_REGISTRATIONS)
                .mapToObj(i -> {
                    String skuId = "sku-" + i;
                    batch.addCatalogWrite(operation(skuId), EventBatch.ReadinessIntent.register(skuId, 7L));
                    return applied(skuId);
                })
                .toArray(BulkResponseItem[]::new);
        respondWith(response);
        when(readiness.registerBatch(anyMap())).thenReturn(InventoryReadinessClient.Outcome.FAILED);

        assertThat(executor.execute(TOPIC, batch)).isFalse();
        verify(readiness).registerBatch(org.mockito.ArgumentMatchers.argThat(
                registrations -> registrations.size() == MAX_BATCH_REGISTRATIONS));
        verify(readiness, never()).register(anyString(), anyLong());
    }

    @Test
    void holdsTheOffsetWhenANoopCannotBeVerified() throws IOException {
        EventBatch batch = new EventBatch(INDEX);
        batch.addCatalogWrite(operation("sku-1"), EventBatch.ReadinessIntent.register("sku-1", 7L));
        respondWith(noop("sku-1"));
        when(client.mget(any(MgetRequest.class), eq(JsonNode.class))).thenThrow(new IOException("timeout"));

        assertThat(executor.execute(TOPIC, batch)).isFalse();
        verify(readiness, never()).register(anyString(), anyLong());
    }

    @Test
    void retriesOnlyTheMatchingTombstoneAndDeduplicatesTheIntent() throws IOException {
        EventBatch batch = new EventBatch(INDEX);
        batch.addCatalogWrite(operation("sku-1"), EventBatch.ReadinessIntent.register("sku-1", 7L));
        batch.addCatalogWrite(operation("sku-1"), EventBatch.ReadinessIntent.revoke("sku-1", 8L));
        batch.addCatalogWrite(operation("sku-1"), EventBatch.ReadinessIntent.revoke("sku-1", 8L));
        respondWith(noop("sku-1"), noop("sku-1"), noop("sku-1"));
        respondWithCatalogState(state("sku-1", 8, true));

        assertThat(executor.execute(TOPIC, batch)).isTrue();
        verify(readiness, never()).register(anyString(), anyLong());
        verify(readiness).revoke("sku-1", 8L);
        var lookup = ArgumentCaptor.forClass(MgetRequest.class);
        verify(client).mget(lookup.capture(), eq(JsonNode.class));
        assertThat(lookup.getValue().docs()).hasSize(1);
    }

    @Test
    void revokesReadinessWhenATombstoneLands() throws IOException {
        EventBatch batch = new EventBatch(INDEX);
        batch.addCatalogWrite(operation("sku-1"), EventBatch.ReadinessIntent.revoke("sku-1", 9L));
        respondWith(applied("sku-1"));

        assertThat(executor.execute(TOPIC, batch)).isTrue();
        verify(readiness).revoke("sku-1", 9L);
    }

    @Test
    void commitsWhenARevokeConflictsBecauseRedeliveryWouldChangeNothing() throws IOException {
        when(readiness.revoke(anyString(), anyLong())).thenReturn(InventoryReadinessClient.Outcome.CONFLICT);
        EventBatch batch = new EventBatch(INDEX);
        batch.addCatalogWrite(operation("sku-1"), EventBatch.ReadinessIntent.revoke("sku-1", 9L));
        respondWith(applied("sku-1"));

        assertThat(executor.execute(TOPIC, batch)).isTrue();
    }

    @Test
    void doesNotAcknowledgeAnAvailabilityWriteThatFoundNoDocument() throws IOException {
        // SEARCH-INV-005 under ADR-019: readiness has already guaranteed the document, so
        // this is a contract violation to page on, not a race to swallow.
        EventBatch batch = new EventBatch(INDEX);
        batch.addAvailabilityWrite(operation("sku-1"));
        respondWith(documentMissing("sku-1"));

        assertThat(executor.execute("t.inventory.stock.events.v1", batch)).isFalse();
    }

    @Test
    void acknowledgesACatalogTombstoneThatFoundNoDocument() throws IOException {
        // The SKU was never indexed, or was purged after its protection window.
        EventBatch batch = new EventBatch(INDEX);
        batch.addCatalogWrite(operation("sku-1"), EventBatch.ReadinessIntent.revoke("sku-1", 9L));
        respondWith(documentMissing("sku-1"));

        assertThat(executor.execute(TOPIC, batch)).isTrue();
        verify(readiness, never()).revoke(anyString(), anyLong());
    }

    @Test
    void settlesReadinessForTheWritesThatLandedEvenWhenTheBatchWillBeRedelivered() throws IOException {
        EventBatch batch = new EventBatch(INDEX);
        batch.addCatalogWrite(operation("sku-1"), EventBatch.ReadinessIntent.register("sku-1", 7L));
        batch.addCatalogWrite(operation("sku-2"), EventBatch.ReadinessIntent.register("sku-2", 7L));
        respondWith(applied("sku-1"), rejected("sku-2", 429, "es_rejected_execution_exception"));

        assertThat(executor.execute(TOPIC, batch)).isFalse();
        verify(readiness).register("sku-1", 7L);
        verify(readiness, never()).register("sku-2", 7L);
    }

    // ------------------------------------------------------------------ fixtures

    private void respondWith(BulkResponseItem... items) throws IOException {
        BulkResponse response = BulkResponse.of(builder -> builder
                .took(5).errors(false).items(List.of(items)));
        when(client.bulk(any(BulkRequest.class))).thenReturn(response);
    }

    @SafeVarargs
    private final void respondWithCatalogState(MultiGetResponseItem<JsonNode>... items) throws IOException {
        MgetResponse<JsonNode> response = MgetResponse.of(builder -> builder.docs(List.of(items)));
        when(client.mget(any(MgetRequest.class), eq(JsonNode.class))).thenReturn(response);
    }

    private static MultiGetResponseItem<JsonNode> state(String id, long revision, boolean deleted) {
        JsonNode source = JsonNodeFactory.instance.objectNode()
                .put("catalog_revision", revision).put("is_deleted", deleted);
        return MultiGetResponseItem.of(item -> item.result(result -> result.index(CONCRETE_INDEX).id(id)
                .found(true).source(source)));
    }

    private static BulkOperation operation(String id) {
        return BulkOperation.of(op -> op.delete(delete -> delete.index(INDEX).id(id)));
    }

    private static BulkResponseItem applied(String id) {
        return item(id, 200, "updated", null);
    }

    private static BulkResponseItem noop(String id) {
        return item(id, 200, "noop", null);
    }

    private static BulkResponseItem documentMissing(String id) {
        return item(id, 404, null, ErrorCause.of(cause -> cause
                .type("document_missing_exception").reason("[" + id + "]: document missing")));
    }

    private static BulkResponseItem rejected(String id, int status, String type) {
        return item(id, status, null, ErrorCause.of(cause -> cause.type(type).reason("rejected")));
    }

    private static BulkResponseItem item(String id, int status, String result, ErrorCause error) {
        return BulkResponseItem.of(builder -> {
            builder.operationType(OperationType.Update).index(CONCRETE_INDEX).id(id).status(status);
            if (result != null) {
                builder.result(result);
            }
            if (error != null) {
                builder.error(error);
            }
            return builder;
        });
    }
}
