package com.platform.paymentservice.adapter.out.kafka;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.paymentservice.application.port.out.VerifiedWebhook;
import com.platform.paymentservice.application.port.out.VerifiedWebhookPublisherPort;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
public final class KafkaVerifiedWebhookPublisher implements VerifiedWebhookPublisherPort {
    private static final String EVENT_TYPE = "com.ecommerce.payment.stripe-webhook.received.v1";
    private static final String SOURCE = "/services/payment/webhook-ingress";
    private static final String DATA_SCHEMA =
            "/contracts/events/payment/internal/v1/schemas/stripe-webhook-received.schema.json";
    private static final String TOPIC = "t.payment.webhooks.raw";
    static final Duration DEFAULT_PUBLISH_TIMEOUT = Duration.ofSeconds(3);

    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper json;
    private final Duration publishTimeout;
    private final MeterRegistry meters;

    public KafkaVerifiedWebhookPublisher(KafkaTemplate<String, String> kafka, ObjectMapper json) {
        this(kafka, json, DEFAULT_PUBLISH_TIMEOUT, (MeterRegistry) null);
    }

    public KafkaVerifiedWebhookPublisher(KafkaTemplate<String, String> kafka, ObjectMapper json,
                                         Duration publishTimeout, MeterRegistry meters) {
        this.kafka = Objects.requireNonNull(kafka);
        this.json = Objects.requireNonNull(json);
        Objects.requireNonNull(publishTimeout);
        if (publishTimeout.isZero() || publishTimeout.isNegative()) {
            throw new IllegalArgumentException("verified webhook Kafka publish timeout must be positive");
        }
        this.publishTimeout = publishTimeout;
        this.meters = meters;
    }

    @Autowired
    public KafkaVerifiedWebhookPublisher(
            KafkaTemplate<String, String> kafka,
            ObjectMapper json,
            @Value("${payment.webhook.kafka-publish-timeout:PT3S}") Duration publishTimeout,
            ObjectProvider<MeterRegistry> meterRegistry) {
        this(kafka, json, publishTimeout, meterRegistry.getIfAvailable());
    }

    @Override
    public void publish(Message message) {
        VerifiedWebhook webhook = message.webhook();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("provider", "STRIPE");
        data.put("stripe_event_id", webhook.stripeEventId());
        data.put("event_type", webhook.eventType());
        data.put("event_created_at", webhook.eventCreatedAt());
        data.put("api_version", webhook.apiVersion());
        data.put("livemode", webhook.livemode());
        data.put("received_at", message.receivedAt());
        data.put("verified_at", message.verifiedAt());
        data.put("signing_secret_id", webhook.signingSecretId());
        data.put("raw_body_base64", message.rawBodyBase64());
        data.put("raw_body_sha256", message.rawBodySha256());
        data.put("stripe_signature", message.stripeSignature());

        Map<String, Object> cloudEvent = new LinkedHashMap<>();
        cloudEvent.put("specversion", "1.0");
        cloudEvent.put("id", message.id());
        cloudEvent.put("source", SOURCE);
        cloudEvent.put("subject", "stripe-events/" + webhook.stripeEventId());
        cloudEvent.put("type", EVENT_TYPE);
        cloudEvent.put("time", message.time());
        cloudEvent.put("datacontenttype", "application/json");
        cloudEvent.put("dataschema", DATA_SCHEMA);
        cloudEvent.put("data", data);

        long startedNanos = System.nanoTime();
        String outcome = "ok";
        try {
            String value = json.writeValueAsString(cloudEvent);
            kafka.send(TOPIC, "STRIPE:" + webhook.stripeEventId(), value)
                    .get(publishTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException timedOut) {
            outcome = "timeout";
            throw new IllegalStateException(
                    "verified webhook Kafka acknowledgement timed out after " + publishTimeout.toMillis() + "ms",
                    timedOut);
        } catch (JsonProcessingException | ExecutionException | RuntimeException failure) {
            outcome = "error";
            throw new IllegalStateException("verified webhook Kafka acknowledgement failed", failure);
        } catch (InterruptedException interrupted) {
            outcome = "interrupted";
            Thread.currentThread().interrupt();
            throw new IllegalStateException("verified webhook Kafka acknowledgement interrupted", interrupted);
        } finally {
            if (meters != null) {
                Timer.builder("payment.webhook.ingress.publish")
                        .tag("outcome", outcome)
                        .register(meters)
                        .record(System.nanoTime() - startedNanos, TimeUnit.NANOSECONDS);
            }
        }
    }
}
