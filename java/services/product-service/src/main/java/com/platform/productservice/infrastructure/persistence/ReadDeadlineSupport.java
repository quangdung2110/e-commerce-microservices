package com.platform.productservice.infrastructure.persistence;

import com.platform.productservice.common.RequestCorrelation;
import io.grpc.Context;
import io.grpc.Deadline;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Enforces caller deadlines at the PostgreSQL layer using transaction-local {@code statement_timeout}
 * so abandoned HTTP/gRPC reads never keep holding Hikari connections or CPU after the caller timed out.
 */
@Component
public class ReadDeadlineSupport {

    private static final long MIN_TIMEOUT_MS = 50L;
    private static final long MAX_TIMEOUT_MS = 10_000L;

    @PersistenceContext
    private EntityManager entityManager;

    public void applyHttpCallerDeadline() {
        RequestCorrelation current = RequestCorrelation.current();
        if (current == null || current.timeoutMs() == null) {
            return;
        }
        Duration remaining = current.remaining();
        if (remaining == null) {
            return;
        }
        applyStatementTimeoutMs(remaining.toMillis());
    }

    public void applyGrpcCallerDeadline() {
        Deadline deadline = Context.current().getDeadline();
        if (deadline == null) {
            return;
        }
        applyStatementTimeoutMs(deadline.timeRemaining(TimeUnit.MILLISECONDS));
    }

    private void applyStatementTimeoutMs(long remainingMs) {
        long clamped = Math.max(MIN_TIMEOUT_MS, Math.min(MAX_TIMEOUT_MS, remainingMs));
        entityManager.createNativeQuery("SELECT set_config('statement_timeout', :timeout, true)")
                .setParameter("timeout", clamped + "ms")
                .getSingleResult();
    }
}
