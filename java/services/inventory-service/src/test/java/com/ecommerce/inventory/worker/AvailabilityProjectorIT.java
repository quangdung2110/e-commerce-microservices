package com.ecommerce.inventory.worker;

import com.ecommerce.inventory.config.InventoryProperties;
import com.ecommerce.inventory.integration.AbstractIntegrationTest;
import com.ecommerce.inventory.service.AvailabilityProjection;
import com.ecommerce.inventory.store.AvailabilityStore;
import com.ecommerce.inventory.store.AvailabilityStore.DirtyClaim;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@TestPropertySource(properties = "inventory.workers.projector-parallelism=2")
class AvailabilityProjectorIT extends AbstractIntegrationTest {

    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final Duration LEASE = Duration.ofSeconds(30);

    @Autowired
    private AvailabilityProjector projector;
    @Autowired
    private AvailabilityProjection projection;
    @Autowired
    private AvailabilityStore store;
    @Autowired
    private TransactionTemplate transactions;
    @Autowired
    private InventoryProperties properties;
    @Autowired
    private MeterRegistry meters;

    @Test
    void recomputationUpdatesFreshnessAndOnlyAdvancesRevisionOnStockChanges() throws Exception {
        String sku = "sku-revision";
        String warehouse = createWarehouse("Main", 0);
        receive(warehouse, sku, 1);
        jdbc.update("INSERT INTO search_projection_readiness (sku_id, catalog_revision, registered_at) VALUES (?, 1, now())",
                sku);

        var initial = transactions.execute(status -> projection.evaluate(sku, false, "trace-init", "trace-init", START));
        assertThat(initial.inStock()).isTrue();
        assertThat(initial.revision()).isEqualTo(1);

        Instant refreshedAt = START.plusSeconds(1);
        var unchanged = transactions.execute(status ->
                projection.evaluate(sku, false, "trace-refresh", "trace-refresh", refreshedAt));
        assertThat(unchanged.revision()).isEqualTo(1);
        assertThat(unchanged.evaluatedAt()).isEqualTo(refreshedAt);
        assertThat(outboxCount(sku)).isEqualTo(1);

        assertThat(reserve("order-revision", "line-1", warehouse, sku, "1").status()).isEqualTo(200);
        var changed = transactions.execute(status ->
                projection.evaluate(sku, false, "trace-change", "trace-change", refreshedAt.plusSeconds(1)));
        assertThat(changed.inStock()).isFalse();
        assertThat(changed.revision()).isEqualTo(2);
        assertThat(outboxCount(sku)).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replacedClaimCannotCommitProjectionOrModifyReplacementLease(boolean newerMark) throws Exception {
        String sku = "sku-a";
        receive(createWarehouse("Main", 0), sku, 1);
        jdbc.update("INSERT INTO search_projection_readiness (sku_id, catalog_revision, registered_at) VALUES (?, 1, now())",
                sku);
        DirtyClaim original = claimAt(START);
        if (newerMark) {
            mark(sku, START.plusSeconds(1));
        }
        DirtyClaim replacement = claimAt(START.plus(LEASE).plusSeconds(1));
        assertThat(replacement.token()).isNotEqualTo(original.token());

        assertThat(recompute(original)).isFalse();
        assertThat(store.findState(sku)).isEmpty();
        assertThat(outboxCount(sku)).isZero();
        assertThat(leaseToken(sku)).isEqualTo(replacement.token());

        assertThat(recompute(replacement)).isTrue();
        assertThat(store.findState(sku)).hasValueSatisfying(state -> assertThat(state.inStock()).isTrue());
        assertThat(outboxCount(sku)).isEqualTo(1);
    }

    @Test
    void ownedClaimReleasesLeaseAndKeepsNewerMark() {
        String sku = "sku-a";
        mark(sku, START);
        DirtyClaim first = claimAt(START.plusSeconds(1));
        mark(sku, START.plusSeconds(2));

        assertThat(recompute(first)).isTrue();
        assertThat(leaseToken(sku)).isNull();
        DirtyClaim next = claimAt(START.plusSeconds(3));
        assertThat(next.claimedSeq()).isEqualTo(first.claimedSeq() + 1);
        assertThat(next.token()).isNotEqualTo(first.token());
        assertThat(recompute(next)).isTrue();
        assertThat(store.claimDirty(1, START.plusSeconds(4), START.plusSeconds(4).plus(LEASE))).isEmpty();
    }

    @Test
    void staleClaimDoesNotDeleteRecreatedRowWithSameSequence() {
        String sku = "sku-a";
        mark(sku, START);
        DirtyClaim original = claimAt(START);
        Instant reclaimedAt = START.plus(LEASE).plusSeconds(1);
        assertThat(recompute(claimAt(reclaimedAt))).isTrue();

        mark(sku, reclaimedAt.plusSeconds(1));
        assertThat(recompute(original)).isFalse();
        DirtyClaim recreated = claimAt(reclaimedAt.plusSeconds(2));
        assertThat(recreated.claimedSeq()).isEqualTo(original.claimedSeq());
        assertThat(recreated.token()).isNotEqualTo(original.token());
    }

    @Test
    void expiredLeaseFromBeforeMigrationCanBeReclaimed() {
        mark("sku-a", START);
        jdbc.update("""
                UPDATE sku_availability_dirty
                SET claimed_seq = mark_seq, claim_started_at = ?, claimed_until = ?
                WHERE sku_id = 'sku-a'
                """, Timestamp.from(START), Timestamp.from(START.plus(LEASE)));
        assertThat(store.claimDirty(1, START, START.plus(LEASE))).isEmpty();

        DirtyClaim replacement = claimAt(START.plus(LEASE).plusSeconds(1));
        assertThat(replacement.token()).isNotNull();
        assertThat(recompute(replacement)).isTrue();
    }

    @Test
    void eachClaimUpdatesAtMostTheBatchLimit() {
        for (int i = 0; i < 48; i++) {
            mark("sku-" + i, START.plusMillis(i));
        }
        Instant claimTime = START.plusSeconds(1);
        transactions.executeWithoutResult(status -> {
            // Force nested loops so a candidate subquery cannot rely on a hash join to run once.
            jdbc.execute("SET LOCAL enable_hashjoin = off");
            jdbc.execute("SET LOCAL enable_mergejoin = off");
            jdbc.execute("SET LOCAL enable_material = off");
            for (int i = 0; i < 3; i++) {
                assertThat(store.claimDirty(16, claimTime, claimTime.plus(LEASE)))
                        .hasSize(16).extracting(DirtyClaim::skuId).doesNotHaveDuplicates();
            }
            assertThat(store.claimDirty(16, claimTime, claimTime.plus(LEASE))).isEmpty();
        });
    }

    @Test
    void coordinatorRunsTwoDistinctSkusConcurrently() {
        mark("sku-a", START);
        mark("sku-b", START);
        AvailabilityProjectorRunner runner = new AvailabilityProjectorRunner(projector, properties);
        try {
            transactions.executeWithoutResult(status -> {
                // Hold both SKU locks until both worker transactions are in flight.
                store.lockSku("sku-a");
                store.lockSku("sku-b");
                runner.start();
                await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                        assertThat(meters.get("inventory.projector.active").gauge().value()).isEqualTo(2));
            });
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                assertThat(store.findState("sku-a")).isPresent();
                assertThat(store.findState("sku-b")).isPresent();
            });
        } finally {
            runner.stop();
        }
    }

    @Test
    void commitsGroupTogetherAndLeavesNewerMarkClaimable() throws Exception {
        String warehouse = createWarehouse("Main", 0);
        for (String sku : List.of("sku-a", "sku-b")) {
            mark(sku, START);
            receive(warehouse, sku, 1);
            jdbc.update("INSERT INTO search_projection_readiness (sku_id, catalog_revision, registered_at) VALUES (?, 1, now())", sku);
        }
        var claims = store.claimDirty(2, START.plusSeconds(1), START.plusSeconds(1).plus(LEASE));
        mark("sku-b", START.plusSeconds(2));

        assertThat(projector.recomputeBatch(claims, System.nanoTime())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT xmin::text) FROM outbox_event", Integer.class)).isEqualTo(1);
        assertThat(outboxCount("sku-a")).isEqualTo(1);
        assertThat(outboxCount("sku-b")).isEqualTo(1);
        assertThat(claimAt(START.plusSeconds(3)).skuId()).isEqualTo("sku-b");
    }

    @Test
    void groupWithReplacedLeaseFallsBackWithoutCommittingStaleFact() throws Exception {
        String warehouse = createWarehouse("Main", 0);
        mark("sku-a", START);
        receive(warehouse, "sku-a", 1);
        var stale = claimAt(START);
        mark("sku-b", START.plusSeconds(1));
        receive(warehouse, "sku-b", 1);
        for (String sku : List.of("sku-a", "sku-b")) {
            jdbc.update("INSERT INTO search_projection_readiness (sku_id, catalog_revision, registered_at) VALUES (?, 1, now())", sku);
        }
        var reclaimedAt = START.plus(LEASE).plusSeconds(1);
        var replacement = claimAt(reclaimedAt);
        var valid = claimAt(reclaimedAt);
        assertThat(replacement.skuId()).isEqualTo("sku-a");
        assertThat(valid.skuId()).isEqualTo("sku-b");

        assertThat(projector.recomputeBatch(List.of(stale, valid), System.nanoTime())).isEqualTo(1);
        assertThat(store.findState("sku-a")).isEmpty();
        assertThat(outboxCount("sku-a")).isZero();
        assertThat(leaseToken("sku-a")).isEqualTo(replacement.token());
        assertThat(outboxCount("sku-b")).isEqualTo(1);
        assertThat(recompute(replacement)).isTrue();
        assertThat(outboxCount("sku-a")).isEqualTo(1);
    }

    private DirtyClaim claimAt(Instant now) {
        return store.claimDirty(1, now, now.plus(LEASE)).getFirst();
    }

    private void mark(String sku, Instant now) {
        store.markDirty(sku, now, "corr-test", "cause-test");
    }

    private boolean recompute(DirtyClaim claim) {
        return projector.recompute(claim, System.nanoTime());
    }

    private UUID leaseToken(String sku) {
        return jdbc.queryForObject("SELECT claim_token FROM sku_availability_dirty WHERE sku_id = ?", UUID.class, sku);
    }

    private long outboxCount(String sku) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE sku_id = ?", Long.class, sku);
    }
}
