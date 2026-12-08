import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.ConsumerGroupDescription;
import org.apache.kafka.clients.admin.MemberDescription;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.TopicPartitionInfo;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * Step 9 Kafka client helper running inside cp-kafka:7.5.0 (Java 11 compatible).
 *
 * Modes:
 *   produce-batch <props> <topic>   (reads TAB-separated "key\tvalue" lines from stdin, prints JSON stats)
 *   group-lag <props> <group1,group2,...> (prints JSON committed/end/lag per partition + URP count)
 *   dump-topic <props> <topic> <maxWaitMs> (reads all records currently in topic from earliest, prints JSON summary)
 */
public class Step9KafkaDriver {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            throw new IllegalArgumentException("Usage: produce-batch|group-lag|dump-topic <props> ...");
        }
        String mode = args[0];
        Properties base = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(args[1]))) {
            base.load(in);
        }
        if ("produce-batch".equals(mode)) {
            produceBatch(base, args[2]);
        } else if ("group-lag".equals(mode)) {
            groupLag(base, Arrays.asList(args[2].split(",")));
        } else if ("dump-topic".equals(mode)) {
            dumpTopic(base, args[2], args.length > 3 ? Long.parseLong(args[3]) : 3000L);
        } else {
            throw new IllegalArgumentException("Unknown mode: " + mode);
        }
    }

    private static void produceBatch(Properties base, String topic) throws Exception {
        Properties props = new Properties();
        props.putAll(base);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
        props.put(ProducerConfig.RETRIES_CONFIG, "10");
        props.put(ProducerConfig.LINGER_MS_CONFIG, "5");
        props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, "15000");
        props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, "30000");

        List<String[]> lines = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) continue;
                int tab = line.indexOf('\t');
                if (tab < 0) {
                    lines.add(new String[]{"", line});
                } else {
                    lines.add(new String[]{line.substring(0, tab), line.substring(tab + 1)});
                }
            }
        }

        List<Double> latenciesMs = new ArrayList<>(lines.size());
        Map<Integer, Integer> perPartition = new TreeMap<>();
        int errors = 0;
        long startAll = System.nanoTime();
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props)) {
            for (String[] kv : lines) {
                long t0 = System.nanoTime();
                try {
                    var meta = producer.send(new ProducerRecord<>(topic, kv[0].isEmpty() ? null : kv[0], kv[1])).get();
                    latenciesMs.add((System.nanoTime() - t0) / 1e6);
                    perPartition.merge(meta.partition(), 1, Integer::sum);
                } catch (Exception e) {
                    errors++;
                }
            }
            producer.flush();
        }
        double elapsedMs = (System.nanoTime() - startAll) / 1e6;
        Collections.sort(latenciesMs);
        double p50 = percentile(latenciesMs, 0.50);
        double p95 = percentile(latenciesMs, 0.95);
        double p99 = percentile(latenciesMs, 0.99);

        StringBuilder sb = new StringBuilder("{");
        sb.append("\"topic\":").append(q(topic))
          .append(",\"sent\":").append(lines.size() - errors)
          .append(",\"errors\":").append(errors)
          .append(",\"elapsedMs\":").append(round2(elapsedMs))
          .append(",\"ackP50Ms\":").append(round2(p50))
          .append(",\"ackP95Ms\":").append(round2(p95))
          .append(",\"ackP99Ms\":").append(round2(p99))
          .append(",\"perPartition\":{");
        boolean first = true;
        for (Map.Entry<Integer, Integer> e : perPartition.entrySet()) {
            if (!first) sb.append(",");
            first = false;
            sb.append("\"").append(e.getKey()).append("\":").append(e.getValue());
        }
        sb.append("}}");
        System.out.println(sb.toString());
    }

    private static void groupLag(Properties base, List<String> groups) throws Exception {
        try (Admin admin = Admin.create(base)) {
            var names = admin.listTopics().names().get(15, TimeUnit.SECONDS);
            Map<String, TopicDescription> descs = admin.describeTopics(names).allTopicNames().get(15, TimeUnit.SECONDS);
            int urp = 0;
            int totalPartitions = 0;
            List<TopicPartition> allTps = new ArrayList<>();
            for (TopicDescription d : descs.values()) {
                for (TopicPartitionInfo p : d.partitions()) {
                    totalPartitions++;
                    if (p.isr().size() < p.replicas().size()) {
                        urp++;
                    }
                    allTps.add(new TopicPartition(d.name(), p.partition()));
                }
            }

            Properties cProps = new Properties();
            cProps.putAll(base);
            cProps.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
            cProps.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
            Map<TopicPartition, Long> endOffsets;
            Map<TopicPartition, Long> beginOffsets;
            try (KafkaConsumer<String, String> c = new KafkaConsumer<>(cProps)) {
                endOffsets = c.endOffsets(allTps, Duration.ofSeconds(15));
                beginOffsets = c.beginningOffsets(allTps, Duration.ofSeconds(15));
            }

            List<String> cleanGroups = new ArrayList<>();
            for (String g : groups) {
                String t = g.trim();
                if (!t.isEmpty()) cleanGroups.add(t);
            }
            Map<String, ConsumerGroupDescription> groupDescs =
                    admin.describeConsumerGroups(cleanGroups).all().get(15, TimeUnit.SECONDS);

            StringBuilder sb = new StringBuilder("{");
            sb.append("\"underReplicatedPartitions\":").append(urp)
              .append(",\"totalPartitions\":").append(totalPartitions)
              .append(",\"groups\":{");
            boolean gFirst = true;
            for (String group : cleanGroups) {
                if (!gFirst) sb.append(",");
                gFirst = false;
                Map<TopicPartition, OffsetAndMetadata> committed =
                        admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(15, TimeUnit.SECONDS);
                Set<TopicPartition> allGroupTps = new LinkedHashSet<>(committed.keySet());
                ConsumerGroupDescription gd = groupDescs.get(group);
                if (gd != null) {
                    for (MemberDescription m : gd.members()) {
                        allGroupTps.addAll(m.assignment().topicPartitions());
                    }
                }
                long totalLag = 0;
                long maxPartitionLag = 0;
                sb.append(q(group)).append(":{\"partitions\":{");
                boolean pFirst = true;
                Map<String, Long> sorted = new TreeMap<>();
                for (TopicPartition tp : allGroupTps) {
                    OffsetAndMetadata om = committed.get(tp);
                    long comm = om != null ? om.offset() : beginOffsets.getOrDefault(tp, 0L);
                    long end = endOffsets.getOrDefault(tp, comm);
                    long lag = Math.max(0L, end - comm);
                    totalLag += lag;
                    if (lag > maxPartitionLag) maxPartitionLag = lag;
                    sorted.put(tp.topic() + ":" + tp.partition(), lag);
                }
                for (Map.Entry<String, Long> e : sorted.entrySet()) {
                    if (!pFirst) sb.append(",");
                    pFirst = false;
                    sb.append(q(e.getKey())).append(":").append(e.getValue());
                }
                sb.append("},\"totalLag\":").append(totalLag)
                  .append(",\"maxPartitionLag\":").append(maxPartitionLag).append("}");
            }
            sb.append("}}");
            System.out.println(sb.toString());
        }
    }

    private static void dumpTopic(Properties base, String topic, long maxWaitMs) throws Exception {
        Properties props = new Properties();
        props.putAll(base);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        props.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, "500");

        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(props)) {
            var infos = c.partitionsFor(topic, Duration.ofSeconds(10));
            List<TopicPartition> tps = new ArrayList<>();
            for (var pi : infos) {
                tps.add(new TopicPartition(topic, pi.partition()));
            }
            c.assign(tps);
            Map<TopicPartition, Long> ends = c.endOffsets(tps, Duration.ofSeconds(10));
            c.seekToBeginning(tps);

            Map<Integer, Integer> perPartition = new TreeMap<>();
            List<String> sampleHeaders = new ArrayList<>();
            int total = 0;
            int outOfOrderByKey = 0;
            Map<String, String> lastSeqByKey = new LinkedHashMap<>();

            long deadline = System.currentTimeMillis() + maxWaitMs;
            while (System.currentTimeMillis() < deadline) {
                boolean allDone = true;
                for (TopicPartition tp : tps) {
                    if (c.position(tp) < ends.getOrDefault(tp, 0L)) {
                        allDone = false;
                        break;
                    }
                }
                if (allDone) break;
                ConsumerRecords<String, String> batch = c.poll(Duration.ofMillis(300));
                for (ConsumerRecord<String, String> rec : batch) {
                    total++;
                    perPartition.merge(rec.partition(), 1, Integer::sum);
                    if (sampleHeaders.size() < 5) {
                        StringBuilder hb = new StringBuilder();
                        for (Header h : rec.headers()) {
                            if (hb.length() > 0) hb.append(",");
                            hb.append(h.key()).append("=").append(new String(h.value(), StandardCharsets.UTF_8));
                        }
                        sampleHeaders.add("p=" + rec.partition() + ",off=" + rec.offset() + ",key=" + rec.key() + ",hdrs=[" + hb + "]");
                    }
                    if (rec.key() != null && rec.value() != null && rec.value().contains("\"abandonment_cycle\":")) {
                        String val = rec.value();
                        int idx = val.indexOf("\"abandonment_cycle\":");
                        int endIdx = val.indexOf(',', idx);
                        if (endIdx < 0) endIdx = val.indexOf('}', idx);
                        String cycStr = val.substring(idx + 20, endIdx).trim();
                        String prev = lastSeqByKey.get(rec.key());
                        if (prev != null && Long.parseLong(cycStr) < Long.parseLong(prev)) {
                            outOfOrderByKey++;
                        }
                        lastSeqByKey.put(rec.key(), cycStr);
                    }
                }
            }

            StringBuilder sb = new StringBuilder("{");
            sb.append("\"topic\":").append(q(topic))
              .append(",\"totalRecords\":").append(total)
              .append(",\"outOfOrderByKey\":").append(outOfOrderByKey)
              .append(",\"perPartition\":{");
            boolean f = true;
            for (Map.Entry<Integer, Integer> e : perPartition.entrySet()) {
                if (!f) sb.append(",");
                f = false;
                sb.append("\"").append(e.getKey()).append("\":").append(e.getValue());
            }
            sb.append("},\"samples\":[");
            for (int i = 0; i < sampleHeaders.size(); i++) {
                if (i > 0) sb.append(",");
                sb.append(q(sampleHeaders.get(i)));
            }
            sb.append("]}");
            System.out.println(sb.toString());
        }
    }

    private static double percentile(List<Double> sorted, double p) {
        if (sorted.isEmpty()) return 0.0;
        int idx = (int) Math.ceil(p * sorted.size()) - 1;
        idx = Math.max(0, Math.min(sorted.size() - 1, idx));
        return sorted.get(idx);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String q(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
