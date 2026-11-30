package com.ecommerce.inventory.worker;

import com.ecommerce.inventory.command.WriteGuard;
import com.ecommerce.inventory.config.InventoryProperties;
import com.ecommerce.inventory.store.OutboxStore;
import com.ecommerce.inventory.store.ReservationStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ADR-035: published_event is the manual replay source, and the connector runs with
 * {@code snapshot.mode=no_data}, so retention must pause whenever the relay signal is unknown,
 * abandoned or behind — and resume only when the slot is confirmed healthy.
 */
class ReconciliationRetentionTest {

    private static final String SLOT = "inventory_published_slot";
    private static final long PAUSE_ABOVE = 268_435_456L;

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final OutboxStore outbox = mock(OutboxStore.class);
    private final WriteGuard writeGuard = mock(WriteGuard.class);
    private final TransactionTemplate transactions = mock(TransactionTemplate.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private Reconciliation reconciliation;
    private final Clock clock = mock(Clock.class);
    private static final Instant NOW = Instant.parse("2026-11-27T00:00:00Z");

    @BeforeEach
    void setUp() {
        InventoryProperties properties = new InventoryProperties(false, null, null, null, null,
                new InventoryProperties.Outbox(100_000, Duration.ofDays(30), PAUSE_ABOVE, SLOT, Duration.ofSeconds(15)),
                new InventoryProperties.WalGuard(false, 0), null, null);
        reconciliation = new Reconciliation(jdbc, outbox, mock(ReservationStore.class), writeGuard,
                transactions, clock, properties, meters);
        when(clock.instant()).thenReturn(NOW);
        when(clock.getZone()).thenReturn(ZoneOffset.UTC);
        when(outbox.unsequencedCount()).thenReturn(0L);
        when(outbox.oldestUnsequencedAt()).thenReturn(null);
        when(jdbc.queryForObject(anyString(), eq(Long.class))).thenReturn(0L);
        when(jdbc.queryForObject(anyString(), eq(Timestamp.class))).thenReturn(null);
        doAnswer(inv -> {
            Consumer<?> body = inv.getArgument(0);
            body.accept(null);
            return null;
        }).when(transactions).executeWithoutResult(any());
    }

    private void stubSlot(Reconciliation.RelaySlot slot) {
        when(jdbc.queryForObject(anyString(),
                ArgumentMatchers.<RowMapper<Reconciliation.RelaySlot>>any(), eq(SLOT))).thenReturn(slot);
    }

    private double paused() {
        return meters.get("inventory_retention_paused").gauge().value();
    }

    @Test
    void pausesRetentionBeforeTheFirstProbeSoItCannotDeleteUnprovenEvidence() {
        reconciliation.applyRetention();

        assertThat(paused()).isEqualTo(1);
        verify(outbox, never()).purgePublishedBefore(any());
    }

    @Test
    void keepsRetentionPausedWhenTheSlotCannotBeRead() {
        when(jdbc.queryForObject(anyString(),
                ArgumentMatchers.<RowMapper<Reconciliation.RelaySlot>>any(), eq(SLOT)))
                .thenThrow(new DataAccessResourceFailureException("permission denied for pg_replication_slots"));

        reconciliation.refreshBacklog();
        reconciliation.applyRetention();

        assertThat(paused()).isEqualTo(1);
        verify(outbox, never()).purgePublishedBefore(any());
    }

    @Test
    void keepsRetentionPausedWhenTheConsumerIsAbandoned() {
        stubSlot(new Reconciliation.RelaySlot(false, 12_000_000L, 0, -1, "reserved"));

        reconciliation.refreshBacklog();
        reconciliation.applyRetention();

        assertThat(paused()).isEqualTo(1);
        assertThat(meters.get("inventory_outbox_relay_slot_active").gauge().value()).isZero();
        verify(outbox, never()).purgePublishedBefore(any());
    }

    @Test
    void pausesRetentionWhileTheConsumerIsBehind() {
        stubSlot(new Reconciliation.RelaySlot(true, 900_000_000L, PAUSE_ABOVE + 1, -1, "reserved"));

        reconciliation.refreshBacklog();
        reconciliation.applyRetention();

        assertThat(paused()).isEqualTo(1);
        assertThat(meters.get("inventory_outbox_wal_retained_bytes").gauge().value())
                .isEqualTo(900_000_000d);
        verify(writeGuard).updateWalRetained(900_000_000L);
        verify(outbox, never()).purgePublishedBefore(any());
    }

    @Test
    void preservesReplaySourceWhenTheRequiredSlotIsMissing() {
        when(jdbc.queryForObject(anyString(),
                ArgumentMatchers.<RowMapper<Reconciliation.RelaySlot>>any(), eq(SLOT)))
                .thenThrow(new EmptyResultDataAccessException(1));

        reconciliation.refreshBacklog();
        reconciliation.applyRetention();

        assertThat(paused()).isEqualTo(1);
        assertThat(meters.get("inventory_outbox_relay_slot_present").gauge().value()).isZero();
        verify(outbox, never()).purgePublishedBefore(any());
    }

    @Test
    void purgesWhenTheRelayIsConfirmedHealthy() {
        stubSlot(new Reconciliation.RelaySlot(true, 12_000_000L, 0, -1, "reserved"));

        reconciliation.refreshBacklog();
        reconciliation.applyRetention();

        assertThat(paused()).isZero();
        verify(outbox).purgePublishedBefore(any());
    }

    @Test
    void invalidatesAPreviouslyHealthyProbeWhenTheNextProbeFails() {
        stubSlot(new Reconciliation.RelaySlot(true, 12_000_000L, 0, -1, "reserved"));
        reconciliation.refreshBacklog();
        when(jdbc.queryForObject(anyString(),
                ArgumentMatchers.<RowMapper<Reconciliation.RelaySlot>>any(), eq(SLOT)))
                .thenThrow(new DataAccessResourceFailureException("probe failed"));
        reconciliation.refreshBacklog();
        reconciliation.applyRetention();
        assertThat(paused()).isEqualTo(1);
        verify(outbox, never()).purgePublishedBefore(any());
    }

    @Test
    void pausesWhenAHealthySampleExpires() {
        stubSlot(new Reconciliation.RelaySlot(true, 0, 0, 1000, "reserved"));
        reconciliation.refreshBacklog();
        when(clock.instant()).thenReturn(NOW.plusSeconds(16));
        reconciliation.applyRetention();
        assertThat(paused()).isEqualTo(1);
        verify(outbox, never()).purgePublishedBefore(any());
    }

    @Test
    void disappearanceInvalidatesAPreviouslyHealthySlot() {
        stubSlot(new Reconciliation.RelaySlot(true, 0, 0, 1000, "reserved"));
        reconciliation.refreshBacklog();
        when(jdbc.queryForObject(anyString(),
                ArgumentMatchers.<RowMapper<Reconciliation.RelaySlot>>any(), eq(SLOT)))
                .thenThrow(new EmptyResultDataAccessException(1));
        reconciliation.refreshBacklog();
        reconciliation.applyRetention();
        assertThat(paused()).isEqualTo(1);
        verify(outbox, never()).purgePublishedBefore(any());
    }

    @Test
    void preservesOldUnverifiedEventsEvenWithAnActiveSlotAndTinyLag() {
        stubSlot(new Reconciliation.RelaySlot(true, 100, 100, 1000, "reserved"));
        when(outbox.oldestUnverifiedAt()).thenReturn(NOW.minus(Duration.ofDays(31)));
        reconciliation.refreshBacklog();
        reconciliation.applyRetention();
        assertThat(paused()).isEqualTo(1);
        verify(outbox, never()).purgePublishedBefore(any());
    }

    @Test
    void aReplacementSlotDoesNotProveOldEventsWereDelivered() {
        stubSlot(new Reconciliation.RelaySlot(false, 0, 0, -1, "lost"));
        when(outbox.oldestUnverifiedAt()).thenReturn(NOW.minus(Duration.ofDays(31)));
        reconciliation.refreshBacklog();
        stubSlot(new Reconciliation.RelaySlot(true, 0, 0, 1000, "reserved"));
        reconciliation.refreshBacklog();
        reconciliation.applyRetention();
        verify(outbox, never()).purgePublishedBefore(any());
        assertThat(paused()).isEqualTo(1);
    }
}
