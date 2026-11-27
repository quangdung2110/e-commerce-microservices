package com.ecommerce.inventory.integration;

import com.ecommerce.inventory.store.OutboxStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class OutboxRetentionIT extends AbstractIntegrationTest {
    @Autowired
    OutboxStore outbox;
    @Autowired
    TransactionTemplate transactions;

    private void appendOldEvent(long sequence) {
        jdbc.update("""
                INSERT INTO published_event(sequence,event_id,topic,message_key,event_type,payload,created_at)
                VALUES (?,?,'t.inventory.stock.events.v1','fixture','fixture.v1','{}',now()-interval '31 days')
                """, sequence, UUID.randomUUID());
    }

    @Test
    void oldUnverifiedFactsRemainEvenWhenTheWalSlotHasBeenReplaced() {
        appendOldEvent(1);
        Integer purged = transactions.execute(status -> outbox.purgePublishedBefore(Instant.now().minus(Duration.ofDays(30))));
        assertThat(purged).isZero();
        assertThat(outbox.retentionFloor()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM published_event", Integer.class)).isEqualTo(1);
    }

    @Test
    void onlyTheKafkaVerifiedPrefixMayBePurged() {
        appendOldEvent(1);
        appendOldEvent(2);
        appendOldEvent(3);
        jdbc.update("UPDATE export_retention SET kafka_verified_sequence=2 WHERE id=1");
        Integer purged = transactions.execute(status -> outbox.purgePublishedBefore(Instant.now().minus(Duration.ofDays(30))));
        assertThat(purged).isEqualTo(2);
        assertThat(outbox.retentionFloor()).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT sequence FROM published_event", Long.class)).containsExactly(3L);
    }
}
