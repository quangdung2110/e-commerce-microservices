package com.ecommerce.inventory.store;

import com.ecommerce.inventory.command.CommandContext;
import com.ecommerce.inventory.common.Ids;
import com.ecommerce.inventory.common.RequestCorrelation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Per-SKU availability work and state (data.md §5): dirty marks, warehouse fan-out jobs,
 * {@code SkuAvailabilityState}, Search readiness and readiness publication tasks.
 */
@Repository
public class AvailabilityStore {

    private final JdbcTemplate jdbc;

    public AvailabilityStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ── Dirty marks (command hot path) ────────────────────────────────────────

    /**
     * Durably marks SKUs for recomputation inside the command transaction. Coalescing keeps
     * {@code first_marked_at}; SKUs are marked in sorted order so concurrent commands never
     * deadlock on dirty rows.
     */
    public void markDirty(Collection<String> skuIds, CommandContext context) {
        for (String skuId : new TreeSet<>(skuIds)) {
            markDirty(skuId, context.now(), context.correlationId(), context.commandId());
        }
    }

    public void markDirty(String skuId, Instant markedAt, String correlationId, String causationId) {
        jdbc.update("""
                INSERT INTO sku_availability_dirty (sku_id, first_marked_at, mark_seq, last_correlation_id,
                                                    last_causation_id)
                VALUES (?, ?, 1, ?, ?)
                ON CONFLICT (sku_id) DO UPDATE
                SET mark_seq = sku_availability_dirty.mark_seq + 1,
                    first_marked_at = LEAST(sku_availability_dirty.first_marked_at, EXCLUDED.first_marked_at),
                    last_correlation_id = EXCLUDED.last_correlation_id,
                    last_causation_id = EXCLUDED.last_causation_id
                """, skuId, Timestamp.from(markedAt), correlationId, causationId);
    }

    // ── Dirty marks (projector) ───────────────────────────────────────────────

    public record DirtyClaim(String skuId, long claimedSeq, UUID token, Instant claimStartedAt, Instant firstMarkedAt,
                             String correlationId, String causationId) {
    }

    /** Claims a batch of unclaimed or expired marks with a lease, oldest first. */
    public List<DirtyClaim> claimDirty(int limit, Instant now, Instant claimUntil) {
        return jdbc.query("""
                WITH candidates AS MATERIALIZED (
                    SELECT sku_id FROM sku_availability_dirty
                    WHERE claimed_until IS NULL OR claimed_until < ?
                    ORDER BY first_marked_at LIMIT ? FOR UPDATE SKIP LOCKED
                )
                UPDATE sku_availability_dirty d
                SET claimed_seq = d.mark_seq, claim_token = gen_random_uuid(), claimed_until = ?, claim_started_at = ?
                FROM candidates c
                WHERE d.sku_id = c.sku_id
                RETURNING d.sku_id, d.claimed_seq, d.claim_token, d.claim_started_at, d.first_marked_at,
                          d.last_correlation_id, d.last_causation_id
                """, (rs, i) -> new DirtyClaim(rs.getString("sku_id"), rs.getLong("claimed_seq"),
                rs.getObject("claim_token", UUID.class), rs.getTimestamp("claim_started_at").toInstant(),
                rs.getTimestamp("first_marked_at").toInstant(), rs.getString("last_correlation_id"),
                rs.getString("last_causation_id")),
                Timestamp.from(now), limit, Timestamp.from(claimUntil), Timestamp.from(now));
    }

    /**
     * Finishes the current lease and leaves any newer mark eligible to be claimed again.
     * A false result means the claim was replaced or removed. The caller must roll back its projection.
     */
    public boolean finishDirty(DirtyClaim claim) {
        int deleted = jdbc.update("""
                DELETE FROM sku_availability_dirty WHERE sku_id = ? AND claim_token = ? AND mark_seq = ?
                """, claim.skuId(), claim.token(), claim.claimedSeq());
        if (deleted == 1) {
            return true;
        }
        return jdbc.update("""
                UPDATE sku_availability_dirty
                SET first_marked_at = GREATEST(first_marked_at, ?), claimed_until = NULL, claimed_seq = NULL,
                    claim_started_at = NULL, claim_token = NULL
                WHERE sku_id = ? AND claim_token = ? AND mark_seq > ?
                """, Timestamp.from(claim.claimStartedAt()), claim.skuId(), claim.token(), claim.claimedSeq()) == 1;
    }

