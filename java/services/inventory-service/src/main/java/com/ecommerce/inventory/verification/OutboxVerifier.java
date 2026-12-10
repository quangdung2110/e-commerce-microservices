package com.ecommerce.inventory.verification;

import com.ecommerce.inventory.config.PoolContext;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** One fenced owner manually assigns all Inventory partitions; replicas are standbys, not group members. */
@Component
public class OutboxVerifier {
    private static final Logger log = LoggerFactory.getLogger(OutboxVerifier.class);
    private final VerificationStore store;
    private final boolean enabled;
    private final Properties properties;
    private final String owner = UUID.randomUUID().toString();
    private final AtomicLong lag = new AtomicLong();
    private final MeterRegistry meters;
    private volatile boolean running;
    private volatile KafkaConsumer<String, String> consumer;
    private Thread thread;

    public OutboxVerifier(VerificationStore store, JdbcTemplate jdbc, MeterRegistry meters, Environment env,
                          @Value("${inventory.outbox.verifier.enabled:false}") boolean enabled) throws Exception {
        this.store = store;
        this.enabled = enabled;
        this.meters = meters;
        this.properties = connectionProperties(env);
        meters.gauge("inventory_outbox_verifier_enabled", enabled ? 1 : 0);
        meters.gauge("inventory_outbox_verifier_lag_records", lag);
        meters.gauge("inventory_outbox_verifier_bootstrap_gaps", jdbc, db -> PoolContext.useWorker(() -> db.queryForObject(
            """
            SELECT count(*) FROM outbox_verification_checkpoint WHERE bootstrap_offset>0
              AND (SELECT kafka_verified_sequence FROM export_retention WHERE id=1)
                < (SELECT bootstrap_through_sequence FROM outbox_verification_status WHERE id=1)
            """, Double.class)));
        meters.gauge("inventory_outbox_verifier_success_age_seconds", jdbc, db -> PoolContext.useWorker(() -> {
            Double age = db.queryForObject("SELECT coalesce(extract(epoch FROM clock_timestamp()-last_success_at),-1) FROM outbox_verification_status WHERE id=1", Double.class);
            return age == null ? -1 : age;
        }));
        meters.gauge("inventory_outbox_verifier_failed", jdbc, db -> PoolContext.useWorker(() -> Boolean.TRUE.equals(db.queryForObject(
            "SELECT failure_kind IS NOT NULL FROM outbox_verification_status WHERE id=1", Boolean.class)) ? 1 : 0));
    }

