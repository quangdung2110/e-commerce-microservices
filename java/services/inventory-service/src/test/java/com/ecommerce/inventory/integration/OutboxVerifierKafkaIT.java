package com.ecommerce.inventory.integration;

import com.ecommerce.inventory.verification.OutboxVerifier;
import com.ecommerce.inventory.verification.VerificationStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

/** Opt-in real broker fixture; the Python runner supplies isolated Kafka and PostgreSQL. */
@EnabledIfEnvironmentVariable(named="OUTBOX_TEST_KAFKA", matches=".+")
class OutboxVerifierKafkaIT extends AbstractIntegrationTest {
    @Autowired VerificationStore store;
    private static final String BROKER = System.getenv("OUTBOX_TEST_KAFKA");

    private Properties properties() {
        Properties p = new Properties();
        p.put("bootstrap.servers",BROKER);
        p.put("key.serializer","org.apache.kafka.common.serialization.StringSerializer");
        p.put("value.serializer","org.apache.kafka.common.serialization.StringSerializer");
        p.put("acks","all"); p.put("enable.idempotence","true");
        p.put("linger.ms","5"); p.put("batch.size","65536");
        return p;
    }

    private Properties compressed(String codec) {
        Properties p = properties();
        p.put("compression.type", codec);
        return p;
    }

