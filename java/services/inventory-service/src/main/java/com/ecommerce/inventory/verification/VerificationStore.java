package com.ecommerce.inventory.verification;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** All transactions are local SQL only; no Kafka RPC may run inside them. */
@Repository
public class VerificationStore {
    public static final Set<String> TOPICS = Set.of("t.inventory.order.events.v1", "t.inventory.stock.events.v1");
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper json;

    public VerificationStore(JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper json) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.json = json;
    }

    public record Checkpoint(String topicId, long nextOffset) {}
    private record Source(UUID id, String topic, String key, String type, JsonNode payload) {}

    /** A fresh process UUID is used as owner; reacquisition after expiry increments the fence. */
    public Long acquire(String owner) {
        return tx.execute(s -> {
            jdbc.execute("SET LOCAL lock_timeout='3s'");
            jdbc.execute("SET LOCAL statement_timeout='10s'");
            List<Long> tokens = jdbc.query("""
                UPDATE worker_lease SET holder=?,
                  fencing_token=fencing_token + CASE WHEN holder=? AND expires_at>clock_timestamp() THEN 0 ELSE 1 END,
                  expires_at=clock_timestamp()+interval '30 seconds'
                WHERE lease_name='outbox-verifier' AND (holder=? OR expires_at<=clock_timestamp())
                RETURNING fencing_token
                """, (rs, i) -> rs.getLong(1), owner, owner, owner);
            return tokens.isEmpty() ? null : tokens.getFirst();
        });
    }

    private void fence(String owner, long token) {
        jdbc.execute("SET LOCAL lock_timeout='3s'");
        jdbc.execute("SET LOCAL statement_timeout='10s'");
        int n = jdbc.update("""
            UPDATE worker_lease SET expires_at=clock_timestamp()+interval '30 seconds'
            WHERE lease_name='outbox-verifier' AND holder=? AND fencing_token=? AND expires_at>clock_timestamp()
            """, owner, token);
        if (n != 1) throw new IllegalStateException("Verifier lease lost");
    }

    public Map<TopicPartition, Checkpoint> checkpoints() {
        Map<TopicPartition, Checkpoint> result = new HashMap<>();
        jdbc.query("SELECT topic,partition_id,topic_id,next_offset FROM outbox_verification_checkpoint", rs -> {
            result.put(new TopicPartition(rs.getString(1), rs.getInt(2)), new Checkpoint(rs.getString(3), rs.getLong(4)));
        });
        return result;
    }

    public void initialize(String owner, long token, Map<TopicPartition, String> ids, Map<TopicPartition, Long> starts) {
        tx.executeWithoutResult(s -> {
            fence(owner, token);
            int added = 0;
            for (var entry : ids.entrySet()) {
                var p = entry.getKey();
                added += jdbc.update("""
                INSERT INTO outbox_verification_checkpoint(topic,partition_id,topic_id,next_offset,bootstrap_offset)
                VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING
                """, p.topic(), p.partition(), entry.getValue(), starts.get(p), starts.get(p));
            }
            if (added > 0) jdbc.update("""
                UPDATE outbox_verification_status SET bootstrap_through_sequence=GREATEST(bootstrap_through_sequence,
                  coalesce((SELECT max(sequence) FROM published_event),0)) WHERE id=1
                """);
        });
    }

    public boolean accept(String owner, long token, List<ConsumerRecord<String, String>> records,
                       Map<TopicPartition, Long> positions) {
        if (records.size() > 500 || records.stream().mapToLong(r -> r.value() == null ? 0 : r.value().getBytes(StandardCharsets.UTF_8).length).sum() > 16L * 1024 * 1024)
            throw new IllegalArgumentException("Verification batch exceeds 500 records or 16 MiB");
        return Boolean.TRUE.equals(tx.execute(s -> {
            fence(owner, token);
            // Also serializes with source retention and recovery's prefix selection.
            long verified = jdbc.queryForObject("SELECT kafka_verified_sequence FROM export_retention WHERE id=1 FOR UPDATE", Long.class);
            long floor = jdbc.queryForObject("SELECT retention_floor FROM export_retention WHERE id=1", Long.class);
            Map<Long, Source> sources = loadSources(records);
            List<Object[]> evidence = new ArrayList<>();
            for (var record : records) {
                JsonNode payload = parse(record.value());
                long sequence = payload.path("sequence").asLong(-1);
                Source source = sources.get(sequence);
                if (source == null) {
                    // Old records can outlive age-based source retention. They cannot advance the watermark.
                    if (sequence > 0 && sequence <= floor) continue;
                    throw new IllegalStateException("Kafka event has no retained source: " + sequence);
                }
                if (!source.id().toString().equals(payload.path("id").asText())
                    || !source.type().equals(payload.path("type").asText())
                    || !source.topic().equals(record.topic()) || !source.key().equals(record.key())
                    || !source.payload().equals(payload)
                    || !source.id().toString().equals(header(record, "id"))
                    || !source.type().equals(header(record, "ce_type"))
                    || !Long.toString(sequence).equals(header(record, "ce_sequence"))) {
                    throw new IllegalStateException("Kafka event conflicts with original: " + sequence);
                }
                if (sequence > verified) evidence.add(new Object[]{sequence, source.id()});
            }
            jdbc.batchUpdate("INSERT INTO outbox_verification_evidence(sequence,event_id) VALUES (?,?) ON CONFLICT DO NOTHING", evidence);
            boolean more = advance(verified);
            positions.forEach((p, offset) -> {
                int n = jdbc.update("""
                    UPDATE outbox_verification_checkpoint SET next_offset=?,updated_at=clock_timestamp()
                    WHERE topic=? AND partition_id=? AND next_offset<=?
                    """, offset, p.topic(), p.partition(), offset);
                if (n != 1) throw new IllegalStateException("Missing or regressing checkpoint");
            });
            jdbc.update("UPDATE outbox_verification_status SET last_success_at=clock_timestamp(),failure_kind=NULL,updated_at=clock_timestamp() WHERE id=1");
            return more;
        }));
    }

    private Map<Long, Source> loadSources(List<ConsumerRecord<String, String>> records) {
        Set<Long> sequences = new HashSet<>();
        for (var r : records) {
            if (!TOPICS.contains(r.topic()) || r.value() == null) throw new IllegalStateException("Unexpected topic or tombstone");
            sequences.add(parse(r.value()).path("sequence").asLong(-1));
        }
        Map<Long, Source> result = new HashMap<>();
        if (sequences.isEmpty()) return result;
        String marks = String.join(",", Collections.nCopies(sequences.size(), "?"));
        Long bytes = jdbc.queryForObject("SELECT coalesce(sum(octet_length(payload::text)),0) FROM published_event WHERE sequence IN (" + marks + ")", Long.class, sequences.toArray());
        if (bytes > 16L * 1024 * 1024) throw new IllegalStateException("Verification source batch exceeds 16 MiB");
        jdbc.query("SELECT sequence,event_id,topic,message_key,event_type,payload::text FROM published_event WHERE sequence IN (" + marks + ")", rs -> {
            result.put(rs.getLong(1), new Source(rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4), rs.getString(5), parse(rs.getString(6))));
        }, sequences.toArray());
        return result;
    }

    /** Walk actual committed source rows, tolerating gaps caused by sequence allocation rollback. */
    private boolean advance(long verified) {
        List<long[]> prefix = jdbc.query("""
            SELECT p.sequence, CASE WHEN e.sequence IS NULL THEN 0 ELSE 1 END
            FROM published_event p LEFT JOIN outbox_verification_evidence e USING(sequence)
            WHERE p.sequence>? ORDER BY p.sequence LIMIT 10000
            """, (rs, i) -> new long[]{rs.getLong(1), rs.getLong(2)}, verified);
        long through = verified;
        for (var row : prefix) {
            if (row[1] == 0) break;
            through = row[0];
        }
        if (through > verified) {
            jdbc.update("UPDATE export_retention SET kafka_verified_sequence=? WHERE id=1", through);
            jdbc.update("DELETE FROM outbox_verification_evidence WHERE sequence<=?", through);
        }
        return prefix.size() == 10000 && through == prefix.getLast()[0];
    }

    public void failure(String owner, long token, String kind) {
        tx.executeWithoutResult(s -> {
            fence(owner, token);
            jdbc.update("UPDATE outbox_verification_status SET failure_kind=?,updated_at=clock_timestamp() WHERE id=1", kind);
        });
    }

    public void release(String owner) {
        jdbc.update("UPDATE worker_lease SET expires_at='epoch' WHERE lease_name='outbox-verifier' AND holder=?", owner);
    }

    private JsonNode parse(String text) {
        try { return json.readTree(text); }
        catch (Exception e) { throw new IllegalStateException("Invalid event JSON", e); }
    }

    private String header(ConsumerRecord<String, String> record, String name) {
        var h = record.headers().lastHeader(name);
        return h == null || h.value() == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }
}
