package com.ecommerce.inventory.command;

import com.ecommerce.inventory.common.ApiException;
import com.ecommerce.inventory.config.InventoryProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-035: the WAL guard is opt-in; the alerts cover the default deployment. */
class WriteGuardTest {

    private static final long FREEZE_AT = 2_576_980_377L;

    private static InventoryProperties properties(boolean enabled, long freezeAt) {
        return new InventoryProperties(false, null, null, null, null,
                new InventoryProperties.Outbox(100_000, Duration.ofDays(30), 268_435_456L,
                        "inventory_published_slot", Duration.ofSeconds(15)),
                new InventoryProperties.WalGuard(enabled, freezeAt), null, null);
    }

    @Test
    void staysAlertOnlyWhenTheGuardIsDisabled() {
        WriteGuard guard = new WriteGuard(properties(false, FREEZE_AT));
        guard.updateWalRetained(FREEZE_AT * 2);

        assertThatCode(guard::assertWritable).doesNotThrowAnyException();
    }

    @Test
    void freezesWritesWhenEnabledAndRetentionReachesTheCeiling() {
        WriteGuard guard = new WriteGuard(properties(true, FREEZE_AT));
        guard.updateWalRetained(FREEZE_AT + 1);

        assertThatThrownBy(guard::assertWritable)
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("WAL retention reached its ceiling");
    }

    @Test
    void allowsWritesBelowTheCeiling() {
        WriteGuard guard = new WriteGuard(properties(true, FREEZE_AT));
        guard.updateWalRetained(FREEZE_AT - 1);

        assertThatCode(guard::assertWritable).doesNotThrowAnyException();
    }

    @Test
    void enabledGuardFailsClosedBeforeItsFirstSampleAndAfterAProbeFailure() {
        WriteGuard guard = new WriteGuard(properties(true, FREEZE_AT));
        assertThatThrownBy(guard::assertWritable).isInstanceOf(ApiException.class);
        guard.updateWalRetained(0);
        assertThatCode(guard::assertWritable).doesNotThrowAnyException();
        guard.markWalUnknown();
        assertThatThrownBy(guard::assertWritable).isInstanceOf(ApiException.class);
    }
}
