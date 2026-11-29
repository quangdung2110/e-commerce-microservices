package com.ecommerce.inventory.worker;

import com.ecommerce.inventory.config.InventoryProperties;
import com.ecommerce.inventory.integration.AbstractIntegrationTest;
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
    private AvailabilityStore store;
    @Autowired
    private TransactionTemplate transactions;
    @Autowired
    private InventoryProperties properties;
    @Autowired
    private MeterRegistry meters;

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
