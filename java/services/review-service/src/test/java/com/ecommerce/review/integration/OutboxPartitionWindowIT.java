package com.ecommerce.review.integration;

import com.ecommerce.review.config.ReviewReadinessIndicator;
import com.ecommerce.review.repository.OutboxRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Status;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every command writes an outbox row into the partition of the current UTC month, so a
 * missing current-month partition stops every write (operations.md 2).
 *
 * <p>Partitions are never dropped automatically, so counting them cannot tell the rolling
 * window from history: once old months pile up the count stays high while the one
 * partition a write needs is absent. Readiness and the missing-partition metric therefore
 * look at the two months themselves.
 */
class OutboxPartitionWindowIT extends AbstractReviewIT {

    private static final String CURRENT_PARTITION = """
            SELECT format('review_outbox_y%sm%s',
                          to_char(date_trunc('month', now() AT TIME ZONE 'UTC'), 'YYYY'),
                          to_char(date_trunc('month', now() AT TIME ZONE 'UTC'), 'MM'))
            """;

    @Autowired
    private OutboxRepository outbox;

    @Autowired
    private ReviewReadinessIndicator readiness;

    @Test
    void theBootstrapProvidesTheCurrentAndNextMonth() {
        assertThat(outbox.windowState().currentExists()).isTrue();
        assertThat(outbox.windowState().nextExists()).isTrue();
        assertThat(outbox.windowState().complete()).isTrue();
        assertThat(readiness.health().getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void historyDoesNotHideAMissingCurrentMonth() {
        String current = jdbc.sql(CURRENT_PARTITION).query(String.class).single();
        jdbc.sql("CREATE TABLE review.review_outbox_y2020m01 PARTITION OF review.review_outbox "
                + "FOR VALUES FROM ('2020-01-01') TO ('2020-02-01')").update();
        try {
            removeEmptyPartition(current);
            assertThat(outbox.partitionNames()).hasSizeGreaterThanOrEqualTo(2);
            assertThat(outbox.windowState().currentExists()).isFalse();
            assertThat(outbox.windowState().complete()).isFalse();
            assertThat(readiness.health().getStatus()).isEqualTo(Status.DOWN);
        } finally {
            outbox.ensureMonthlyPartitions();
            removeEmptyPartition("review_outbox_y2020m01");
        }

        assertThat(outbox.windowState().complete()).isTrue();
        assertThat(readiness.health().getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void aMissingNextMonthIsReportedButTheInstanceStaysReady() {
        String next = jdbc.sql("""
                SELECT format('review_outbox_y%sm%s',
                              to_char(date_trunc('month', now() AT TIME ZONE 'UTC') + interval '1 month', 'YYYY'),
                              to_char(date_trunc('month', now() AT TIME ZONE 'UTC') + interval '1 month', 'MM'))
                """).query(String.class).single();
        try {
            removeEmptyPartition(next);
            assertThat(outbox.windowState().currentExists()).isTrue();
            assertThat(outbox.windowState().nextExists()).isFalse();
            assertThat(outbox.windowState().complete()).isFalse();
            // Writes still land in the current month, so traffic is safe; the metric alerts.
            assertThat(readiness.health().getStatus()).isEqualTo(Status.UP);
        } finally {
            outbox.ensureMonthlyPartitions();
        }
        assertThat(outbox.windowState().complete()).isTrue();
    }

    private void removeEmptyPartition(String name) {
        // Detaching an empty partition removes the receipt foreign key's dependency on it.
        jdbc.sql("ALTER TABLE review.review_outbox DETACH PARTITION review." + name).update();
        jdbc.sql("DROP TABLE review." + name).update();
    }
}
