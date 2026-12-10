package com.ecommerce.pdp.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Configuration for the Event-Driven PDP Read Model (L1 Caffeine + L2 Reactive Redis + Kafka
 * invalidation/projection). Disabled by default in unit tests; enabled in Compose and Kubernetes
 * to eliminate synchronous 3-service fan-out on every PDP view while keeping freshness via events.
 */
@ConfigurationProperties(prefix = "pdp.projection")
public record PdpProjectionProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("5s") Duration inventoryL1Ttl,
        @DefaultValue("30s") Duration inventoryL2Ttl,
        @DefaultValue("15s") Duration reviewL1Ttl,
        @DefaultValue("60s") Duration reviewL2Ttl,
        @DefaultValue("120s") Duration catalogL2Ttl,
        @DefaultValue("150ms") Duration redisTimeout,
        @DefaultValue Kafka kafka) {

    public record Kafka(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("") String bootstrapServers,
            @DefaultValue("pdp-bff-projection") String groupId,
            @DefaultValue("t.product.events") String productTopic,
            @DefaultValue("t.inventory.stock.events.v1") String inventoryTopic,
            @DefaultValue("t.review.events") String reviewTopic,
            @DefaultValue("PLAINTEXT") String securityProtocol,
            @DefaultValue("SCRAM-SHA-512") String saslMechanism,
            @DefaultValue("") String saslUsername,
            @DefaultValue("") String saslPassword) {
    }
}
