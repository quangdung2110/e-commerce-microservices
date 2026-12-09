package com.ecommerce.checkout.resilience;

import com.ecommerce.checkout.problem.ApiException;
import com.ecommerce.checkout.problem.ProblemCode;
import com.ecommerce.checkout.service.Failures;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Non-blocking adaptive concurrency limiter (AIMD + latency-gradient) for the Checkout Preview
 * fan-out stage. Runs strictly <em>after</em> the Redis {@code peek_preview} fast-path so
 * idempotent replays, mismatches and in-flight checks are never queued or throttled.
 *
 * <p>Unlike a fixed local cap, the limit dynamically scales up under healthy downstream latency
 * (additive increase up to {@code maxLimit}) and backs off smoothly when latency inflates or
 * downstream timeouts/bulkhead rejections occur (multiplicative decrease down to {@code minLimit}).
 * Active consistently on both Compose and Kubernetes.
 */
@Component
public class PreviewConcurrencyLimiter {

    private final boolean enabled;
    private final int minLimit;
    private final int maxLimit;
    private final int maxQueued;
    private final Duration maxWait;
    private final Duration minExecutionReserve;
    private final Failures failures;
    private final MeterRegistry meters;

    private final ReentrantLock lock = new ReentrantLock();
    private final Deque<Waiter> queue = new ArrayDeque<>();
    private int currentLimit;
    private int inFlight;
    private double rttMinMs = 0.0;
    private double rttEwmaMs = 0.0;
    private int healthyStreak = 0;

    public PreviewConcurrencyLimiter(
            Failures failures,
            MeterRegistry meters,
            @Value("${checkout.preview.concurrency.enabled:true}") boolean enabled,
            @Value("${checkout.preview.concurrency.min-limit:8}") int minLimit,
            @Value("${checkout.preview.concurrency.initial-limit:16}") int initialLimit,
            @Value("${checkout.preview.concurrency.max-limit:48}") int maxLimit,
            @Value("${checkout.preview.concurrency.max-queued:64}") int maxQueued,
            @Value("${checkout.preview.concurrency.max-wait:1000ms}") Duration maxWait,
            @Value("${checkout.preview.concurrency.min-execution-reserve:600ms}") Duration minExecutionReserve) {
        this.enabled = enabled;
        this.minLimit = Math.max(1, minLimit);
        this.maxLimit = Math.max(this.minLimit, maxLimit);
        this.currentLimit = Math.clamp(initialLimit, this.minLimit, this.maxLimit);
        this.maxQueued = Math.max(0, maxQueued);
        this.maxWait = maxWait == null ? Duration.ofSeconds(1) : maxWait;
        this.minExecutionReserve = minExecutionReserve == null ? Duration.ofMillis(600) : minExecutionReserve;
        this.failures = failures;
        this.meters = meters;

        Gauge.builder("checkout.preview.concurrency.limit", this, l -> l.currentLimit)
                .description("Current adaptive concurrency limit for Preview fan-out")
                .register(meters);
        Gauge.builder("checkout.preview.concurrency.in_flight", this, l -> l.inFlight)
                .description("Active Preview fan-outs holding an adaptive concurrency permit")
                .register(meters);
        Gauge.builder("checkout.preview.concurrency.queued", this, l -> l.queue.size())
                .description("Preview fan-outs queued waiting for an adaptive concurrency permit")
                .register(meters);
    }

    /** Executes {@code work} under an adaptive permit; never blocks the calling event-loop thread. */
    public <T> Mono<T> execute(Deadline deadline, Supplier<Mono<T>> work) {
        if (!enabled) {
            return Mono.defer(work);
        }
        return Mono.defer(() -> {
            Waiter waiter = tryAcquireOrQueue();
            if (waiter == null) {
                // Fast immediate admission
                recordOutcome("admitted_immediate");
                return runWithPermit(work);
            }
            if (waiter == Waiter.REJECTED) {
                recordOutcome("queue_full");
                return Mono.error(failures.unavailable(ProblemCode.CHECKOUT_UNAVAILABLE));
            }
            Duration remaining = deadline.remaining();
            Duration waitBudget = remaining.minus(minExecutionReserve);
            if (waitBudget.compareTo(maxWait) > 0) {
                waitBudget = maxWait;
            }
            if (waitBudget.isNegative() || waitBudget.isZero()) {
                cancelWaiter(waiter);
                recordOutcome("wait_budget_exhausted");
                return Mono.error(failures.unavailable(ProblemCode.CHECKOUT_UNAVAILABLE));
            }
            Duration effectiveWait = waitBudget;
            return Mono.defer(() -> {
                Disposable timer = Schedulers.parallel().schedule(() -> {
                    if (cancelWaiter(waiter)) {
                        waiter.sink.tryEmitError(new QueueTimeoutException());
                    }
                }, effectiveWait.toMillis(), TimeUnit.MILLISECONDS);
                return waiter.sink.asMono()
                        .doFinally(sig -> timer.dispose())
                        .doOnCancel(() -> {
                            if (cancelWaiter(waiter)) {
                                recordOutcome("wait_cancelled");
                            } else if (waiter.granted.compareAndSet(true, false)) {
                                // Permit was handed over concurrently with cancellation; release immediately.
                                release(0, false);
                            }
                        })
                        .onErrorResume(QueueTimeoutException.class, e -> {
                            recordOutcome("wait_timeout");
                            return Mono.error(failures.unavailable(ProblemCode.CHECKOUT_UNAVAILABLE));
                        })
                        .then(Mono.defer(() -> {
                            if (waiter.granted.compareAndSet(true, false)) {
                                recordOutcome("admitted_queued");
                                return runWithPermit(work);
                            }
                            return Mono.error(failures.unavailable(ProblemCode.CHECKOUT_UNAVAILABLE));
                        }));
            });
        });
    }

