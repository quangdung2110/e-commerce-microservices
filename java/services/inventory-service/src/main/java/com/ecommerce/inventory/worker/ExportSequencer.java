package com.ecommerce.inventory.worker;

import com.ecommerce.inventory.config.InventoryProperties;
import com.ecommerce.inventory.config.PoolContext;
import com.ecommerce.inventory.store.OutboxStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * Single fenced export sequencer (ADR-022). It holds the {@code export-sequencer} lease and
 * in each short transaction re-checks holder and fencing token under a row lock, takes
 * committed unsequenced outbox rows in {@code outbox_id} order, assigns the next export
 * sequence and moves the finalized CloudEvent into {@code published_event}. Because the
 * lease row lock serializes sequencer transactions, a reader past sequence N never later
 * sees a new fact {@code <= N}; a stale instance whose lease was taken cannot assign.
 */
@Component
public class ExportSequencer {

    static final String LEASE = "export-sequencer";

    private final JdbcTemplate jdbc;
    private final OutboxStore outbox;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final InventoryProperties.Workers settings;
    private final String instanceId;
    private volatile long cachedLeaseValidUntilNanos;

    public ExportSequencer(JdbcTemplate jdbc, OutboxStore outbox, TransactionTemplate transactions, Clock clock,
                           InventoryProperties properties) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.transactions = transactions;
        this.clock = clock;
        this.settings = properties.workers();
        this.instanceId = properties.workers().instanceId();
    }

    /**
     * Sequences one batch inside a single fenced transaction, avoiding redundant lease-only
     * commits on idle ticks while still renewing the lease well before expiry.
     *
     * @return number of facts sequenced; 0 when idle or when this instance does not hold the lease
     */
    public int runOnce() {
        return PoolContext.useWorker(() -> {
            long nowNanos = System.nanoTime();
            boolean leaseFresh = cachedLeaseValidUntilNanos > nowNanos;
            if (leaseFresh && !outbox.hasUnsequenced()) {
                return 0;
            }
            long ttlMillis = settings.sequencerLeaseTtl().toMillis();
            Integer count = transactions.execute(status -> {
                if (settings.asyncCommit()) {
                    jdbc.execute("SET LOCAL synchronous_commit = off");
                }
                List<Long> tokens = jdbc.queryForList("""
                        UPDATE worker_lease
                        SET fencing_token = CASE WHEN holder = ? THEN fencing_token ELSE fencing_token + 1 END,
                            holder = ?, expires_at = now() + (? * interval '1 millisecond')
                        WHERE lease_name = ? AND (holder = ? OR expires_at < now())
                        RETURNING fencing_token
                        """, Long.class, instanceId, instanceId, ttlMillis, LEASE, instanceId);
                if (tokens == null || tokens.isEmpty()) {
                    cachedLeaseValidUntilNanos = 0;
                    return 0;
                }
                // Renew again after half the lease TTL even when idle.
                cachedLeaseValidUntilNanos = System.nanoTime() + (ttlMillis * 500_000L);
                Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
                return outbox.sequenceBatch(settings.sequencerBatchSize(), now);
            });
            return count == null ? 0 : count;
        });
    }

    /** Takes or renews the lease; a new holder increments the fencing token. */
    Long acquireLease() {
        long ttlMillis = settings.sequencerLeaseTtl().toMillis();
        List<Long> tokens = PoolContext.useWorker(() -> transactions.execute(status -> jdbc.queryForList("""
                UPDATE worker_lease
                SET fencing_token = CASE WHEN holder = ? THEN fencing_token ELSE fencing_token + 1 END,
                    holder = ?, expires_at = now() + (? * interval '1 millisecond')
                WHERE lease_name = ? AND (holder = ? OR expires_at < now())
                RETURNING fencing_token
                """, Long.class, instanceId, instanceId, ttlMillis, LEASE, instanceId)));
        return tokens == null || tokens.isEmpty() ? null : tokens.get(0);
    }

    int sequenceBatch(long token) {
        Integer count = PoolContext.useWorker(() -> transactions.execute(status -> {
            if (settings.asyncCommit()) {
                jdbc.execute("SET LOCAL synchronous_commit = off");
            }
            Boolean valid = jdbc.queryForObject("""
                    SELECT holder = ? AND fencing_token = ? AND expires_at > now()
                    FROM worker_lease WHERE lease_name = ? FOR UPDATE
                    """, Boolean.class, instanceId, token, LEASE);
            if (!Boolean.TRUE.equals(valid)) {
                return 0;
            }
            Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
            return outbox.sequenceBatch(settings.sequencerBatchSize(), now);
        }));
        return count == null ? 0 : count;
    }
}
