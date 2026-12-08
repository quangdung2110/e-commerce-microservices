package com.ecommerce.inventory.store;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Transactional outbox and the commit-ordered export table (ADR-022). A business or
 * projector transaction writes an unsequenced {@code outbox_event}; only the fenced
 * sequencer moves it to {@code published_event}, the single relay and change-feed source.
 */
@Repository
public class OutboxStore {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public OutboxStore(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    public void append(UUID eventId, String topic, String messageKey, String eventType, String skuId,
                       ObjectNode payload, Instant now) {
        jdbc.update("""
                INSERT INTO outbox_event (event_id, topic, message_key, event_type, sku_id, payload, created_at)
                VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)
                """, eventId, topic, messageKey, eventType, skuId, json(payload), Timestamp.from(now));
    }

    /**
     * Atomically moves a bounded batch of unsequenced staging rows from {@code outbox_event} into
     * {@code published_event} inside the transaction holding the fenced sequencer lease.
     * Deleting from {@code outbox_event} keeps the staging table tiny and prevents update-driven
     * dead-tuple bloat and autovacuum WAL storms.
     */
    public int sequenceBatch(int limit, Instant now) {
        // Allocate each sequence once, after sorting by outbox_id, then insert in sequence order for CDC.
        Timestamp timestamp = Timestamp.from(now);
        return jdbc.update("""
                WITH candidates AS MATERIALIZED (
                    SELECT outbox_id
                    FROM outbox_event WHERE sequence IS NULL
                    ORDER BY outbox_id LIMIT ? FOR UPDATE
                ), removed AS (
                    DELETE FROM outbox_event o
                    USING candidates c
                    WHERE o.outbox_id = c.outbox_id
                    RETURNING o.outbox_id, o.event_id, o.topic, o.message_key, o.event_type, o.sku_id, o.payload
                ), numbered AS MATERIALIZED (
                    SELECT removed.*, nextval('export_sequence') AS sequence
                    FROM removed ORDER BY outbox_id
                )
                INSERT INTO published_event (sequence, event_id, topic, message_key, event_type, sku_id,
                                             payload, created_at)
                SELECT sequence, event_id, topic, message_key, event_type, sku_id,
                       jsonb_set(payload, '{sequence}', to_jsonb(sequence)), ?
                FROM numbered ORDER BY sequence
                """, limit, timestamp);
    }

    public boolean hasUnsequenced() {
        Boolean exists = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM outbox_event WHERE sequence IS NULL)", Boolean.class);
        return Boolean.TRUE.equals(exists);
    }

    public long unsequencedCount() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE sequence IS NULL", Long.class);
        return n == null ? 0 : n;
    }

    public Instant oldestUnsequencedAt() {
        Timestamp t = jdbc.queryForObject("SELECT min(created_at) FROM outbox_event WHERE sequence IS NULL",
                Timestamp.class);
        return t == null ? null : t.toInstant();
    }

    /**
     * Greatest assigned (and committed) export sequence; 0 before the first fact. Retention
     * can delete every published fact, so the retention floor (the greatest purged sequence)
     * bounds it from below: a snapshot watermark of 0 next to a floor above 0 would make the
     * very next change-feed read answer {@code 410}.
     */
    public long latestSequence() {
        Long n = jdbc.queryForObject("""
                SELECT GREATEST(coalesce((SELECT max(sequence) FROM published_event), 0),
                                coalesce((SELECT retention_floor FROM export_retention WHERE id = 1), 0))
                """, Long.class);
        return n == null ? 0 : n;
    }

    public long retentionFloor() {
        Long n = jdbc.queryForObject("SELECT retention_floor FROM export_retention WHERE id = 1", Long.class);
        return n == null ? 0 : n;
    }

    public long kafkaVerifiedSequence() {
        Long sequence = jdbc.queryForObject(
                "SELECT kafka_verified_sequence FROM export_retention WHERE id = 1", Long.class);
        return sequence == null ? 0 : sequence;
    }

    public Instant oldestUnverifiedAt() {
        Timestamp timestamp = jdbc.queryForObject("""
                SELECT min(created_at) FROM published_event
                WHERE sequence > (SELECT kafka_verified_sequence FROM export_retention WHERE id = 1)
                """, Timestamp.class);
        return timestamp == null ? null : timestamp.toInstant();
    }

    /** Ordered availability facts after a sequence; {@code limit + 1} rows reveal a next page. */
    public List<JsonNode> availabilityChanges(String eventType, long afterSequence, int limit) {
        return jdbc.query("SELECT payload::text AS payload FROM published_event WHERE event_type = ? AND sequence > ? "
                + "ORDER BY sequence LIMIT ?", (rs, i) -> parse(rs.getString("payload")), eventType, afterSequence,
                limit);
    }

    /**
     * Removes published facts older than the retention window and raises the retention
     * floor in the same transaction, so a cursor below the floor is answered 410.
     */
    public int purgePublishedBefore(Instant cutoff) {
        // Serialize with the verifier. Never infer delivery from slot activity or WAL volume.
        Long verified = jdbc.queryForObject(
                "SELECT kafka_verified_sequence FROM export_retention WHERE id = 1 FOR UPDATE", Long.class);
        Long floor = jdbc.queryForObject("""
                SELECT max(sequence) FROM published_event WHERE created_at < ? AND sequence <= ?
                """, Long.class, Timestamp.from(cutoff), verified == null ? 0 : verified);
        if (floor == null) {
            return 0;
        }
        jdbc.update("UPDATE export_retention SET retention_floor = GREATEST(retention_floor, ?) WHERE id = 1", floor);
        jdbc.update("DELETE FROM outbox_event WHERE sequence IS NOT NULL AND sequence <= ?", floor);
        return jdbc.update("DELETE FROM published_event WHERE sequence <= ?", floor);
    }

    private String json(JsonNode node) {
        try {
            return objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private JsonNode parse(String value) {
        try {
            return objectMapper.readTree(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
