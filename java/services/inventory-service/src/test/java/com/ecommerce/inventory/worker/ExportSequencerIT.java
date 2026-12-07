package com.ecommerce.inventory.worker;

import com.ecommerce.inventory.integration.AbstractIntegrationTest;
import com.ecommerce.inventory.store.OutboxStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.TestPropertySource;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestPropertySource(properties = "inventory.workers.sequencer-batch-size=2")
class ExportSequencerIT extends AbstractIntegrationTest {

    @Autowired private ExportSequencer sequencer;
    @Autowired private OutboxStore outbox;

    @Test
    void sequencesABoundedBatchInOutboxOrderAndPreservesTheEnvelope() {
        UUID first = append("first");
        UUID second = append("second");
        UUID third = append("third");

        assertThat(sequencer.runOnce()).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT event_id FROM published_event ORDER BY sequence", UUID.class))
                .containsExactly(first, second);
        assertThat(jdbc.queryForList("SELECT message_key FROM published_event ORDER BY sequence", String.class))
                .containsExactly("first", "second");
        assertThat(jdbc.queryForList("SELECT payload->'data'->>'fixture' FROM published_event ORDER BY sequence",
                String.class)).containsExactly("first", "second");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE sequence IS NULL", Integer.class))
                .isEqualTo(1);

        assertThat(sequencer.runOnce()).isEqualTo(1);
        assertThat(sequencer.runOnce()).isZero();
        assertThat(jdbc.queryForList("SELECT event_id FROM published_event ORDER BY sequence", UUID.class))
                .containsExactly(first, second, third);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_event", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM published_event p
                WHERE p.sequence = (p.payload->>'sequence')::bigint
                  AND p.payload->'data'->>'fixture' = p.message_key
                """, Integer.class)).isEqualTo(3);
    }

    @Test
    void aFailedInsertLeavesTheWholeBatchAvailableForRetry() {
        UUID first = append("first");
        UUID second = append("second");
        jdbc.execute("ALTER TABLE published_event ADD CONSTRAINT reject_fixture CHECK (message_key <> 'second')");
        try {
            assertThatThrownBy(sequencer::runOnce).isInstanceOf(DataIntegrityViolationException.class);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM published_event", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE sequence IS NULL", Integer.class))
                    .isEqualTo(2);
        } finally {
            jdbc.execute("ALTER TABLE published_event DROP CONSTRAINT reject_fixture");
        }

        assertThat(sequencer.runOnce()).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT event_id FROM published_event ORDER BY sequence", UUID.class))
                .containsExactly(first, second);
    }

    @Test
    void replacementLeaseFencesAnAlreadyAcquiredToken() {
        append("first");
        Long original = sequencer.acquireLease();
        assertThat(original).isNotNull();
        jdbc.update("UPDATE worker_lease SET holder = 'replacement', fencing_token = fencing_token + 1 "
                + "WHERE lease_name = ?", ExportSequencer.LEASE);

        assertThat(sequencer.sequenceBatch(original)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM published_event", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE sequence IS NULL", Integer.class))
                .isEqualTo(1);
    }

    private UUID append(String sku) {
        UUID id = UUID.randomUUID();
        var payload = objectMapper.createObjectNode();
        payload.put("id", id.toString());
        payload.putObject("data").put("fixture", sku);
        outbox.append(id, "t.inventory.stock.events.v1", sku, "fixture.v1", sku, payload, Instant.now());
        return id;
    }
}
