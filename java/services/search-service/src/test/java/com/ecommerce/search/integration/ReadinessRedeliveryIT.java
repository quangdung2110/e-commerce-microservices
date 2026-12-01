package com.ecommerce.search.integration;

import com.ecommerce.search.dto.SearchDtos;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class ReadinessRedeliveryIT extends AbstractSearchIntegrationTest {

    private static final String GROUP = "search-readiness-redelivery-test";
    private static final Instant EVENT_TIME = Instant.now().minusSeconds(10);
    private static final AtomicBoolean INVENTORY_HEALTHY = new AtomicBoolean();
    private static final AtomicInteger CALLS = new AtomicInteger();
    private static final AtomicInteger ACCEPTED = new AtomicInteger();
    private static final HttpServer INVENTORY = inventory();

    @Autowired private KafkaTemplate<String, String> kafka;
    @Autowired private MeterRegistry metrics;
    @Autowired private TestRestTemplate rest;
    @Autowired private KafkaListenerEndpointRegistry listeners;

    @DynamicPropertySource
    static void readinessEndpoint(DynamicPropertyRegistry registry) {
        registry.add("search.export.inventory-base-url", () -> "http://127.0.0.1:" + INVENTORY.getAddress().getPort());
        registry.add("search.consumer.retry-backoff", () -> "1s");
        registry.add("search.consumer-group", () -> GROUP);
        registry.add("search.topics.product", () -> "t.search-readiness.catalog-test");
        registry.add("search.topics.stock", () -> "t.search-readiness.availability-test");
    }

    @AfterAll
    static void stopInventoryStub() {
        INVENTORY.stop(0);
    }

    @Test
    void retriesReadinessAfterANoopAndCommitsOnlyOnceInventoryAcceptsIt() throws Exception {
        String skuId = "probe-" + UUID.randomUUID();
        var sent = kafka.send(properties.topics().product(), skuId, catalogEvent(skuId))
                .get(30, TimeUnit.SECONDS).getRecordMetadata();
        TopicPartition partition = new TopicPartition(sent.topic(), sent.partition());
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
            await().atMost(Duration.ofSeconds(50)).untilAsserted(() ->
                    assertThat(CALLS.get()).isPositive());
            var before = admin.listConsumerGroupOffsets(GROUP)
                    .partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS).get(partition);
            assertThat(before == null || before.offset() <= sent.offset()).isTrue();
            assertThat(ACCEPTED.get()).isZero();

            refreshAll();
            assertThat(search("?q=readinessprobe").items()).isEmpty();
            assertThat(search("?q=readinessprobe&in_stock=false").items())
                    .extracting(SearchDtos.SearchProductItem::skuId).containsExactly(skuId);

            listeners.stop();
            INVENTORY_HEALTHY.set(true);
            listeners.start();
            await().atMost(Duration.ofSeconds(55)).untilAsserted(() -> {
                var committed = admin.listConsumerGroupOffsets(GROUP)
                        .partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS).get(partition);
                assertThat(committed).isNotNull();
                assertThat(committed.offset()).isEqualTo(sent.offset() + 1);
            });
        }

        assertThat(CALLS.get()).isGreaterThanOrEqualTo(2);
        assertThat(ACCEPTED.get()).isEqualTo(1);
        assertThat(metric(sent.topic(), "redelivery")).isGreaterThanOrEqualTo(1);
        assertThat(metric(sent.topic(), "guard_blocked")).isGreaterThanOrEqualTo(1);
        kafka.send(properties.topics().stock(), skuId, availabilityEvent(skuId)).get(15, TimeUnit.SECONDS);
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            var updated = client.get(g -> g.index(properties.aliases().products()).id(skuId), Map.class).source();
            assertThat(updated).containsEntry("is_in_stock", true);
        });
        refreshAll();
        assertThat(search("?q=readinessprobe").items())
                .extracting(SearchDtos.SearchProductItem::skuId).containsExactly(skuId);

    }

    private double metric(String topic, String status) {
        return metrics.get("search_indexing_total")
                .tags("topic", topic, "event_type", "batch", "status", status).counter().count();
    }

    private SearchDtos.SearchPage search(String query) {
        return rest.getForObject("/api/v2/search/products" + query, SearchDtos.SearchPage.class);
    }

    private static HttpServer inventory() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/exports/inventory/v1/search-projection-readiness/", exchange -> {
                try (exchange) {
                    if (!"PUT".equals(exchange.getRequestMethod())) {
                        exchange.sendResponseHeaders(405, -1);
                        return;
                    }
                    exchange.getRequestBody().readAllBytes();
                    CALLS.incrementAndGet();
                    if (!INVENTORY_HEALTHY.get()) {
                        exchange.sendResponseHeaders(500, -1);
                        return;
                    }
                    ACCEPTED.incrementAndGet();
                    exchange.sendResponseHeaders(204, -1);
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String catalogEvent(String skuId) {
        return """
                {"specversion":"1.0","id":"evt-%s","type":"com.ecommerce.catalog.sku-upserted.v1",
                 "source":"/services/product","subject":"sku/%s","time":"%s",
                 "datacontenttype":"application/json","sequence":7,
                 "data":{"product":{"product_id":"prod-%s","category_id":"cat-probe","name":"Readinessprobe",
                                    "slug":"readinessprobe","status":"ACTIVE","catalog_revision":7,
                                    "updated_at":"2026-12-01T00:00:00Z","attributes":{}},
                         "sku":{"sku_id":"%s","sku_code":"READINESS-PROBE","base_price_vnd":3000000,
                                "selling_price_vnd":2000000,"status":"ACTIVE","variant_attributes":{},
                                "updated_at":"2026-12-01T00:00:00Z"},"change_kind":"CREATED"}}
                """.formatted(skuId, skuId, EVENT_TIME, skuId, skuId);
    }

    private static String availabilityEvent(String skuId) {
        return """
                {"specversion":"1.0","id":"stock-%s","type":"com.ecommerce.inventory.sku-availability.changed.v1",
                 "source":"/services/inventory","subject":"sku-availability/%s","time":"%s",
                 "datacontenttype":"application/json","sequence":1,
                 "data":{"sku_id":"%s","is_in_stock":true,"availability_revision":1,
                         "observed_at":"%s"}}
                """.formatted(skuId, skuId, EVENT_TIME, skuId, EVENT_TIME);
    }
}
