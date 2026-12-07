import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

/**
 * Step 8 live partition expansion & hot-key skew migration drill.
 * Runs inside cp-kafka:7.5.0 via JDK source launcher with Kafka client classpath.
 *
 * Modes:
 *   produce <props> <topic> <startSeq> <count> <keyCount>
 *   consume <props> <topic> <groupId> <expectedNew> <stateFile>
 */
public class PartitionMigrationDrill {

    public static void main(String[] args) throws Exception {
        if (args.length < 4) {
            throw new IllegalArgumentException("Usage: produce|consume ...");
        }
        String mode = args[0];
        Properties base = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(args[1]))) {
            base.load(in);
        }
        String topic = args[2];
        if ("produce".equals(mode)) {
            int startSeq = Integer.parseInt(args[3]);
            int count = Integer.parseInt(args[4]);
            int keyCount = Integer.parseInt(args[5]);
            runProduce(base, topic, startSeq, count, keyCount);
        } else if ("consume".equals(mode)) {
            String groupId = args[3];
            int expectedNew = Integer.parseInt(args[4]);
            Path stateFile = Path.of(args[5]);
            runConsume(base, topic, groupId, expectedNew, stateFile);
        } else {
            throw new IllegalArgumentException("Unknown mode: " + mode);
        }
    }

    /** Deterministic Zipfian-like hot-key schedule: keys 0..2 receive ~45% of traffic. */
    private static String pickKey(int seq, int keyCount) {
        int bucket = seq % 20;
        int id;
        if (bucket < 4) {
            id = 0; // ~20% hot key #0
        } else if (bucket < 7) {
            id = 1; // ~15% hot key #1
        } else if (bucket < 9) {
            id = 2; // ~10% hot key #2
        } else {
            id = 3 + (seq % Math.max(1, keyCount - 3));
        }
        return String.format("sku-%03d", id);
    }

    private static void runProduce(Properties base, String topic, int startSeq, int count, int keyCount) throws Exception {
        Properties props = new Properties();
        props.putAll(base);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
        props.put(ProducerConfig.RETRIES_CONFIG, "10");

        Map<Integer, Integer> perPartition = new TreeMap<>();
        Map<String, Integer> maxRevByKey = new TreeMap<>();
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props)) {
            for (int i = 0; i < count; i++) {
                int seq = startSeq + i;
                String key = pickKey(seq, keyCount);
                String value = key + ":" + seq;
                var meta = producer.send(new ProducerRecord<>(topic, key, value)).get();
                perPartition.merge(meta.partition(), 1, Integer::sum);
                maxRevByKey.merge(key, seq, Math::max);
            }
            producer.flush();
        }
        System.out.println(toJson(perPartition, maxRevByKey, count));
    }

    private static void runConsume(Properties base, String topic, String groupId, int expectedNew, Path stateFile) throws Exception {
        Properties props = new Properties();
        props.putAll(base);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, "250");

        Map<String, Integer> fencedRev = loadState(stateFile);
        Map<Integer, Integer> perPartition = new TreeMap<>();
        Map<Integer, Long> firstOffsetByPartition = new TreeMap<>();
        int received = 0;
        int outOfOrderObserved = 0;

        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(Collections.singletonList(topic));
            long deadline = System.currentTimeMillis() + 45_000L;
            while (received < expectedNew && System.currentTimeMillis() < deadline) {
                ConsumerRecords<String, String> batch = consumer.poll(Duration.ofMillis(500));
                if (batch.isEmpty()) {
                    continue;
                }
                for (ConsumerRecord<String, String> rec : batch) {
                    received++;
                    perPartition.merge(rec.partition(), 1, Integer::sum);
                    firstOffsetByPartition.putIfAbsent(rec.partition(), rec.offset());
                    String[] parts = rec.value().split(":", 2);
                    String key = parts[0];
                    int rev = Integer.parseInt(parts[1]);
                    Integer prev = fencedRev.get(key);
                    if (prev != null && rev < prev) {
                        outOfOrderObserved++;
                    } else {
                        fencedRev.put(key, rev);
                    }
                }
                consumer.commitSync();
            }
            saveState(stateFile, fencedRev);

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("received", received);
            summary.put("expected", expectedNew);
            summary.put("outOfOrderFenced", outOfOrderObserved);
            summary.put("uniqueKeysTracked", fencedRev.size());
            summary.put("perPartition", perPartition);
            summary.put("firstOffsetByPartition", firstOffsetByPartition);
            summary.put("assignedPartitions", consumer.assignment().stream().map(TopicPartition::partition).sorted().toArray());
            System.out.println(mapToJson(summary));
            if (received != expectedNew) {
                System.err.println("Expected " + expectedNew + " records, received " + received);
                System.exit(3);
            }
        }
    }

    private static Map<String, Integer> loadState(Path file) throws Exception {
        Map<String, Integer> state = new TreeMap<>();
        if (Files.exists(file)) {
            for (String line : Files.readAllLines(file)) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) {
                    String[] kv = trimmed.split("=", 2);
                    state.put(kv[0], Integer.parseInt(kv[1]));
                }
            }
        }
        return state;
    }

    private static void saveState(Path file, Map<String, Integer> state) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Integer> e : state.entrySet()) {
            sb.append(e.getKey()).append("=").append(e.getValue()).append("\n");
        }
        Files.writeString(file, sb.toString());
    }

    private static String toJson(Map<Integer, Integer> perPartition, Map<String, Integer> maxRevByKey, int produced) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("produced", produced);
        m.put("perPartition", perPartition);
        m.put("uniqueKeys", maxRevByKey.size());
        return mapToJson(m);
    }

    private static String mapToJson(Map<String, Object> map) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (!first) sb.append(",");
            first = false;
            sb.append("\"").append(e.getKey()).append("\":");
            Object v = e.getValue();
            if (v instanceof Map) {
                Map<?, ?> sub = (Map<?, ?>) v;
                sb.append("{");
                boolean sf = true;
                for (Map.Entry<?, ?> se : sub.entrySet()) {
                    if (!sf) sb.append(",");
                    sf = false;
                    sb.append("\"").append(se.getKey()).append("\":").append(se.getValue());
                }
                sb.append("}");
            } else if (v instanceof Object[]) {
                Object[] arr = (Object[]) v;
                sb.append("[");
                for (int i = 0; i < arr.length; i++) {
                    if (i > 0) sb.append(",");
                    sb.append(arr[i]);
                }
                sb.append("]");
            } else {
                sb.append(v);
            }
        }
        sb.append("}");
        return sb.toString();
    }
}
