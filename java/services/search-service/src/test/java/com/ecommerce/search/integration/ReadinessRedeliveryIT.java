package com.ecommerce.search.integration;

import com.ecommerce.search.domain.document.ProductDocument;
import com.ecommerce.search.dto.SearchDtos;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class ReadinessRedeliveryIT extends AbstractSearchIntegrationTest {

    private static final String GROUP = "search-readiness-redelivery-test";
    private static final String CATALOG_TOPIC = "t.search-readiness.catalog-test";
    private static final String BLOCKED_SKU = "probe-" + UUID.randomUUID();
    private static final Instant EVENT_TIME = Instant.now().minusSeconds(10);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AtomicBoolean INVENTORY_HEALTHY = new AtomicBoolean();
    private static final AtomicInteger CALLS = new AtomicInteger();
    private static final List<Long> ACCEPTED_REVISIONS = new CopyOnWriteArrayList<>();
    private static final HttpServer INVENTORY = inventory();

    @Autowired private KafkaTemplate<String, String> kafka;
    @Autowired private MeterRegistry metrics;
    @Autowired private TestRestTemplate rest;
    @Autowired private KafkaListenerEndpointRegistry listeners;

    @DynamicPropertySource
    static void readinessEndpoint(DynamicPropertyRegistry registry) throws Exception {
        try (Admin admin = admin()) {
            admin.createTopics(List.of(new NewTopic(CATALOG_TOPIC, 3, (short) 1)))
                    .all().get(15, TimeUnit.SECONDS);
        }
        registry.add("search.export.inventory-base-url", () -> "http://127.0.0.1:" + INVENTORY.getAddress().getPort());
        registry.add("search.consumer.retry-backoff", () -> "1s");
        registry.add("search.consumer-group", () -> GROUP);
        registry.add("spring.kafka.listener.concurrency", () -> 3);
        registry.add("search.topics.product", () -> CATALOG_TOPIC);
        registry.add("search.topics.stock", () -> "t.search-readiness.availability-test");
    }

    @AfterAll
    static void stopInventoryStub() {
        INVENTORY.stop(0);
    }

    @Test
    void retriesAndReplaysOnePartitionWhileOtherPartitionsCommit() throws Exception {
        assertThat(listeners.getListenerContainers()).isNotEmpty()
                .extracting(container -> ((ConcurrentMessageListenerContainer<?, ?>) container).getConcurrency())
                .containsOnly(3);
        try (Admin admin = admin()) {
            TopicPartition p0 = new TopicPartition(CATALOG_TOPIC, 0);
            TopicPartition p1 = new TopicPartition(CATALOG_TOPIC, 1);
            TopicPartition p2 = new TopicPartition(CATALOG_TOPIC, 2);
            await().atMost(Duration.ofSeconds(50)).untilAsserted(() -> {
                var group = admin.describeConsumerGroups(List.of(GROUP)).describedGroups().get(GROUP)
                        .get(5, TimeUnit.SECONDS);
                var assignments = group.members().stream()
                        .map(member -> member.assignment().topicPartitions().stream()
                                .filter(partition -> partition.topic().equals(CATALOG_TOPIC)).toList())
                        .filter(partitions -> !partitions.isEmpty()).toList();
                assertThat(assignments).containsExactlyInAnyOrder(List.of(p0), List.of(p1), List.of(p2));
            });

            var blocked = send(0, BLOCKED_SKU, 7, "Readinessprobe");
            await().atMost(Duration.ofSeconds(50)).untilAsserted(() ->
                    assertThat(CALLS.get()).isGreaterThanOrEqualTo(2));

            var healthy1 = send(1, "healthy-1", 7, "Healthypartition");
            var healthy2 = send(2, "healthy-2", 7, "Healthypartition");
            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                assertThat(committedOffset(admin, p1)).isEqualTo(healthy1.offset() + 1);
                assertThat(committedOffset(admin, p2)).isEqualTo(healthy2.offset() + 1);
                assertThat(committedOffset(admin, p0)).isLessThanOrEqualTo(blocked.offset());
                assertThat(ACCEPTED_REVISIONS).isEmpty();
            });

            refreshAll();
            assertThat(search("?q=readinessprobe").items()).isEmpty();
            assertThat(search("?q=readinessprobe&in_stock=false").items())
                    .extracting(SearchDtos.SearchProductItem::skuId).containsExactly(BLOCKED_SKU);

            var stopped = new CountDownLatch(1);
            listeners.stop(stopped::countDown);
            assertThat(stopped.await(30, TimeUnit.SECONDS)).isTrue();
            INVENTORY_HEALTHY.set(true);
            listeners.start();
            await().atMost(Duration.ofSeconds(55)).untilAsserted(() -> {
                assertThat(committedOffset(admin, p0)).isEqualTo(blocked.offset() + 1);
                assertThat(ACCEPTED_REVISIONS).containsExactly(7L);
            });

            var next = send(0, BLOCKED_SKU, 8, "Readinessprobe");
            await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                    assertThat(committedOffset(admin, p0)).isEqualTo(next.offset() + 1));
            var staleReplay = send(0, BLOCKED_SKU, 7, "Readinessprobe");
            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                assertThat(committedOffset(admin, p0)).isEqualTo(staleReplay.offset() + 1);
                assertThat(ACCEPTED_REVISIONS).containsExactly(7L, 8L);
            });
        }

        assertThat(metric(CATALOG_TOPIC, "redelivery")).isGreaterThanOrEqualTo(1);
        assertThat(metric(CATALOG_TOPIC, "guard_blocked")).isGreaterThanOrEqualTo(1);
        kafka.send(properties.topics().stock(), BLOCKED_SKU, availabilityEvent(BLOCKED_SKU)).get(15, TimeUnit.SECONDS);
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            var updated = client.get(g -> g.index(properties.aliases().products()).id(BLOCKED_SKU),
                    ProductDocument.class).source();
            assertThat(updated).isNotNull();
            assertThat(updated.inStock()).isTrue();
            assertThat(updated.catalogRevision()).isEqualTo(8L);
        });
        refreshAll();
        assertThat(search("?q=readinessprobe").items())
                .extracting(SearchDtos.SearchProductItem::skuId).containsExactly(BLOCKED_SKU);
    }

    private RecordMetadata send(int partition, String skuId, long revision, String name) throws Exception {
        return kafka.send(CATALOG_TOPIC, partition, "prod-" + skuId, catalogEvent(skuId, revision, name))
                .get(30, TimeUnit.SECONDS).getRecordMetadata();
    }

    private static Admin admin() {
        return Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()));
    }

    private long committedOffset(Admin admin, TopicPartition partition) throws Exception {
        var offset = admin.listConsumerGroupOffsets(GROUP)
                .partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS).get(partition);
        return offset == null ? -1 : offset.offset();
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
                    var body = JSON.readTree(exchange.getRequestBody());
                    if (exchange.getRequestURI().getPath().endsWith("/" + BLOCKED_SKU)) {
                        CALLS.incrementAndGet();
                        if (!INVENTORY_HEALTHY.get()) {
                            exchange.sendResponseHeaders(500, -1);
                            return;
                        }
                        ACCEPTED_REVISIONS.add(body.path("catalog_revision").asLong());
                    }
                    exchange.sendResponseHeaders(204, -1);
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String catalogEvent(String skuId, long revision, String name) {
        return """
                {"specversion":"1.0","id":"evt-%s-%d","type":"com.ecommerce.catalog.sku-upserted.v1",
                 "source":"/services/product","subject":"sku/%s","time":"%s",
                 "datacontenttype":"application/json","sequence":%d,
                 "data":{"product":{"product_id":"prod-%s","category_id":"cat-probe","name":"%s",
                                    "slug":"%s","status":"ACTIVE","catalog_revision":%d,
                                    "updated_at":"2026-12-01T00:00:00Z","attributes":{}},
                         "sku":{"sku_id":"%s","sku_code":"READINESS-PROBE","base_price_vnd":3000000,
                                "selling_price_vnd":2000000,"status":"ACTIVE","variant_attributes":{},
                                "updated_at":"2026-12-01T00:00:00Z"},"change_kind":"CREATED"}}
                """.formatted(skuId, revision, skuId, EVENT_TIME, revision, skuId, name, skuId, revision, skuId);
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
