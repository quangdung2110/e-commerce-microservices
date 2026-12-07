package com.ecommerce.inventory.worker;

import com.ecommerce.inventory.integration.AbstractIntegrationTest;
import com.ecommerce.inventory.store.AvailabilityStore;
import com.ecommerce.inventory.store.AvailabilityStore.PublicationTask;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@TestPropertySource(properties = "inventory.workers.readiness-parallelism=2")
class ReadinessPublisherIT extends AbstractIntegrationTest {

    @Autowired private ReadinessPublisher publisher;
    @Autowired private AvailabilityStore store;
    @Autowired private TransactionTemplate transactions;
    @Autowired private MeterRegistry meters;

    @Test
    void reclaimedTaskRollsBackAnOlderWorkersSnapshot() throws Exception {
        String sku = "sku-reclaim";
        receive(createWarehouse("Main", 0), sku, 1);
        register(sku, 1);
        Instant now = Instant.now();
        PublicationTask original = claimOne(now);
        jdbc.update("UPDATE readiness_publication_task SET claimed_until = now() - interval '1 second' WHERE sku_id = ?", sku);
        PublicationTask replacement = claimOne(Instant.now());
        assertThat(replacement.claimToken()).isNotEqualTo(original.claimToken());

        assertThat(publisher.publish(original, System.nanoTime())).isFalse();
        assertThat(store.findState(sku)).isEmpty();
        assertThat(eventsFor(sku)).isZero();
        assertThat(openTasks(sku)).isEqualTo(1);

        assertThat(publisher.publish(replacement, System.nanoTime())).isTrue();
        assertThat(publisher.publish(replacement, System.nanoTime())).isFalse();
        assertThat(store.findState(sku)).hasValueSatisfying(state -> assertThat(state.inStock()).isTrue());
        assertThat(eventsFor(sku)).isEqualTo(1);
        assertThat(openTasks(sku)).isZero();
    }

    @Test
    void revokedReadinessCompletesWithoutPublishingAndNewerRegistrationPublishes() throws Exception {
        String sku = "sku-revoked";
        receive(createWarehouse("Main", 0), sku, 2);
        register(sku, 1);
        PublicationTask old = claimOne(Instant.now());
        store.revokeReadiness(sku, 2, Instant.now());

        assertThat(publisher.publish(old, System.nanoTime())).isTrue();
        assertThat(eventsFor(sku)).isZero();
        assertThat(openTasks(sku)).isZero();

        register(sku, 3);
        assertThat(publisher.runOnce()).isEqualTo(1);
        assertThat(publisher.runOnce()).isZero();
        assertThat(eventsFor(sku)).isEqualTo(1);
        assertThat(openTasks(sku)).isZero();
    }

    @Test
    void runsTwoDistinctSkusConcurrentlyFromOneClaim() throws Exception {
        register("sku-a", 1);
        register("sku-b", 1);
        CompletableFuture<Integer> published = transactions.execute(status -> {
            store.lockSku("sku-a");
            store.lockSku("sku-b");
            CompletableFuture<Integer> work = CompletableFuture.supplyAsync(publisher::runOnce);
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertThat(meters.get("inventory.readiness.active").gauge().value()).isEqualTo(2));
            return work;
        });
        assertThat(published.get(10, TimeUnit.SECONDS)).isEqualTo(2);
        assertThat(openTasks("sku-a")).isZero();
        assertThat(openTasks("sku-b")).isZero();
        assertThat(eventsFor("sku-a")).isEqualTo(1);
        assertThat(eventsFor("sku-b")).isEqualTo(1);
    }

    @Test
    void commitsSetBasedReadinessChunkInOneTransactionAndFallsBackOnStaleClaim() throws Exception {
        String wh = createWarehouse("Main", 0);
        receive(wh, "sku-1", 3);
        receive(wh, "sku-2", 5);
        register("sku-1", 1);
        register("sku-2", 1);
        Instant now = Instant.now();
        List<PublicationTask> batch = transactions.execute(status ->
                store.claimPublicationTasks(2, now, now.plusSeconds(30)));
        assertThat(publisher.publishChunk(batch, System.nanoTime())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT xmin::text) FROM outbox_event", Integer.class))
                .isEqualTo(1);
        assertThat(openTasks("sku-1")).isZero();
        assertThat(openTasks("sku-2")).isZero();

        // Now verify stale claim inside a multi-SKU chunk triggers rollback and safe per-task fallback.
        receive(wh, "sku-3", 2);
        receive(wh, "sku-4", 4);
        register("sku-3", 1);
        register("sku-4", 1);
        PublicationTask stale = claimOne(Instant.now());
        jdbc.update("UPDATE readiness_publication_task SET claimed_until = now() - interval '1 second' WHERE sku_id = ?",
                stale.skuId());
        PublicationTask replacement = claimOne(Instant.now());
        PublicationTask valid = claimOne(Instant.now());
        assertThat(replacement.skuId()).isEqualTo(stale.skuId());

        assertThat(publisher.publishChunk(List.of(stale, valid), System.nanoTime())).isEqualTo(1);
        assertThat(eventsFor(stale.skuId())).isZero();
        assertThat(openTasks(stale.skuId())).isEqualTo(1);
        assertThat(eventsFor(valid.skuId())).isEqualTo(1);
        assertThat(openTasks(valid.skuId())).isZero();

        assertThat(publisher.publish(replacement, System.nanoTime())).isTrue();
        assertThat(eventsFor(replacement.skuId())).isEqualTo(1);
        assertThat(openTasks(replacement.skuId())).isZero();
    }

    private void register(String sku, long revision) {
        transactions.executeWithoutResult(status -> store.registerReadiness(Map.of(sku, revision), Instant.now()));
    }

    private PublicationTask claimOne(Instant now) {
        return transactions.execute(status -> store.claimPublicationTasks(1, now, now.plusSeconds(30))).getFirst();
    }

    private int eventsFor(String sku) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE sku_id = ?", Integer.class, sku);
    }

    private int openTasks(String sku) {
        return jdbc.queryForObject("SELECT count(*) FROM readiness_publication_task WHERE sku_id = ? AND completed_at IS NULL",
                Integer.class, sku);
    }
}