    private OutboxVerifier worker(SimpleMeterRegistry registry) throws Exception {
        var env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("fixture",Map.of("spring.kafka.bootstrap-servers",BROKER)));
        return new OutboxVerifier(store,jdbc,registry,env,true);
    }

    private void produce(KafkaProducer<String,String> producer, long from, long through) {
        produce(producer, from, through, Set.of());
    }

    private void produce(KafkaProducer<String,String> producer, long from, long through, Set<Long> omit) {
        List<Object[]> rows = new ArrayList<>();
        List<ProducerRecord<String,String>> records = new ArrayList<>();
        for (long n=from; n<=through; n++) {
            String id = new UUID(0,n).toString();
            String payload = "{\"id\":\""+id+"\",\"type\":\"fixture.v1\",\"sequence\":"+n+",\"data\":{\"value\":1}}";
            String topic = "t.inventory.stock.events.v1";
            String key = "sku-"+(n%1000);
            rows.add(new Object[]{n,id,topic,key,payload});
            var r = new ProducerRecord<String,String>(topic,key,payload);
            r.headers().add("id",id.getBytes(StandardCharsets.UTF_8));
            r.headers().add("ce_type","fixture.v1".getBytes(StandardCharsets.UTF_8));
            r.headers().add("ce_sequence",Long.toString(n).getBytes(StandardCharsets.UTF_8));
            if (!omit.contains(n)) records.add(r);
            if (rows.size()==1000 || n==through) {
                jdbc.batchUpdate("INSERT INTO published_event(sequence,event_id,topic,message_key,event_type,payload,created_at) VALUES (?,?::uuid,?,?,'fixture.v1',?::jsonb,now())",rows);
                records.forEach(producer::send); producer.flush();
                rows.clear(); records.clear();
            }
        }
    }

    private void await(long through, int seconds) throws Exception {
        long deadline=System.nanoTime()+Duration.ofSeconds(seconds).toNanos();
        while (System.nanoTime()<deadline) {
            if (jdbc.queryForObject("SELECT kafka_verified_sequence FROM export_retention",Long.class)>=through) return;
            Thread.sleep(200);
        }
        throw new AssertionError("Verifier did not reach "+through+"; status="+jdbc.queryForMap("SELECT * FROM outbox_verification_status"));
    }

    @Test void bootstrapRestartAndIncrementalTraffic() throws Exception {
        int count = "true".equals(System.getenv("OUTBOX_BENCHMARK_MILLION")) ? 1_000_000 : 5000;
        try (Admin admin=Admin.create(properties())) {
            admin.createTopics(VerificationStore.TOPICS.stream().map(t -> new NewTopic(t,4,(short)1)).toList()).all().get();
        }
        try (var producer=new KafkaProducer<String,String>(compressed("lz4"))) { produce(producer,1,count); }
        var meters=new SimpleMeterRegistry();
        String walStart=jdbc.queryForObject("SELECT pg_current_wal_insert_lsn()::text",String.class);
        long commitsBefore=jdbc.queryForObject("SELECT xact_commit FROM pg_stat_database WHERE datname=current_database()",Long.class);
        var sampling=new java.util.concurrent.atomic.AtomicBoolean(true);
        var peakHeap=new java.util.concurrent.atomic.AtomicLong();
        Thread sampler=Thread.ofPlatform().daemon(true).start(() -> {
            while (sampling.get()) {
                peakHeap.accumulateAndGet(java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed(),Math::max);
                try { Thread.sleep(100); } catch (InterruptedException e) { return; }
            }
        });
        long start=System.nanoTime();
        OutboxVerifier first=worker(meters);
        try { first.start(); await(count,1800); }
        finally { first.stop(); sampling.set(false); sampler.join(1000); }
        double elapsed=(System.nanoTime()-start)/1e9;
        assertThat(meters.get("inventory_outbox_verifier_records_total").counter().count()).isEqualTo(count);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_verification_evidence",Long.class)).isZero();
        long walBytes=jdbc.queryForObject("SELECT pg_wal_lsn_diff(pg_current_wal_insert_lsn(),?::pg_lsn)::bigint",Long.class,walStart);
        long commits=jdbc.queryForObject("SELECT xact_commit FROM pg_stat_database WHERE datname=current_database()",Long.class)-commitsBefore;
        // A new process starts from DB checkpoints, without scanning the old records.
        var secondMeters=new SimpleMeterRegistry();
        OutboxVerifier second=worker(secondMeters);
        try {
            second.start();
            try (var producer=new KafkaProducer<String,String>(compressed("snappy"))) { produce(producer,count+1,count+1000); }
            await(count+1000,120);
            assertThat(secondMeters.get("inventory_outbox_verifier_records_total").counter().count()).isEqualTo(1000);
            exerciseRecovery(count+1000);
        } finally { second.stop(); }
        exerciseHistoryLoss(count+1002);
        long heap=java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("events",count); result.put("partitions",4); result.put("bootstrapSeconds",elapsed);
        result.put("eventsPerSecond",count/elapsed); result.put("verificationWalBytes",walBytes);
        result.put("databaseCommitsDuringVerification",commits); result.put("sampledPeakHeapBytes",peakHeap.get());
        result.put("heapUsedAtEndBytes",heap); result.put("restartRecordsRead",1000);
        Files.writeString(Path.of("target/outbox-verification-benchmark.json"),objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result));
    }

    private void exerciseRecovery(long base) throws Exception {
        try (var producer=new KafkaProducer<String,String>(properties())) {
            produce(producer,base+1,base+2,Set.of(base+1));
        }
        long deadline=System.nanoTime()+Duration.ofSeconds(30).toNanos();
        while (jdbc.queryForObject("SELECT count(*) FROM outbox_verification_evidence WHERE sequence=?",Integer.class,base+2)==0) {
            if (System.nanoTime()>deadline) throw new AssertionError("Out-of-order evidence not persisted");
            Thread.sleep(100);
        }
        assertThat(jdbc.queryForObject("SELECT kafka_verified_sequence FROM export_retention",Long.class)).isEqualTo(base);
        assertThat(cli(false,"resume-after-history-loss","--acknowledge-history-loss")).contains("Stop verifier instances");
        assertThat(cli(false,"replay",Long.toString(base+2))).contains("requires --coordinated-recovery");
        assertThat(cli("audit",Long.toString(base+2))).contains("without durable verification evidence=1");
        assertThat(cli("replay",Long.toString(base+2),"--coordinated-recovery")).contains("Replay acknowledged=1");
        await(base+2,30);
        assertThat(cli("replay",Long.toString(base+2),"--coordinated-recovery")).contains("Already verified");
    }

    private void awaitFailure() throws Exception {
        long deadline=System.nanoTime()+Duration.ofSeconds(30).toNanos();
        while (!jdbc.queryForObject("SELECT failure_kind IS NOT NULL FROM outbox_verification_status",Boolean.class)) {
            if (System.nanoTime()>deadline) throw new AssertionError("Unsafe Kafka history was not rejected");
            Thread.sleep(100);
        }
    }

    private void exerciseHistoryLoss(long base) throws Exception {
        try (var producer=new KafkaProducer<String,String>(properties())) { produce(producer,base+1,base+1); }
        try (Admin admin=Admin.create(properties())) {
            var partitions=admin.describeTopics(List.of("t.inventory.stock.events.v1")).allTopicNames().get();
            Map<org.apache.kafka.common.TopicPartition,org.apache.kafka.clients.admin.OffsetSpec> requests=new HashMap<>();
            partitions.values().forEach(d -> d.partitions().forEach(p -> requests.put(new org.apache.kafka.common.TopicPartition(d.name(),p.partition()),org.apache.kafka.clients.admin.OffsetSpec.latest())));
            var ends=admin.listOffsets(requests).all().get();
            Map<org.apache.kafka.common.TopicPartition,org.apache.kafka.clients.admin.RecordsToDelete> deletes=new HashMap<>();
            ends.forEach((p,e) -> deletes.put(p,org.apache.kafka.clients.admin.RecordsToDelete.beforeOffset(e.offset())));
            admin.deleteRecords(deletes).all().get();
        }
        var saved=store.checkpoints();
        OutboxVerifier broken=worker(new SimpleMeterRegistry());
        try { broken.start(); awaitFailure(); }
        finally { broken.stop(); }
        assertThat(store.checkpoints()).isEqualTo(saved);
        assertThat(jdbc.queryForObject("SELECT kafka_verified_sequence FROM export_retention",Long.class)).isEqualTo(base);
        assertThat(cli("resume-after-history-loss","--acknowledge-history-loss")).contains("watermark unchanged");
        OutboxVerifier recovered=worker(new SimpleMeterRegistry());
        try {
            recovered.start();
            long deadline=System.nanoTime()+Duration.ofSeconds(30).toNanos();
            while (jdbc.queryForObject("SELECT failure_kind IS NOT NULL FROM outbox_verification_status",Boolean.class)) {
                if (System.nanoTime()>deadline) throw new AssertionError("Verifier could not resume after explicit history acknowledgement");
                Thread.sleep(100);
            }
            cli("replay",Long.toString(base+1),"--coordinated-recovery");
            await(base+1,30);
        } finally { recovered.stop(); }
        // Recreating a topic is rejected even when its offsets might otherwise look usable.
        try (Admin admin=Admin.create(properties())) {
            admin.deleteTopics(List.of("t.inventory.stock.events.v1")).all().get();
            long deadline=System.nanoTime()+Duration.ofSeconds(30).toNanos();
            while (admin.listTopics().names().get().contains("t.inventory.stock.events.v1")) {
                if (System.nanoTime()>deadline) throw new AssertionError("Topic deletion did not finish");
                Thread.sleep(100);
            }
            admin.createTopics(List.of(new NewTopic("t.inventory.stock.events.v1",4,(short)1))).all().get();
        }
        saved=store.checkpoints();
        OutboxVerifier recreated=worker(new SimpleMeterRegistry());
        try { recreated.start(); awaitFailure(); }
        finally { recreated.stop(); }
        assertThat(store.checkpoints()).isEqualTo(saved);
    }

    private String cli(String... arguments) throws Exception {
        return cli(true,arguments);
    }

    private String cli(boolean success, String... arguments) throws Exception {
        Path root=Path.of("").toAbsolutePath();
        while (!Files.isRegularFile(root.resolve("scripts/ops/InventoryOutboxRecovery.java"))) root=root.getParent();
        Path argfile=Files.createTempFile("outbox-recovery-", ".args");
        try {
            String cp=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
            String text="-cp\n\""+cp.replace('\\','/')+"\"\n\""+root.resolve("scripts/ops/InventoryOutboxRecovery.java").toString().replace('\\','/')+"\"\n"+String.join("\n",arguments)+"\n";
            Files.writeString(argfile,text);
            Path properties=Files.createTempFile("outbox-recovery-", ".properties");
            Path log=Path.of("target/outbox-recovery-"+arguments[0]+".log");
            try {
                Files.writeString(properties,"bootstrap.servers="+BROKER+"\n");
                var process=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),"@"+argfile);
                process.environment().put("OUTBOX_JDBC_URL",System.getenv("TEST_DB_URL"));
                process.environment().put("OUTBOX_DB_USER","postgres");
                process.environment().put("OUTBOX_DB_PASSWORD",System.getenv("DB_PASSWORD"));
                process.environment().put("OUTBOX_KAFKA_PROPERTIES",properties.toString());
                Process child=process.redirectErrorStream(true).redirectOutput(log.toFile()).start();
                boolean ended=child.waitFor(150,java.util.concurrent.TimeUnit.SECONDS);
                if (!ended) { child.destroyForcibly(); throw new AssertionError("Recovery CLI timed out"); }
                String output=Files.readString(log);
                if (success) assertThat(child.exitValue()).as(output).isZero();
                else assertThat(child.exitValue()).as(output).isNotZero();
                return output;
            } finally { Files.deleteIfExists(properties); }
        } finally { Files.deleteIfExists(argfile); }
    }
}