    static Properties connectionProperties(Environment env) throws Exception {
        Properties properties = new Properties();
        String file = env.getProperty("inventory.outbox.verifier.kafka-properties", "");
        if (!file.isBlank()) try (var in = Files.newInputStream(Path.of(file))) { properties.load(in); }
        properties.putIfAbsent("bootstrap.servers", env.getProperty("spring.kafka.bootstrap-servers", "localhost:29092"));
        for (String key : List.of("security.protocol", "sasl.mechanism", "sasl.jaas.config")) {
            String value = env.getProperty("spring.kafka.properties." + key);
            if (value != null) properties.putIfAbsent(key, value);
        }
        String protocol = env.getProperty("spring.kafka.security.protocol");
        if (protocol != null) properties.putIfAbsent("security.protocol", protocol);
        properties.put("key.deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        properties.put("value.deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        properties.put("enable.auto.commit", "false");
        properties.put("auto.offset.reset", "none");
        properties.put("isolation.level", "read_committed");
        properties.put("allow.auto.create.topics", "false");
        properties.put("max.poll.records", "500");
        properties.put("fetch.max.bytes", "8388608");
        properties.put("max.partition.fetch.bytes", "1048576");
        properties.put("default.api.timeout.ms", "10000");
        properties.put("request.timeout.ms", "10000");
        properties.put("client.id", "inventory-outbox-verifier");
        return properties;
    }

    @PostConstruct
    public void start() {
        if (!enabled) return;
        running = true;
        thread = Thread.ofPlatform().name("inventory-outbox-verifier").daemon(true).start(this::run);
    }

    private void run() {
        while (running) {
            Long token = null;
            try {
                token = PoolContext.useWorker(() -> store.acquire(owner));
                if (token == null) { lag.set(0); pause(); continue; }
                session(token);
            } catch (Exception e) {
                if (running) {
                    log.warn("Outbox verification stopped; checkpoints preserved", e);
                    meters.counter("inventory_outbox_verifier_errors_total").increment();
                    if (token != null) {
                        final long failedToken = token;
                        try { PoolContext.useWorker(() -> store.failure(owner, failedToken, "verification_failed")); }
                        catch (RuntimeException lost) { log.debug("Could not report after lease loss", lost); }
                    }
                    pause();
                }
            }
        }
    }

    private void session(long token) throws Exception {
        try (Admin admin = Admin.create(properties); KafkaConsumer<String, String> kafka = new KafkaConsumer<>(properties)) {
            consumer = kafka;
            Map<TopicPartition, String> ids = identities(admin);
            if (ids.isEmpty()) throw new IllegalStateException("No Inventory partitions");
            kafka.assign(ids.keySet());
            Map<TopicPartition, Long> starts = kafka.beginningOffsets(ids.keySet());
            Map<TopicPartition, Long> ends = kafka.endOffsets(ids.keySet());
            var saved = PoolContext.useWorker(store::checkpoints);
            if (!ids.keySet().containsAll(saved.keySet())) throw new IllegalStateException("Saved partition disappeared");
            for (var p : ids.keySet()) {
                var checkpoint = saved.get(p);
                if (checkpoint != null && !checkpoint.topicId().equals(ids.get(p))) throw new IllegalStateException("Kafka topic identity changed");
                long offset = checkpoint == null ? starts.get(p) : checkpoint.nextOffset();
                requireAvailable(offset, starts.get(p), ends.get(p));
                kafka.seek(p, offset);
            }
            PoolContext.useWorker(() -> store.initialize(owner, token, ids, starts));
            long refreshAt = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            long lastCommit = 0;
            long lastOffsetCheck = 0;
            Map<TopicPartition, Long> end = ends;
            while (running) {
                long now = System.nanoTime();
                if (now >= refreshAt) {
                    var currentIds = identities(admin);
                    for (var p : ids.keySet()) {
                        if (!ids.get(p).equals(currentIds.get(p))) throw new IllegalStateException("Kafka topic identity or partition set changed");
                    }
                    // Reassign from durable checkpoints only when new partitions actually appear.
                    if (!currentIds.keySet().equals(ids.keySet())) return;
                    refreshAt = now + Duration.ofSeconds(20).toNanos();
                }
                Map<TopicPartition, Long> before = positions(kafka);
                var polled = kafka.poll(Duration.ofSeconds(1));
                List<org.apache.kafka.clients.consumer.ConsumerRecord<String, String>> records = new ArrayList<>();
                polled.forEach(records::add);
                boolean checkOffsets = !records.isEmpty() || now - lastOffsetCheck >= Duration.ofSeconds(5).toNanos();
                if (checkOffsets) {
                    // Never silently reset if retention overtakes the saved position.
                    var beginning = kafka.beginningOffsets(ids.keySet());
                    end = kafka.endOffsets(ids.keySet());
                    final Map<TopicPartition, Long> currentEnd = end;
                    before.forEach((p, n) -> requireAvailable(n, beginning.get(p), currentEnd.get(p)));
                    lastOffsetCheck = System.nanoTime();
                }
                if (!records.isEmpty() || System.nanoTime() - lastCommit > Duration.ofSeconds(5).toNanos()) {
                    var next = positions(kafka);
                    boolean more = PoolContext.useWorker(() -> store.accept(owner, token, records, next));
                    // A repaired early hole can release a large prefix. Drain in short transactions,
                    // without waiting five seconds between already-proven batches.
                    int drains = 0;
                    while (more && running && drains++ < 20) {
                        more = PoolContext.useWorker(() -> store.accept(owner, token, List.of(), next));
                    }
                    meters.counter("inventory_outbox_verifier_records_total").increment(records.size());
                    final Map<TopicPartition, Long> latestEnd = end;
                    lag.set(next.entrySet().stream().mapToLong(e -> Math.max(0, latestEnd.get(e.getKey())-e.getValue())).sum());
                    lastCommit = System.nanoTime();
                }
            }
        } finally { consumer = null; }
    }

    private Map<TopicPartition, String> identities(Admin admin) throws Exception {
        var descriptions = admin.describeTopics(VerificationStore.TOPICS).allTopicNames().get(10, TimeUnit.SECONDS);
        String clusterId = admin.describeCluster().clusterId().get(10, TimeUnit.SECONDS);
        Map<TopicPartition, String> ids = new HashMap<>();
        descriptions.forEach((topic, description) -> description.partitions().forEach(p ->
            ids.put(new TopicPartition(topic, p.partition()), clusterId + "/" + description.topicId())));
        return ids;
    }

    public static void requireAvailable(long offset, long start, long end) {
        if (offset < start || offset > end) throw new IllegalStateException("Kafka checkpoint is outside retained log; operator recovery required");
    }

    private Map<TopicPartition, Long> positions(KafkaConsumer<String, String> kafka) {
        Map<TopicPartition, Long> result = new HashMap<>();
        kafka.assignment().forEach(p -> result.put(p, kafka.position(p)));
        return result;
    }

    private void pause() {
        try { Thread.sleep(3000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    @PreDestroy
    public void stop() throws InterruptedException {
        running = false;
        var current = consumer;
        if (current != null) current.wakeup();
        if (thread != null) {
            thread.interrupt(); thread.join(15000);
            if (!thread.isAlive()) store.release(owner);
        }
    }
}
