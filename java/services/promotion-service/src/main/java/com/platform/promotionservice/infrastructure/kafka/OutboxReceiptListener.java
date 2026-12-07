package com.platform.promotionservice.infrastructure.kafka;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.backoff.FixedBackOff;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Records broker delivery before the observer's Kafka offsets become committable. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "promotion.outbox-receipts.enabled", matchIfMissing = true)
public class OutboxReceiptListener {
    static final String TOPIC = "t.promotion.markdown.events";
    private static final Logger log = LoggerFactory.getLogger(OutboxReceiptListener.class);

    private final ObjectMapper json;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public OutboxReceiptListener(ObjectMapper json, JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.json = json;
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Bean
    static ConcurrentKafkaListenerContainerFactory<String, String> outboxReceiptListenerContainerFactory(
            KafkaProperties kafkaProperties) {
        var config = kafkaProperties.buildConsumerProperties();
        config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        config.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        config.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 200);
        var factory = new ConcurrentKafkaListenerContainerFactory<String, String>();
        factory.setConsumerFactory(new DefaultKafkaConsumerFactory<>(config));
        factory.setBatchListener(true);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.BATCH);
        factory.setCommonErrorHandler(new DefaultErrorHandler(new FixedBackOff(2_000, FixedBackOff.UNLIMITED_ATTEMPTS)));
        return factory;
    }

    @KafkaListener(topics = TOPIC, groupId = "promotion-outbox-receipts",
            containerFactory = "outboxReceiptListenerContainerFactory",
            autoStartup = "${spring.kafka.listener.auto-startup:true}")
    public void observe(List<ConsumerRecord<String, String>> records) {
        var observations = new ArrayList<Observation>(records.size());
        for (var record : records) {
            if (!TOPIC.equals(record.topic()) || record.key() == null || record.value() == null) {
                continue;
            }
            try {
                JsonNode event = json.readTree(record.value());
                if (event != null && "/services/promotion".equals(event.path("source").asText())) {
                    observations.add(new Observation(UUID.fromString(event.path("id").asText()), record));
                }
            } catch (JsonProcessingException | IllegalArgumentException malformed) {
                log.warn("Ignoring malformed outbox record at {}-{} offset {}", record.topic(),
                        record.partition(), record.offset());
            }
        }
        if (observations.isEmpty()) {
            return;
        }
        // EventRouter omits null object fields on the wire. Preserve key and payload checks.
        transactions.executeWithoutResult(status -> jdbc.batchUpdate("""
                INSERT INTO public.outbox_delivery_receipts(event_id,kafka_topic,kafka_partition,kafka_offset)
                SELECT event_id, ?, ?, ? FROM public.promotion_outbox_events
                 WHERE event_id=? AND partition_key=?
                   AND jsonb_strip_nulls(payload)=jsonb_strip_nulls(CAST(? AS jsonb))
                 FOR KEY SHARE
                ON CONFLICT (event_id) DO NOTHING
                """, observations, observations.size(), (ps, observation) -> {
                    var record = observation.record();
                    ps.setString(1, record.topic());
                    ps.setInt(2, record.partition());
                    ps.setLong(3, record.offset());
                    ps.setObject(4, observation.eventId());
                    ps.setString(5, record.key());
                    ps.setString(6, record.value());
                }));
    }

    private record Observation(UUID eventId, ConsumerRecord<String, String> record) {}
}
