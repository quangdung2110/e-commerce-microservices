package com.ecommerce.pdp.compose;

import com.ecommerce.pdp.config.PdpProjectionProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.config.SaslConfigs;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

/**
 * Background daemon Kafka consumer keeping {@link PdpReadModelStore} fresh in real time from
 * {@code t.product.events}, {@code t.inventory.stock.events}, and {@code t.review.events}.
 *
 * <p>Runs on a single dedicated daemon platform thread — completely isolated from Reactor Netty
 * event loops. Each replica uses a unique consumer group suffix so every BFF pod invalidates
 * its own L1 cache immediately while sharing L2 Redis writes idempotently.
 */
@Component
public class PdpProjectionEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(PdpProjectionEventConsumer.class);

    private final PdpProjectionProperties props;
    private final PdpReadModelStore store;
    private final ObjectMapper objectMapper;

    private volatile boolean running;
    private KafkaConsumer<String, String> consumer;
    private Thread worker;

    public PdpProjectionEventConsumer(PdpProjectionProperties props,
                                      PdpReadModelStore store,
                                      ObjectMapper objectMapper) {
        this.props = props;
        this.store = store;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    void start() {
        PdpProjectionProperties.Kafka k = props.kafka();
        if (!props.enabled() || k == null || !k.enabled()
                || k.bootstrapServers() == null || k.bootstrapServers().isBlank()) {
            return;
        }
        Properties cfg = new Properties();
        cfg.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, k.bootstrapServers());
        cfg.put(ConsumerConfig.GROUP_ID_CONFIG, k.groupId() + "-" + UUID.randomUUID().toString().substring(0, 8));
        cfg.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        cfg.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        cfg.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
        cfg.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "true");
        cfg.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, "200");
        if (k.securityProtocol() != null && !k.securityProtocol().isBlank()
                && !"PLAINTEXT".equalsIgnoreCase(k.securityProtocol())) {
            cfg.put(CommonClientConfigs.SECURITY_PROTOCOL_CONFIG, k.securityProtocol());
            cfg.put(SaslConfigs.SASL_MECHANISM, k.saslMechanism());
            cfg.put(SaslConfigs.SASL_JAAS_CONFIG,
                    "org.apache.kafka.common.security.scram.ScramLoginModule required username=\""
                            + k.saslUsername() + "\" password=\"" + k.saslPassword() + "\";");
        }
        try {
            this.consumer = new KafkaConsumer<>(cfg);
            this.consumer.subscribe(List.of(k.productTopic(), k.inventoryTopic(), k.reviewTopic()));
            this.running = true;
            this.worker = Thread.ofPlatform().daemon().name("pdp-projection-kafka").start(this::pollLoop);
            log.info("PDP event-driven projection consumer subscribed to [{}, {}, {}]",
                    k.productTopic(), k.inventoryTopic(), k.reviewTopic());
        } catch (Exception e) {
            log.warn("Failed to start PDP Kafka projection consumer (falling back to TTL): {}", e.getMessage());
        }
    }

    private void pollLoop() {
        PdpProjectionProperties.Kafka k = props.kafka();
        try {
            while (running) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
                for (ConsumerRecord<String, String> rec : records) {
                    try {
                        handleRecord(rec, k);
                    } catch (Exception e) {
                        log.debug("Ignoring malformed projection event on {}: {}", rec.topic(), e.getMessage());
                    }
                }
            }
        } catch (WakeupException ignored) {
        } catch (Exception e) {
            log.warn("PDP projection consumer loop stopped: {}", e.getMessage());
        } finally {
            try {
                consumer.close(Duration.ofSeconds(2));
            } catch (Exception ignored) {
            }
        }
    }

    private void handleRecord(ConsumerRecord<String, String> rec, PdpProjectionProperties.Kafka k) throws Exception {
        String value = rec.value();
        if (value == null || value.isBlank()) {
            return;
        }
        JsonNode root = objectMapper.readTree(value);
        // Unwrap Debezium envelope if present (payload string or nested data node)
        if (root.isTextual()) {
            root = objectMapper.readTree(root.asText());
        }
        JsonNode data = root.has("data") ? root.get("data") : root;
        if (rec.topic().equals(k.inventoryTopic())) {
            String skuId = text(data, "sku_id");
            if (skuId != null && data.has("is_in_stock")) {
                boolean inStock = data.get("is_in_stock").asBoolean();
                Long rev = data.hasNonNull("availability_revision") ? data.get("availability_revision").asLong() : null;
                OffsetDateTime obs = parseTime(text(data, "observed_at"));
                store.applyInventoryEvent(skuId, inStock, rev, obs);
            }
        } else if (rec.topic().equals(k.reviewTopic())) {
            String productId = text(data, "product_id");
            if (productId != null) {
                store.evictReview(productId);
            }
        } else if (rec.topic().equals(k.productTopic())) {
            String slug = null;
            if (data.has("product") && data.get("product").isObject()) {
                slug = text(data.get("product"), "slug");
            } else {
                slug = text(data, "slug");
            }
            if (slug != null) {
                store.evictCatalogSlug(slug);
            } else {
                store.evictAllCatalog();
            }
        }
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        String v = node.get(field).asText();
        return v.isBlank() ? null : v;
    }

    private static OffsetDateTime parseTime(String iso) {
        if (iso == null) {
            return null;
        }
        try {
            return OffsetDateTime.parse(iso);
        } catch (Exception e) {
            return null;
        }
    }

    @PreDestroy
    void stop() {
        running = false;
        if (consumer != null) {
            consumer.wakeup();
        }
        if (worker != null) {
            try {
                worker.join(2000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