    private <T> Mono<T> runWithPermit(Supplier<Mono<T>> work) {
        return Mono.defer(() -> {
            long startedNanos = System.nanoTime();
            AtomicBoolean released = new AtomicBoolean(false);
            AtomicBoolean congested = new AtomicBoolean(false);
            return Mono.defer(work)
                    .doOnError(err -> {
                        if (isCongestionError(err)) {
                            congested.set(true);
                        }
                    })
                    .doFinally(sig -> {
                        if (released.compareAndSet(false, true)) {
                            double rttMs = (System.nanoTime() - startedNanos) / 1_000_000.0;
                            boolean cancelled = sig == reactor.core.publisher.SignalType.CANCEL;
                            release(cancelled ? 0.0 : rttMs, congested.get());
                        }
                    });
        });
    }

    private static boolean isCongestionError(Throwable err) {
        if (err instanceof ApiException api) {
            return api.problem().code() == ProblemCode.CHECKOUT_UNAVAILABLE;
        }
        return true;
    }

    private Waiter tryAcquireOrQueue() {
        lock.lock();
        try {
            if (inFlight < currentLimit && queue.isEmpty()) {
                inFlight++;
                return null;
            }
            if (queue.size() >= maxQueued) {
                return Waiter.REJECTED;
            }
            Waiter waiter = new Waiter();
            queue.addLast(waiter);
            return waiter;
        } finally {
            lock.unlock();
        }
    }

    private boolean cancelWaiter(Waiter waiter) {
        lock.lock();
        try {
            if (waiter.active.compareAndSet(true, false)) {
                queue.remove(waiter);
                return true;
            }
            return false;
        } finally {
            lock.unlock();
        }
    }

    private void release(double rttMs, boolean congested) {
        Waiter next = null;
        lock.lock();
        try {
            if (rttMs > 0.0 || congested) {
                adaptLocked(rttMs, congested);
            }
            if (inFlight <= currentLimit) {
                while (!queue.isEmpty()) {
                    Waiter candidate = queue.pollFirst();
                    if (candidate.active.compareAndSet(true, false)) {
                        candidate.granted.set(true);
                        next = candidate;
                        break;
                    }
                }
            }
            if (next == null) {
                inFlight = Math.max(0, inFlight - 1);
            }
        } finally {
            lock.unlock();
        }
        if (next != null) {
            next.sink.tryEmitEmpty();
        }
    }

    /** AIMD + latency-gradient update under lock (O(1) arithmetic). */
    private void adaptLocked(double rttMs, boolean congested) {
        if (congested) {
            healthyStreak = 0;
            int decreased = Math.max(minLimit, (int) Math.floor(currentLimit * 0.8));
            currentLimit = Math.min(currentLimit, decreased == currentLimit && currentLimit > minLimit
                    ? currentLimit - 1 : decreased);
            return;
        }
        if (rttMs <= 0.0) {
            return;
        }
        if (rttMinMs == 0.0 || rttMs < rttMinMs) {
            rttMinMs = rttMs;
        } else {
            // Gently relax rttMin upward so baseline adapts to shifting host load over time.
            rttMinMs = rttMinMs * 0.995 + rttMs * 0.005;
        }
        rttEwmaMs = rttEwmaMs == 0.0 ? rttMs : (rttEwmaMs * 0.8 + rttMs * 0.2);

        double baseline = Math.max(rttMinMs, 40.0);
        double gradient = baseline / Math.max(rttEwmaMs, 1.0);
        if (gradient < 0.45 && rttEwmaMs > 900.0) {
            // Severe queueing latency inflation: back off smoothly before timeouts cascade.
            healthyStreak = 0;
            currentLimit = Math.max(minLimit, currentLimit - 1);
        } else if (gradient >= 0.65 && inFlight >= Math.max(1, (int) (currentLimit * 0.6))) {
            healthyStreak++;
            if (healthyStreak >= Math.max(4, currentLimit / 2)) {
                healthyStreak = 0;
                currentLimit = Math.min(maxLimit, currentLimit + 1);
            }
        }
    }

    private void recordOutcome(String outcome) {
        Counter.builder("checkout.preview.admission")
                .tag("outcome", outcome)
                .register(meters)
                .increment();
    }

    public int currentLimit() {
        return currentLimit;
    }

    public int inFlight() {
        return inFlight;
    }

    private static final class QueueTimeoutException extends RuntimeException {
        private QueueTimeoutException() {
            super(null, null, false, false);
        }
    }

    private static final class Waiter {
        private static final Waiter REJECTED = new Waiter();
        private final Sinks.One<Void> sink = Sinks.one();
        private final AtomicBoolean active = new AtomicBoolean(true);
        private final AtomicBoolean granted = new AtomicBoolean(false);
    }
}
