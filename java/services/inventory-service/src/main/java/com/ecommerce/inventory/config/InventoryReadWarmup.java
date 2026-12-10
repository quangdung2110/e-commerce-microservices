package com.ecommerce.inventory.config;

import com.ecommerce.inventory.service.AvailabilityReadService;
import com.ecommerce.inventory.web.dto.ReadDtos;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Primes Jackson serializers/deserializers, Hibernate Validator metadata, JDBC read path,
 * and the HTTP batch-availability controller before readiness traffic arrives.
 * Eliminates the first-request validation/reflection lock convoy under concurrent PDP bursts.
 */
@Component
public class InventoryReadWarmup implements ApplicationRunner, ApplicationContextAware {

    private static final Logger log = LoggerFactory.getLogger(InventoryReadWarmup.class);
    private static final String SENTINEL_SKU = "00000000-0000-0000-0000-000000000000";

    private final AvailabilityReadService readService;
    private final ObjectMapper objectMapper;
    private final Validator validator;
    private final InventoryProperties properties;
    private ApplicationContext applicationContext;

    public InventoryReadWarmup(AvailabilityReadService readService,
                               ObjectMapper objectMapper,
                               ObjectProvider<Validator> validatorProvider,
                               InventoryProperties properties) {
        this.readService = readService;
        this.objectMapper = objectMapper;
        this.validator = validatorProvider.getIfAvailable();
        this.properties = properties;
    }

    @Override
    public void setApplicationContext(ApplicationContext applicationContext) {
        this.applicationContext = applicationContext;
    }

    @Override
    public void run(ApplicationArguments args) {
        long started = System.nanoTime();
        try {
            var request = new ReadDtos.BatchSkuAvailabilityRequest(List.of(SENTINEL_SKU));
            byte[] payload = objectMapper.writeValueAsBytes(request);
            var decoded = objectMapper.readValue(payload, ReadDtos.BatchSkuAvailabilityRequest.class);
            if (validator != null) {
                validator.validate(decoded);
            }
            var response = readService.read(decoded.skuIds());
            objectMapper.readValue(objectMapper.writeValueAsBytes(response), ReadDtos.BatchSkuAvailabilityResponse.class);
            readService.evictSkus(List.of(SENTINEL_SKU));

            int port = applicationContext instanceof WebServerApplicationContext web && web.getWebServer() != null
                    ? web.getWebServer().getPort() : -1;
            String caller = properties.identity() != null && properties.identity().availabilityReadClients() != null
                    ? properties.identity().availabilityReadClients().stream().findFirst().orElse(null)
                    : null;
            if (port > 0 && caller != null) {
                try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
                    var probe = HttpRequest.newBuilder(
                                    URI.create("http://127.0.0.1:" + port + "/internal/inventory/v1/sku-availabilities:batch-get"))
                            .header("Content-Type", "application/json")
                            .header(properties.identity().serviceHeader(), caller)
                            .header("X-Request-Id", "inventory-startup-warmup")
                            .timeout(Duration.ofSeconds(3))
                            .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                            .build();
                    HttpResponse<byte[]> wire = http.send(probe, HttpResponse.BodyHandlers.ofByteArray());
                    if (wire.statusCode() == 200) {
                        objectMapper.readValue(wire.body(), ReadDtos.BatchSkuAvailabilityResponse.class);
                    }
                    readService.evictSkus(List.of(SENTINEL_SKU));
                }
            }
            log.info("Inventory availability read warm-up completed in {} ms",
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        } catch (Exception e) {
            log.warn("Inventory availability read warm-up skipped: {}", e.getMessage());
        }
    }
}
