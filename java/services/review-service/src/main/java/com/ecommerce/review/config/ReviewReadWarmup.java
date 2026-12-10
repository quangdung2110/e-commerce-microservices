package com.ecommerce.review.config;

import com.ecommerce.review.dto.InternalDtos;
import com.ecommerce.review.service.ReviewQueryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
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
 * Primes Jackson serializers, JDBC pool, and the internal PDP summary controller at startup
 * so the first storefront request after rollout does not incur cold JIT/reflection stalls.
 */
@Component
public class ReviewReadWarmup implements ApplicationRunner, ApplicationContextAware {

    private static final Logger log = LoggerFactory.getLogger(ReviewReadWarmup.class);
    private static final String SENTINEL_PRODUCT_ID = "00000000-0000-0000-0000-000000000000";

    private final ReviewQueryService queries;
    private final ObjectMapper objectMapper;
    private final List<String> pdpCallers;
    private ApplicationContext applicationContext;

    public ReviewReadWarmup(ReviewQueryService queries,
                            ObjectMapper objectMapper,
                            @Value("${review.internal.pdp-callers:product-detail-bff}") List<String> pdpCallers) {
        this.queries = queries;
        this.objectMapper = objectMapper;
        this.pdpCallers = pdpCallers;
    }

    @Override
    public void setApplicationContext(ApplicationContext applicationContext) {
        this.applicationContext = applicationContext;
    }

    @Override
    public void run(ApplicationArguments args) {
        long started = System.nanoTime();
        try {
            var summary = queries.pdpSummary(SENTINEL_PRODUCT_ID, 3);
            if (summary != null) {
                objectMapper.readValue(objectMapper.writeValueAsBytes(summary),
                        InternalDtos.ProductReviewPdpSummary.class);
            }
            queries.evictPdpSummary(SENTINEL_PRODUCT_ID);

            int port = applicationContext instanceof WebServerApplicationContext web && web.getWebServer() != null
                    ? web.getWebServer().getPort() : -1;
            String caller = pdpCallers != null && !pdpCallers.isEmpty() ? pdpCallers.get(0) : null;
            if (port > 0 && caller != null) {
                try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
                    var probe = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                                    + "/internal/v1/products/" + SENTINEL_PRODUCT_ID + "/pdp-summary?preview_limit=3"))
                            .header("X-Service-Identity", caller)
                            .header("X-Request-Id", "review-startup-warmup")
                            .timeout(Duration.ofSeconds(3))
                            .GET()
                            .build();
                    HttpResponse<byte[]> wire = http.send(probe, HttpResponse.BodyHandlers.ofByteArray());
                    if (wire.statusCode() == 200) {
                        objectMapper.readValue(wire.body(), InternalDtos.ProductReviewPdpSummary.class);
                    }
                    queries.evictPdpSummary(SENTINEL_PRODUCT_ID);
                }
            }
            log.info("Review PDP read warm-up completed in {} ms",
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        } catch (Exception e) {
            log.warn("Review PDP read warm-up skipped: {}", e.getMessage());
        }
    }
}