    public void limitProjectorBatchLockWait() {
        jdbc.execute("SET LOCAL lock_timeout = '50ms'");
    }

    public void enableLocalAsyncCommit() {
        jdbc.execute("SET LOCAL synchronous_commit = off");
    }

    /**
     * Finishes a sorted batch of dirty claims in one statement. Returns the number of claims
     * still owned by this worker; a count smaller than {@code sortedClaims.size()} signals a
     * replaced lease or concurrent mark race and requires rollback plus per-SKU fallback.
     */
    public int finishDirtyBatch(List<DirtyClaim> sortedClaims) {
        if (sortedClaims.isEmpty()) {
            return 0;
        }
        String[] skuIds = new String[sortedClaims.size()];
        UUID[] tokens = new UUID[sortedClaims.size()];
        Long[] seqs = new Long[sortedClaims.size()];
        Timestamp[] startedAts = new Timestamp[sortedClaims.size()];
        for (int i = 0; i < sortedClaims.size(); i++) {
            DirtyClaim c = sortedClaims.get(i);
            skuIds[i] = c.skuId();
            tokens[i] = c.token();
            seqs[i] = c.claimedSeq();
            startedAts[i] = Timestamp.from(c.claimStartedAt());
        }
        Integer count = jdbc.execute((ConnectionCallback<Integer>) con -> {
            Array skuArr = con.createArrayOf("varchar", skuIds);
            Array tokenArr = con.createArrayOf("uuid", tokens);
            Array seqArr = con.createArrayOf("bigint", seqs);
            Array startedArr = con.createArrayOf("timestamptz", startedAts);
            try (var stmt = con.prepareStatement("""
                    WITH input AS MATERIALIZED (
                        SELECT u.sku_id, u.claim_token, u.claimed_seq, u.claim_started_at
                        FROM unnest(?::varchar[], ?::uuid[], ?::bigint[], ?::timestamptz[])
                             AS u(sku_id, claim_token, claimed_seq, claim_started_at)
                        ORDER BY u.sku_id
                    ), deleted AS (
                        DELETE FROM sku_availability_dirty d
                        USING input i
                        WHERE d.sku_id = i.sku_id AND d.claim_token = i.claim_token AND d.mark_seq = i.claimed_seq
                        RETURNING d.sku_id
                    ), released AS (
                        UPDATE sku_availability_dirty d
                        SET first_marked_at = GREATEST(d.first_marked_at, i.claim_started_at),
                            claimed_until = NULL, claimed_seq = NULL, claim_started_at = NULL, claim_token = NULL
                        FROM input i
                        WHERE d.sku_id = i.sku_id AND d.claim_token = i.claim_token AND d.mark_seq > i.claimed_seq
                        RETURNING d.sku_id
                    )
                    SELECT (SELECT count(*) FROM deleted) + (SELECT count(*) FROM released)
                    """)) {
                stmt.setArray(1, skuArr);
                stmt.setArray(2, tokenArr);
                stmt.setArray(3, seqArr);
                stmt.setArray(4, startedArr);
                try (var rs = stmt.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            } finally {
                skuArr.free();
                tokenArr.free();
                seqArr.free();
                startedArr.free();
            }
        });
        return count == null ? 0 : count;
    }

    // ── State ─────────────────────────────────────────────────────────────────

    public record State(String skuId, boolean inStock, long revision, Instant evaluatedAt) {
    }

    public record Evaluation(State state, boolean changed) {
    }

    public record BatchEvaluationItem(String skuId, UUID eventId, String correlationId, String causationId) {
    }

    private static final RowMapper<State> STATE = (rs, i) -> new State(rs.getString("sku_id"),
            rs.getBoolean("is_in_stock"), rs.getLong("availability_revision"),
            rs.getTimestamp("evaluated_at").toInstant());

    /** Serializes all availability work of one SKU across projector, fan-out and readiness workers. */
    public void lockSku(String skuId) {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended('sku-availability:' || ?, 0))",
                Object.class, skuId);
    }

    /**
     * Acquires transaction-scoped SKU advisory locks in strict ascending {@code sku_id} order
     * in a single round trip. Must run as its own statement before {@link #evaluateAndPublishBatch}
     * so the evaluation statement takes a fresh {@code READ COMMITTED} snapshot after locks are held.
     */
    public void lockSkus(List<String> sortedSkuIds) {
        if (sortedSkuIds.isEmpty()) {
            return;
        }
        jdbc.execute((ConnectionCallback<Void>) con -> {
            Array skuArr = con.createArrayOf("varchar", sortedSkuIds.toArray());
            try (var stmt = con.prepareStatement("""
                    SELECT count(pg_advisory_xact_lock(hashtextextended('sku-availability:' || u.sku_id, 0)))
                    FROM (SELECT unnest(?::varchar[]) AS sku_id ORDER BY 1) u
                    """)) {
                stmt.setArray(1, skuArr);
                try (var rs = stmt.executeQuery()) {
                    rs.next();
                }
            } finally {
                skuArr.free();
            }
            return null;
        });
    }

    /**
     * Set-based availability recomputation and outbox insertion for a batch of distinct SKUs
     * whose advisory locks have already been acquired via {@link #lockSkus}.
     */
    public int evaluateAndPublishBatch(List<BatchEvaluationItem> sortedItems, boolean forcePublish,
                                       String stockTopic, String eventType, Instant now) {
        if (sortedItems.isEmpty()) {
            return 0;
        }
        String[] skuIds = new String[sortedItems.size()];
        UUID[] eventIds = new UUID[sortedItems.size()];
        String[] correlationIds = new String[sortedItems.size()];
        String[] causationIds = new String[sortedItems.size()];
        for (int i = 0; i < sortedItems.size(); i++) {
            BatchEvaluationItem item = sortedItems.get(i);
            skuIds[i] = item.skuId();
            eventIds[i] = item.eventId();
            correlationIds[i] = item.correlationId();
            causationIds[i] = item.causationId();
        }
        String isoNow = now.toString();
        Timestamp tsNow = Timestamp.from(now);
        Integer published = jdbc.execute((ConnectionCallback<Integer>) con -> {
            Array skuArr = con.createArrayOf("varchar", skuIds);
            Array eventArr = con.createArrayOf("uuid", eventIds);
            Array corrArr = con.createArrayOf("varchar", correlationIds);
            Array causeArr = con.createArrayOf("varchar", causationIds);
            try (var stmt = con.prepareStatement("""
                    WITH input AS MATERIALIZED (
                        SELECT u.sku_id, u.event_id, u.correlation_id, u.causation_id
                        FROM unnest(?::varchar[], ?::uuid[], ?::varchar[], ?::varchar[])
                             AS u(sku_id, event_id, correlation_id, causation_id)
                        ORDER BY u.sku_id
                    ), computed AS MATERIALIZED (
                        SELECT i.sku_id, i.event_id, i.correlation_id, i.causation_id,
                               EXISTS (
                                   SELECT 1 FROM stock_position p
                                   JOIN warehouse w ON w.warehouse_id = p.warehouse_id
                                   WHERE p.sku_id = i.sku_id AND p.available_to_sell > 0
                                     AND w.is_active AND w.operational_state <> 'OUTAGE'
                               ) AS next_in_stock,
                               s.is_in_stock AS prev_in_stock
                        FROM input i
                        LEFT JOIN sku_availability_state s ON s.sku_id = i.sku_id
                    ), upserted AS (
                        INSERT INTO sku_availability_state AS current_state
                            (sku_id, is_in_stock, availability_revision, evaluated_at)
                        SELECT c.sku_id, c.next_in_stock, 1, ?
                        FROM computed c
                        ORDER BY c.sku_id
                        ON CONFLICT (sku_id) DO UPDATE
                        SET is_in_stock = EXCLUDED.is_in_stock,
                            availability_revision = current_state.availability_revision
                                + CASE WHEN current_state.is_in_stock <> EXCLUDED.is_in_stock THEN 1 ELSE 0 END,
                            evaluated_at = EXCLUDED.evaluated_at
                        RETURNING sku_id, is_in_stock, availability_revision
                    ), to_publish AS (
                        SELECT c.event_id, u.sku_id, u.is_in_stock, u.availability_revision,
                               c.correlation_id, c.causation_id
                        FROM upserted u
                        JOIN computed c ON c.sku_id = u.sku_id
                        JOIN search_projection_readiness r ON r.sku_id = u.sku_id AND r.revoked_at IS NULL
                        WHERE (? OR c.prev_in_stock IS NULL OR c.prev_in_stock <> u.is_in_stock)
                        ORDER BY u.sku_id
                    )
                    INSERT INTO outbox_event (event_id, topic, message_key, event_type, sku_id, payload, created_at)
                    SELECT tp.event_id, ?, tp.sku_id, ?, tp.sku_id,
                           jsonb_build_object(
                               'specversion', '1.0',
                               'id', tp.event_id::text,
                               'type', ?,
                               'source', '/services/inventory',
                               'subject', 'sku-availability/' || tp.sku_id,
                               'time', ?,
                               'datacontenttype', 'application/json',
                               'dataschema', '/contracts/events/inventory/v1/schemas/sku-availability-changed.schema.json',
                               'correlationid', tp.correlation_id,
                               'causationid', tp.causation_id,
                               'aggregatetype', 'sku-availability',
                               'aggregateid', tp.sku_id,
                               'aggregaterevision', tp.availability_revision,
                               'data', jsonb_build_object(
                                   'sku_id', tp.sku_id,
                                   'is_in_stock', tp.is_in_stock,
                                   'availability_revision', tp.availability_revision,
                                   'observed_at', ?
                               )
                           ),
                           ?
                    FROM to_publish tp
                    """)) {
                stmt.setArray(1, skuArr);
                stmt.setArray(2, eventArr);
                stmt.setArray(3, corrArr);
                stmt.setArray(4, causeArr);
                stmt.setTimestamp(5, tsNow);
                stmt.setBoolean(6, forcePublish);
                stmt.setString(7, stockTopic);
                stmt.setString(8, eventType);
                stmt.setString(9, eventType);
                stmt.setString(10, isoNow);
                stmt.setString(11, isoNow);
                stmt.setTimestamp(12, tsNow);
                return stmt.executeUpdate();
            } finally {
                skuArr.free();
                eventArr.free();
                corrArr.free();
                causeArr.free();
            }
        });
        return published == null ? 0 : published;
    }

    /** Recalculates availability after the caller has taken the SKU lock. */
    public Evaluation evaluateState(String skuId, Instant now) {
        return jdbc.queryForObject("""
                WITH previous AS (
                    SELECT is_in_stock FROM sku_availability_state WHERE sku_id = ?
                ), evaluated AS (
                    INSERT INTO sku_availability_state AS current_state
                        (sku_id, is_in_stock, availability_revision, evaluated_at)
                    VALUES (?, EXISTS (
                        SELECT 1 FROM stock_position p JOIN warehouse w ON w.warehouse_id = p.warehouse_id
                        WHERE p.sku_id = ? AND p.available_to_sell > 0
                          AND w.is_active AND w.operational_state <> 'OUTAGE'
                    ), 1, ?)
                    ON CONFLICT (sku_id) DO UPDATE
                    SET is_in_stock = EXCLUDED.is_in_stock,
                        availability_revision = current_state.availability_revision
                            + CASE WHEN current_state.is_in_stock <> EXCLUDED.is_in_stock THEN 1 ELSE 0 END,
                        evaluated_at = EXCLUDED.evaluated_at
                    RETURNING sku_id, is_in_stock, availability_revision, evaluated_at
                )
                SELECT evaluated.*, NOT EXISTS (
                    SELECT 1 FROM previous WHERE previous.is_in_stock = evaluated.is_in_stock
                ) AS changed
                FROM evaluated
                """, (rs, row) -> new Evaluation(STATE.mapRow(rs, row), rs.getBoolean("changed")),
                skuId, skuId, skuId, Timestamp.from(now));
    }

    public Optional<State> findState(String skuId) {
        return jdbc.query("SELECT sku_id, is_in_stock, availability_revision, evaluated_at "
                + "FROM sku_availability_state WHERE sku_id = ?", STATE, skuId).stream().findFirst();
    }

    /** One row per requested SKU, with the age-defining pending work (ADR-025). */
    public record ReadRow(String skuId, Boolean inStock, Long revision, Instant evaluatedAt,
                          Instant oldestPendingAt) {
    }

    public List<ReadRow> readAvailability(Collection<String> skuIds) {
        Duration effective = RequestCorrelation.effectiveTimeout(Duration.ofSeconds(2), Duration.ofMillis(15));
        int queryTimeoutSec = Math.max(1, (int) Math.ceil(Math.max(1L, effective.toMillis()) / 1000.0));
        return jdbc.query(con -> {
            var statement = con.prepareStatement("""
                    WITH requested AS (SELECT unnest(?::varchar[]) AS sku_id)
                    SELECT r.sku_id, s.is_in_stock, s.availability_revision, s.evaluated_at,
                           LEAST(
                               (SELECT d.first_marked_at FROM sku_availability_dirty d WHERE d.sku_id = r.sku_id),
                               (SELECT min(j.created_at)
                                FROM availability_fanout_job j
                                JOIN stock_position p ON p.warehouse_id = j.warehouse_id AND p.sku_id = r.sku_id
                                WHERE j.completed_at IS NULL
                                  AND (j.cursor_sku_id IS NULL OR r.sku_id > j.cursor_sku_id))
                           ) AS oldest_pending_at
                    FROM requested r
                    LEFT JOIN sku_availability_state s ON s.sku_id = r.sku_id
                    """);
            statement.setQueryTimeout(queryTimeoutSec);
            Array array = con.createArrayOf("varchar", skuIds.toArray());
            statement.setArray(1, array);
            return statement;
        }, (rs, i) -> new ReadRow(rs.getString("sku_id"),
                (Boolean) rs.getObject("is_in_stock"),
                (Long) rs.getObject("availability_revision"),
                instant(rs.getTimestamp("evaluated_at")),
                instant(rs.getTimestamp("oldest_pending_at"))));
    }

    // ── Warehouse fan-out ─────────────────────────────────────────────────────

    public record FanoutJob(String fanoutJobId, String warehouseId, long warehouseRevision, Instant createdAt,
                            String cursorSkuId, String correlationId, String causationId) {
    }

    private static final RowMapper<FanoutJob> FANOUT = (rs, i) -> new FanoutJob(rs.getString("fanout_job_id"),
            rs.getString("warehouse_id"), rs.getLong("warehouse_revision"), rs.getTimestamp("created_at").toInstant(),
            rs.getString("cursor_sku_id"), rs.getString("correlation_id"), rs.getString("causation_id"));

    public void createFanoutJob(String warehouseId, long warehouseRevision, CommandContext context) {
        jdbc.update("""
                INSERT INTO availability_fanout_job (fanout_job_id, warehouse_id, warehouse_revision, created_at,
                                                     correlation_id, causation_id)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (warehouse_id, warehouse_revision) DO NOTHING
                """, Ids.newId(), warehouseId, warehouseRevision, Timestamp.from(context.now()),
                context.correlationId(), context.commandId());
    }

    public Optional<FanoutJob> claimFanoutJob() {
        return jdbc.query("""
                SELECT fanout_job_id, warehouse_id, warehouse_revision, created_at, cursor_sku_id, correlation_id,
                       causation_id
                FROM availability_fanout_job WHERE completed_at IS NULL
                ORDER BY created_at LIMIT 1 FOR UPDATE SKIP LOCKED
                """, FANOUT).stream().findFirst();
    }

    public List<String> skusAtWarehouse(String warehouseId, String afterSkuId, int limit) {
        if (afterSkuId == null) {
            return jdbc.queryForList("SELECT sku_id FROM stock_position WHERE warehouse_id = ? ORDER BY sku_id LIMIT ?",
                    String.class, warehouseId, limit);
        }
        return jdbc.queryForList("SELECT sku_id FROM stock_position WHERE warehouse_id = ? AND sku_id > ? "
                + "ORDER BY sku_id LIMIT ?", String.class, warehouseId, afterSkuId, limit);
    }

    public void advanceFanout(String fanoutJobId, String cursorSkuId, Instant completedAt) {
        jdbc.update("UPDATE availability_fanout_job SET cursor_sku_id = ?, completed_at = ? WHERE fanout_job_id = ?",
                cursorSkuId, completedAt == null ? null : Timestamp.from(completedAt), fanoutJobId);
    }

    // ── Search readiness ──────────────────────────────────────────────────────

    public record Readiness(String skuId, long catalogRevision, Instant registeredAt, Instant revokedAt) {
        public boolean active() {
            return revokedAt == null;
        }
    }

    private static final RowMapper<Readiness> READINESS = (rs, i) -> new Readiness(rs.getString("sku_id"),
            rs.getLong("catalog_revision"), instant(rs.getTimestamp("registered_at")),
            instant(rs.getTimestamp("revoked_at")));

    public Optional<Readiness> findReadiness(String skuId) {
        return jdbc.query("SELECT sku_id, catalog_revision, registered_at, revoked_at "
                + "FROM search_projection_readiness WHERE sku_id = ?", READINESS, skuId).stream().findFirst();
    }

    public Optional<Readiness> lockReadiness(String skuId) {
        return jdbc.query("SELECT sku_id, catalog_revision, registered_at, revoked_at "
                + "FROM search_projection_readiness WHERE sku_id = ? FOR UPDATE", READINESS, skuId).stream().findFirst();
    }

    /** Apply new revisions and enqueue their publication in the caller's transaction. */
    public List<Readiness> registerReadiness(Map<String, Long> revisions, Instant now) {
        return jdbc.execute((ConnectionCallback<List<Readiness>>) con -> {
            Array skus = con.createArrayOf("varchar", revisions.keySet().toArray());
            try {
                Array versions = con.createArrayOf("bigint", revisions.values().toArray());
                try (var apply = con.prepareStatement("""
                        WITH applied AS (
                            INSERT INTO search_projection_readiness AS readiness
                                (sku_id, catalog_revision, registered_at)
                            SELECT incoming.sku_id, incoming.catalog_revision, ?
                            FROM unnest(?::varchar[], ?::bigint[]) AS incoming(sku_id, catalog_revision)
                            ORDER BY incoming.sku_id
                            ON CONFLICT (sku_id) DO UPDATE
                            SET catalog_revision = EXCLUDED.catalog_revision,
                                registered_at = EXCLUDED.registered_at,
                                revoked_at = NULL
                            WHERE readiness.catalog_revision < EXCLUDED.catalog_revision
                            RETURNING sku_id, catalog_revision, registered_at
                        )
                        INSERT INTO readiness_publication_task (sku_id, catalog_revision, created_at)
                        SELECT sku_id, catalog_revision, registered_at FROM applied
                        ON CONFLICT (sku_id, catalog_revision) DO NOTHING
                        """)) {
                    apply.setTimestamp(1, Timestamp.from(now));
                    apply.setArray(2, skus);
                    apply.setArray(3, versions);
                    apply.executeUpdate();
                } finally {
                    versions.free();
                }

                // UPSERT locks even an unchanged row. Separate SQL gives the read a fresh
                // snapshot when a concurrent insert won the unique-key race.
                try (var read = con.prepareStatement("""
                        SELECT sku_id, catalog_revision, registered_at, revoked_at
                        FROM search_projection_readiness WHERE sku_id = ANY(?)
                        ORDER BY sku_id
                        """)) {
                    read.setArray(1, skus);
                    try (var rows = read.executeQuery()) {
                        List<Readiness> states = new ArrayList<>(revisions.size());
                        while (rows.next()) {
                            states.add(READINESS.mapRow(rows, states.size()));
                        }
                        return states;
                    }
                }
            } finally {
                skus.free();
            }
        });
    }

    public boolean insertReadinessRevocation(String skuId, long catalogRevision, Instant now) {
        return jdbc.update("INSERT INTO search_projection_readiness (sku_id, catalog_revision, revoked_at) "
                + "VALUES (?, ?, ?) ON CONFLICT (sku_id) DO NOTHING", skuId, catalogRevision, Timestamp.from(now)) == 1;
    }

    public void revokeReadiness(String skuId, long catalogRevision, Instant now) {
        jdbc.update("UPDATE search_projection_readiness SET catalog_revision = ?, revoked_at = COALESCE(revoked_at, ?) "
                + "WHERE sku_id = ?", catalogRevision, Timestamp.from(now), skuId);
    }

    public record PublicationTask(String skuId, long catalogRevision, UUID claimToken, Instant createdAt,
                                  Instant claimedUntil) {
    }

    public List<PublicationTask> claimPublicationTasks(int limit, Instant now, Instant claimUntil) {
        return jdbc.query("""
                WITH candidates AS MATERIALIZED (
                    SELECT sku_id, catalog_revision FROM readiness_publication_task
                    WHERE completed_at IS NULL AND (claimed_until IS NULL OR claimed_until <= ?)
                    ORDER BY created_at, sku_id, catalog_revision LIMIT ? FOR UPDATE SKIP LOCKED
                ), claimed AS (
                    UPDATE readiness_publication_task t
                    SET claimed_until = ?, claimed_at = ?, claim_token = gen_random_uuid()
                    FROM candidates c
                    WHERE t.sku_id = c.sku_id AND t.catalog_revision = c.catalog_revision
                    RETURNING t.sku_id, t.catalog_revision, t.claim_token, t.created_at, t.claimed_until
                )
                SELECT * FROM claimed ORDER BY created_at, sku_id, catalog_revision
                """, (rs, i) -> new PublicationTask(rs.getString("sku_id"), rs.getLong("catalog_revision"),
                rs.getObject("claim_token", UUID.class), rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("claimed_until").toInstant()),
                Timestamp.from(now), limit, Timestamp.from(claimUntil), Timestamp.from(now));
    }

    public boolean completePublicationTask(PublicationTask task, Instant now) {
        return jdbc.update("""
                UPDATE readiness_publication_task SET completed_at = ?
                WHERE sku_id = ? AND catalog_revision = ? AND claim_token = ?
                    AND completed_at IS NULL AND claimed_until > ?
                """, Timestamp.from(now), task.skuId(), task.catalogRevision(), task.claimToken(),
                Timestamp.from(now)) == 1;
    }

    /**
     * Completes a sorted batch of claimed readiness publication tasks in one statement.
     * Returns the number of owned unexpired tasks completed.
     */
    public int completePublicationTasksBatch(List<PublicationTask> sortedTasks, Instant now) {
        if (sortedTasks.isEmpty()) {
            return 0;
        }
        String[] skuIds = new String[sortedTasks.size()];
        Long[] revisions = new Long[sortedTasks.size()];
        UUID[] tokens = new UUID[sortedTasks.size()];
        for (int i = 0; i < sortedTasks.size(); i++) {
            PublicationTask t = sortedTasks.get(i);
            skuIds[i] = t.skuId();
            revisions[i] = t.catalogRevision();
            tokens[i] = t.claimToken();
        }
        Timestamp tsNow = Timestamp.from(now);
        Integer updated = jdbc.execute((ConnectionCallback<Integer>) con -> {
            Array skuArr = con.createArrayOf("varchar", skuIds);
            Array revArr = con.createArrayOf("bigint", revisions);
            Array tokenArr = con.createArrayOf("uuid", tokens);
            try (var stmt = con.prepareStatement("""
                    WITH input AS MATERIALIZED (
                        SELECT u.sku_id, u.catalog_revision, u.claim_token
                        FROM unnest(?::varchar[], ?::bigint[], ?::uuid[])
                             AS u(sku_id, catalog_revision, claim_token)
                        ORDER BY u.sku_id, u.catalog_revision
                    )
                    UPDATE readiness_publication_task t
                    SET completed_at = ?
                    FROM input i
                    WHERE t.sku_id = i.sku_id AND t.catalog_revision = i.catalog_revision
                      AND t.claim_token = i.claim_token AND t.completed_at IS NULL AND t.claimed_until > ?
                    """)) {
                stmt.setArray(1, skuArr);
                stmt.setArray(2, revArr);
                stmt.setArray(3, tokenArr);
                stmt.setTimestamp(4, tsNow);
                stmt.setTimestamp(5, tsNow);
                return stmt.executeUpdate();
            } finally {
                skuArr.free();
                revArr.free();
                tokenArr.free();
            }
        });
        return updated == null ? 0 : updated;
    }

    // ── Snapshot export ───────────────────────────────────────────────────────

    /** Current state of SKUs with active readiness, keyset-paged by SKU. */
    public List<State> registeredStates(String afterSkuId, int limit) {
        if (afterSkuId == null) {
            return jdbc.query("""
                    SELECT s.sku_id, s.is_in_stock, s.availability_revision, s.evaluated_at
                    FROM sku_availability_state s
                    JOIN search_projection_readiness r ON r.sku_id = s.sku_id AND r.revoked_at IS NULL
                    ORDER BY s.sku_id LIMIT ?""", STATE, limit);
        }
        return jdbc.query("""
                SELECT s.sku_id, s.is_in_stock, s.availability_revision, s.evaluated_at
                FROM sku_availability_state s
                JOIN search_projection_readiness r ON r.sku_id = s.sku_id AND r.revoked_at IS NULL
                WHERE s.sku_id > ? ORDER BY s.sku_id LIMIT ?""", STATE, afterSkuId, limit);
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
