package com.ecommerce.inventory.command;

import com.ecommerce.inventory.common.ApiException;
import com.ecommerce.inventory.config.InventoryProperties;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Fail-closed control for every mutation (operations.md §1, ADR-027, ADR-035): the manual
 * {@code inventory.write-freeze} switch, outbox backpressure, and the opt-in WAL guard. The
 * unsequenced-outbox count and the WAL retained by the CDC slot are refreshed by
 * {@code Reconciliation} rather than measured per command.
 */
@Component
public class WriteGuard {

    private final InventoryProperties properties;
    private final AtomicLong unsequencedOutbox = new AtomicLong();
    private final AtomicLong walRetained = new AtomicLong(Long.MAX_VALUE);
    private volatile long walSampledAtNanos;

    public WriteGuard(InventoryProperties properties) {
        this.properties = properties;
    }

    public void assertWritable() {
        if (properties.writeFreeze()) {
            throw ApiException.unavailable("Inventory writes are frozen by operations");
        }
        if (unsequencedOutbox.get() > properties.outbox().maxUnsequenced()) {
            throw ApiException.unavailable("Outbox backlog exceeds its safe capacity; writes fail closed");
        }
        if (!properties.walGuard().enabled()) {
            return;
        }
        boolean walSampleExpired = walSampledAtNanos == 0
                || System.nanoTime() - walSampledAtNanos > properties.outbox().relayProbeMaxAge().toNanos();
        if (walSampleExpired) {
            throw ApiException.unavailable("Inventory writes are frozen: WAL relay probe is unknown or stale");
        }
        if (walRetained.get() >= properties.walGuard().freezeAtBytes()) {
            throw ApiException.unavailable(
                    "Inventory writes are frozen: PostgreSQL WAL retention reached its ceiling");
        }
    }

    public void updateUnsequencedOutbox(long count) {
        unsequencedOutbox.set(count);
    }

    public void updateWalRetained(long bytes) {
        walRetained.set(bytes);
        walSampledAtNanos = System.nanoTime();
    }

    public void markWalUnknown() {
        walRetained.set(Long.MAX_VALUE);
        walSampledAtNanos = 0;
    }

    public long unsequencedOutbox() {
        return unsequencedOutbox.get();
    }
}
