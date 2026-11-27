import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Headers;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Verify a bounded, complete Inventory outbox prefix against Kafka before permitting retention. */
public class InventoryOutboxRecovery {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> TOPICS = Set.of("t.inventory.order.events.v1", "t.inventory.stock.events.v1");
    private static final int MAX_EVENTS = 10_000;
    private static final long MAX_BATCH_BYTES = 16L * 1024 * 1024;

    record Event(long sequence, String id, String topic, String key, String type, String payload) {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !Set.of("audit", "verify", "replay").contains(args[0])) {
            throw new IllegalArgumentException("Usage: InventoryOutboxRecovery.java audit|verify|replay THROUGH_SEQUENCE");
        }
        String mode = args[0];
        long through = Long.parseLong(args[1]);
        if (through < 0) {
            throw new IllegalArgumentException("THROUGH_SEQUENCE must be non-negative");
        }
        Properties kafka = new Properties();
        try (var input = Files.newInputStream(Path.of(required("OUTBOX_KAFKA_PROPERTIES")))) {
            kafka.load(input);
        }
        try (Connection database = DriverManager.getConnection(required("OUTBOX_JDBC_URL"),
                required("OUTBOX_DB_USER"), required("OUTBOX_DB_PASSWORD"))) {
            database.setAutoCommit(false);
            database.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            try (var statement = database.createStatement()) {
                statement.execute("SET LOCAL lock_timeout = '5s'");
                statement.execute("SET LOCAL statement_timeout = '15s'");
            }
            long verified;
            try (var statement = database.createStatement(); var rows = statement.executeQuery(
                    "SELECT kafka_verified_sequence FROM export_retention WHERE id = 1 FOR UPDATE")) {
                if (!rows.next()) {
                    throw new IllegalStateException("Missing export_retention singleton");
                }
                verified = rows.getLong(1);
            }
            if (through <= verified) {
                System.out.println("Requested prefix already verified through " + verified);
                database.rollback();
                return;
            }
            Map<String, Event> expected = readEvents(database, verified, through);
            if (expected.isEmpty()) {
                throw new IllegalArgumentException("Choose a committed sequence present in published_event");
            }
            long last = expected.values().stream().mapToLong(Event::sequence).max().orElseThrow();
            if (last != through) {
                throw new IllegalArgumentException("THROUGH_SEQUENCE must be the last committed row in this batch");
            }
            Set<String> found = scanKafka(kafka, expected);
            List<Event> missing = expected.values().stream().filter(event -> !found.contains(event.id())).toList();
            System.out.println("Checked " + expected.size() + " events after " + verified
                    + " through " + through + "; missing=" + missing.size());
            if (mode.equals("audit")) {
                database.rollback();
                return;
            }
            if (!missing.isEmpty()) {
                if (!mode.equals("replay")) {
                    throw new IllegalStateException("Missing events; watermark unchanged. Audit and replay this prefix");
                }
                replay(kafka, missing);
                // Verify the broker-visible representation, including headers, after acknowledgement.
                if (scanKafka(kafka, expected).size() != expected.size()) {
                    throw new IllegalStateException("Replay verification incomplete; watermark unchanged");
                }
            }
            try (var statement = database.prepareStatement(
                    "UPDATE export_retention SET kafka_verified_sequence = ? WHERE id = 1")) {
                statement.setLong(1, through);
                statement.executeUpdate();
            }
            database.commit();
            System.out.println("Kafka-verified retention watermark committed through " + through);
        }
    }

    private static Map<String, Event> readEvents(Connection database, long after, long through) throws Exception {
        // Bound bytes before fetching payloads: a record count alone cannot bound recovery heap usage.
        try (var statement = database.prepareStatement("""
                SELECT count(*), coalesce(sum(octet_length(payload::text)), 0) FROM (
                    SELECT payload FROM published_event WHERE sequence > ? AND sequence <= ?
                    ORDER BY sequence LIMIT ?
                ) batch
                """)) {
            statement.setLong(1, after);
            statement.setLong(2, through);
            statement.setInt(3, MAX_EVENTS + 1);
            try (var rows = statement.executeQuery()) {
                rows.next();
                if (rows.getLong(1) > MAX_EVENTS || rows.getLong(2) > MAX_BATCH_BYTES) {
                    throw new IllegalArgumentException("Batch exceeds 10000 events or 16 MiB; choose a lower sequence");
                }
            }
        }
        Map<String, Event> events = new LinkedHashMap<>();
        try (var statement = database.prepareStatement("""
                SELECT sequence, event_id::text, topic, message_key, event_type, payload::text
                FROM published_event WHERE sequence > ? AND sequence <= ? ORDER BY sequence LIMIT ?
                """)) {
            statement.setLong(1, after);
            statement.setLong(2, through);
            statement.setInt(3, MAX_EVENTS + 1);
            statement.setFetchSize(16);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    Event event = new Event(rows.getLong(1), rows.getString(2), rows.getString(3),
                            rows.getString(4), rows.getString(5), rows.getString(6));
                    if (!TOPICS.contains(event.topic())) {
                        throw new IllegalStateException("Unexpected Inventory topic; watermark unchanged");
                    }
                    JsonNode payload = JSON.readTree(event.payload());
                    if (!event.id().equals(payload.path("id").asText())
                            || event.sequence() != payload.path("sequence").asLong(-1)
                            || !event.type().equals(payload.path("type").asText())) {
                        throw new IllegalStateException("Outbox identity/sequence/type mismatch; watermark unchanged");
                    }
                    events.put(event.id(), event);
                }
            }
        }
        if (events.size() > MAX_EVENTS) {
            throw new IllegalArgumentException("At most 10000 events per batch; choose a lower committed sequence");
        }
        return events;
    }

    private static Set<String> scanKafka(Properties base, Map<String, Event> expected) throws Exception {
        Properties properties = new Properties();
        properties.putAll(base);
        properties.put("key.deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        properties.put("value.deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        properties.put("enable.auto.commit", "false");
        properties.put("auto.offset.reset", "none");
        properties.put("isolation.level", "read_committed");
        properties.put("default.api.timeout.ms", "30000");
        properties.put("allow.auto.create.topics", "false");
        Set<String> found = new HashSet<>();
        long deadline = System.nanoTime() + Duration.ofMinutes(10).toNanos();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(properties)) {
            List<TopicPartition> partitions = new ArrayList<>();
            for (String topic : expected.values().stream().map(Event::topic).distinct().toList()) {
                for (var partition : consumer.partitionsFor(topic)) {
                    partitions.add(new TopicPartition(topic, partition.partition()));
                }
            }
            if (partitions.isEmpty()) {
                throw new IllegalStateException("Kafka returned no partitions");
            }
            consumer.assign(partitions);
            Map<TopicPartition, Long> ends = consumer.endOffsets(partitions);
            Map<TopicPartition, Long> starts = consumer.beginningOffsets(partitions);
            starts.forEach(consumer::seek);
            Set<TopicPartition> pending = new HashSet<>(partitions);
            while (!pending.isEmpty()) {
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException("Kafka scan timed out; watermark unchanged");
                }
                for (var record : consumer.poll(Duration.ofMillis(500))) {
                    TopicPartition partition = new TopicPartition(record.topic(), record.partition());
                    if (record.offset() >= ends.get(partition) || record.value() == null) {
                        continue;
                    }
                    JsonNode payload = JSON.readTree(record.value());
                    Event event = expected.get(payload.path("id").asText());
                    if (event == null) {
                        continue;
                    }
                    if (!event.topic().equals(record.topic()) || !event.key().equals(record.key())
                            || !JSON.readTree(event.payload()).equals(payload)
                            || !event.id().equals(header(record.headers(), "id"))
                            || !event.type().equals(header(record.headers(), "ce_type"))
                            || !Long.toString(event.sequence()).equals(header(record.headers(), "ce_sequence"))) {
                        throw new IllegalStateException("Kafka event conflicts with original " + event.id());
                    }
                    found.add(event.id());
                }
                for (var iterator = pending.iterator(); iterator.hasNext();) {
                    TopicPartition partition = iterator.next();
                    if (consumer.position(partition) >= ends.get(partition)) {
                        iterator.remove();
                        consumer.pause(List.of(partition));
                    }
                }
            }
            // A concurrent retention deletion must fail the scan rather than become proof of completeness.
            Map<TopicPartition, Long> currentStarts = consumer.beginningOffsets(partitions);
            for (TopicPartition partition : partitions) {
                if (currentStarts.get(partition) > starts.get(partition)) {
                    throw new IllegalStateException("Kafka retention advanced during scan; retry the batch");
                }
            }
        }
        return found;
    }

    private static void replay(Properties base, List<Event> events) throws Exception {
        Properties properties = new Properties();
        properties.putAll(base);
        properties.put("key.serializer", "org.apache.kafka.common.serialization.StringSerializer");
        properties.put("value.serializer", "org.apache.kafka.common.serialization.StringSerializer");
        properties.put("acks", "all");
        properties.put("enable.idempotence", "true");
        properties.put("delivery.timeout.ms", "120000");
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(properties)) {
            for (Event event : events) {
                // Retention uses a fresh transport timestamp; the original business time stays in the payload.
                ProducerRecord<String, String> record = new ProducerRecord<>(event.topic(), event.key(), event.payload());
                record.headers().add("id", event.id().getBytes(StandardCharsets.UTF_8));
                record.headers().add("ce_type", event.type().getBytes(StandardCharsets.UTF_8));
                record.headers().add("ce_sequence", Long.toString(event.sequence()).getBytes(StandardCharsets.UTF_8));
                producer.send(record).get(130, TimeUnit.SECONDS);
            }
        }
    }

    private static String header(Headers headers, String name) {
        var header = headers.lastHeader(name);
        return header == null || header.value() == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing environment variable " + name);
        }
        return value;
    }
}
