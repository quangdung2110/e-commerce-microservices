import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Audit durable delivery evidence and replay bounded source batches; only the verifier advances retention. */
public class InventoryOutboxRecovery {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> TOPICS = Set.of("t.inventory.order.events.v1", "t.inventory.stock.events.v1");
    private static final int MAX_EVENTS = 10_000;
    private static final long MAX_BATCH_BYTES = 16L * 1024 * 1024;

    record Event(long sequence, String id, String topic, String key, String type, String payload) {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("resume-after-history-loss") && args[1].equals("--acknowledge-history-loss")) {
            resumeAfterHistoryLoss();
            return;
        }
        if (args.length < 2 || args.length > 3 || !Set.of("audit", "verify", "replay").contains(args[0])) {
            throw new IllegalArgumentException("Usage: InventoryOutboxRecovery.java audit|verify|replay THROUGH_SEQUENCE [--coordinated-recovery]");
        }
        String mode = args[0];
        long through = Long.parseLong(args[1]);
        if (through < 0) throw new IllegalArgumentException("THROUGH_SEQUENCE must be non-negative");
        if (mode.equals("replay") && (args.length != 3 || !args[2].equals("--coordinated-recovery"))) {
            throw new IllegalArgumentException("Replay requires --coordinated-recovery: freeze source, pause connector and coordinate consumer dedup/order first");
        }
        Properties kafka = new Properties();
        if (mode.equals("replay")) try (var input = Files.newInputStream(Path.of(required("OUTBOX_KAFKA_PROPERTIES")))) { kafka.load(input); }
        try (Connection database = DriverManager.getConnection(required("OUTBOX_JDBC_URL"),
                required("OUTBOX_DB_USER"), required("OUTBOX_DB_PASSWORD"))) {
            // No SQL transaction or source-retention lock spans a broker RPC or wait.
            long verified = watermark(database);
            if (through <= verified) {
                System.out.println("Already verified through " + verified);
                return;
            }
            Map<String, Event> expected = readEvents(database, verified, through);
            if (expected.isEmpty() || expected.values().stream().mapToLong(Event::sequence).max().orElseThrow() != through)
                throw new IllegalArgumentException("THROUGH_SEQUENCE must be a retained committed row in this batch");
            List<Event> unverified = unverified(database, expected);
            System.out.println("Source events=" + expected.size() + "; without durable verification evidence=" + unverified.size());
            if (mode.equals("audit")) return;
            if (mode.equals("replay") && !unverified.isEmpty()) {
                requireVerifierCaughtUp(database, kafka);
                // Refresh evidence after checking catch-up; a live verifier may just have committed it.
                unverified = unverified(database, expected);
                replay(kafka, unverified);
                System.out.println("Replay acknowledged=" + unverified.size() + "; waiting for independent verifier");
            }
            long deadline = System.nanoTime() + Duration.ofSeconds(120).toNanos();
            while (watermark(database) < through) {
                if (System.nanoTime() > deadline) throw new IllegalStateException("Verification not complete; no watermark fabricated. Audit verifier status and retry");
                Thread.sleep(500);
            }
            System.out.println("Durable verifier watermark reached " + through);
        }
    }

    /** Explicit operator action: reposition the scanner, never manufacture event-delivery evidence. */
    private static void resumeAfterHistoryLoss() throws Exception {
        Properties properties = new Properties();
        try (var in = Files.newInputStream(Path.of(required("OUTBOX_KAFKA_PROPERTIES")))) { properties.load(in); }
        properties.put("key.deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        properties.put("value.deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        properties.put("enable.auto.commit", "false");
        properties.put("allow.auto.create.topics", "false");
        properties.put("default.api.timeout.ms", "10000");
        properties.put("request.timeout.ms", "10000");
        Map<TopicPartition,String> ids = new LinkedHashMap<>();
        Map<TopicPartition,Long> starts;
        try (var admin = org.apache.kafka.clients.admin.Admin.create(properties);
             var consumer = new KafkaConsumer<String,String>(properties)) {
            String cluster = admin.describeCluster().clusterId().get(10,TimeUnit.SECONDS);
            admin.describeTopics(TOPICS).allTopicNames().get(10,TimeUnit.SECONDS).forEach((topic,d) ->
                d.partitions().forEach(p -> ids.put(new TopicPartition(topic,p.partition()),cluster+"/"+d.topicId())));
            starts=consumer.beginningOffsets(ids.keySet());
        }
        try (var db=DriverManager.getConnection(required("OUTBOX_JDBC_URL"),required("OUTBOX_DB_USER"),required("OUTBOX_DB_PASSWORD"))) {
            db.setAutoCommit(false);
            try (var s=db.createStatement()) {
                s.execute("SET LOCAL lock_timeout='3s'"); s.execute("SET LOCAL statement_timeout='10s'");
                try (var r=s.executeQuery("SELECT expires_at<=clock_timestamp() FROM worker_lease WHERE lease_name='outbox-verifier' FOR UPDATE")) {
                    if (!r.next() || !r.getBoolean(1)) throw new IllegalStateException("Stop verifier instances and wait for lease expiry before acknowledging history loss");
                }
                s.executeUpdate("UPDATE worker_lease SET holder=NULL,fencing_token=fencing_token+1 WHERE lease_name='outbox-verifier'");
                s.executeUpdate("DELETE FROM outbox_verification_checkpoint");
            }
            try (var s=db.prepareStatement("INSERT INTO outbox_verification_checkpoint(topic,partition_id,topic_id,next_offset,bootstrap_offset) VALUES (?,?,?,?,?)")) {
                for(var p:ids.keySet()) {
                    s.setString(1,p.topic()); s.setInt(2,p.partition()); s.setString(3,ids.get(p));
                    s.setLong(4,starts.get(p)); s.setLong(5,starts.get(p)); s.addBatch();
                }
                s.executeBatch();
            }
            try(var s=db.createStatement()) {
                s.executeUpdate("UPDATE outbox_verification_status SET last_success_at=NULL,failure_kind='history_loss_acknowledged',history_resets=history_resets+1,last_history_reset_at=clock_timestamp(),bootstrap_through_sequence=coalesce((SELECT max(sequence) FROM published_event),0),updated_at=clock_timestamp() WHERE id=1");
            }
            db.commit();
        }
        System.out.println("History loss acknowledged; scanner restarts at earliest retained offsets. Evidence and watermark unchanged. Restart verifier, let it catch up, then audit unresolved source events.");
    }

    private static long watermark(Connection database) throws Exception {
        try (var s = database.createStatement(); var r = s.executeQuery("SELECT kafka_verified_sequence FROM export_retention WHERE id=1")) {
            if (!r.next()) throw new IllegalStateException("Missing export_retention singleton");
            return r.getLong(1);
        }
    }

    private static List<Event> unverified(Connection database, Map<String, Event> expected) throws Exception {
        List<Event> result = new ArrayList<>();
        long from = expected.values().stream().mapToLong(Event::sequence).min().orElseThrow();
        long through = expected.values().stream().mapToLong(Event::sequence).max().orElseThrow();
        try (var s = database.prepareStatement("""
            SELECT p.event_id::text FROM published_event p
            LEFT JOIN outbox_verification_evidence e USING(sequence)
            WHERE p.sequence>=? AND p.sequence<=? AND e.sequence IS NULL
              AND p.sequence>(SELECT kafka_verified_sequence FROM export_retention WHERE id=1)
            ORDER BY p.sequence
            """)) {
            s.setLong(1,from); s.setLong(2,through);
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    Event event = expected.get(r.getString(1));
                    if (event == null) throw new IllegalStateException("Source identity changed during audit");
                    result.add(event);
                }
            }
        }
        return result;
    }

    private static void requireVerifierCaughtUp(Connection database, Properties base) throws Exception {
        Properties properties = new Properties(); properties.putAll(base);
        properties.put("key.deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        properties.put("value.deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        properties.put("enable.auto.commit", "false");
        properties.put("isolation.level", "read_committed");
        properties.put("allow.auto.create.topics", "false");
        properties.put("default.api.timeout.ms", "10000");
        properties.put("request.timeout.ms", "10000");
        try (var admin = org.apache.kafka.clients.admin.Admin.create(properties);
             KafkaConsumer<String,String> consumer = new KafkaConsumer<>(properties)) {
            var descriptions = admin.describeTopics(TOPICS).allTopicNames().get(10, TimeUnit.SECONDS);
            String cluster = admin.describeCluster().clusterId().get(10, TimeUnit.SECONDS);
            Map<TopicPartition,String> ids = new LinkedHashMap<>();
            descriptions.forEach((topic, d) -> d.partitions().forEach(p -> ids.put(new TopicPartition(topic,p.partition()), cluster+"/"+d.topicId())));
            var ends = consumer.endOffsets(ids.keySet());
            try (var s = database.createStatement(); var r = s.executeQuery("SELECT last_success_at>clock_timestamp()-interval '30 seconds' AND failure_kind IS NULL FROM outbox_verification_status WHERE id=1")) {
                if (!r.next() || !r.getBoolean(1)) throw new IllegalStateException("Verifier not healthy; do not replay based on verifier lag");
            }
            try (var s = database.prepareStatement("SELECT topic_id,next_offset FROM outbox_verification_checkpoint WHERE topic=? AND partition_id=?")) {
                for (var p : ids.keySet()) {
                    s.setString(1,p.topic()); s.setInt(2,p.partition());
                    try (var r = s.executeQuery()) {
                        if (!r.next() || !r.getString(1).equals(ids.get(p)) || r.getLong(2)<ends.get(p))
                            throw new IllegalStateException("Verifier has not caught up with Kafka snapshot; wait before replay");
                    }
                }
            }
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

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing environment variable " + name);
        }
        return value;
    }
}
