package com.ecommerce.order.service;

import com.ecommerce.order.common.ApiException;
import com.ecommerce.order.common.ErrorCode;
import com.ecommerce.order.common.RequestCorrelation;
import com.ecommerce.order.config.SubmissionWaiterProperties;
import com.ecommerce.order.domain.OrderStatus;
import com.ecommerce.order.domain.PaymentStatus;
import com.ecommerce.order.store.OrderStore;
import com.ecommerce.order.store.OrderStore.OrderRow;
import com.ecommerce.order.web.Caller;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Non-blocking long-poll and SSE waiters for buyer Order status transitions (e.g. PAID).
 * Woken by PostgreSQL {@code LISTEN order_status_changed} with a bounded 1s recovery sweep.
 */
@Component
public class OrderStatusWaiters {

    private static final Logger log = LoggerFactory.getLogger(OrderStatusWaiters.class);

    private final OrderStore orders;
    private final OrderQueryService queries;
    private final SubmissionWaiterProperties config;
    private final Map<Long, Set<Waiter>> waiting = new ConcurrentHashMap<>();
    private final Semaphore capacity;
    private final ThreadPoolExecutor responses;
    private final ScheduledThreadPoolExecutor timers;
    private final AtomicBoolean sweeping = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final MeterRegistry meters;

    public OrderStatusWaiters(OrderStore orders, OrderQueryService queries,
                              SubmissionWaiterProperties config, MeterRegistry meters) {
        this.orders = orders;
        this.queries = queries;
        this.config = config;
        this.meters = meters;
        this.capacity = new Semaphore(config.maxWaiters());
        this.responses = new ThreadPoolExecutor(config.responseThreads(), config.responseThreads(), 0, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(config.maxWaiters() + 1),
                Thread.ofPlatform().daemon().name("order-status-response-", 0).factory());
        this.timers = new ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().daemon().name("order-status-timer-", 0).factory());
        this.timers.setRemoveOnCancelPolicy(true);
        meters.gauge("order.status.waiters", this, w -> config.maxWaiters() - capacity.availablePermits());
        timers.scheduleWithFixedDelay(this::reconcile, config.recoveryInterval().toMillis(),
                config.recoveryInterval().toMillis(), TimeUnit.MILLISECONDS);
    }

    public DeferredResult<ResponseEntity<ObjectNode>> awaitDetail(String orderIdValue, Caller caller,
                                                                  PaymentStatus targetPaymentStatus,
                                                                  Duration waitBudget) {
        OrderRow current = queries.visible(orderIdValue, caller);
        waitBudget = RequestCorrelation.effectiveTimeout(waitBudget, Duration.ofSeconds(1));
        if (reached(current, targetPaymentStatus) || waitBudget.isZero() || waitBudget.isNegative()) {
            DeferredResult<ResponseEntity<ObjectNode>> immediate = new DeferredResult<>();
            immediate.setResult(okDetail(orderIdValue, caller));
            return immediate;
        }
        long waitMs = Math.max(1, Math.min(waitBudget.toMillis(), 20_000));
        DeferredResult<ResponseEntity<ObjectNode>> result = new DeferredResult<>(waitMs + 1_000);
        if (closed.get() || !capacity.tryAcquire()) {
            meters.counter("order.status.waiter.rejected").increment();
            result.setResult(okDetail(orderIdValue, caller));
            return result;
        }
        Waiter waiter = new Waiter(current.id(), orderIdValue, caller, targetPaymentStatus,
                RequestCorrelation.current(), result, null);
        result.onCompletion(waiter::abandon);
        result.onError(e -> waiter.abandon());
        result.onTimeout(() -> waiter.fail(unavailable()));
        register(waiter, waitMs);
        return result;
    }

    public SseEmitter streamEvents(String orderIdValue, Caller caller, Duration waitBudget) {
        OrderRow current = queries.visible(orderIdValue, caller);
        waitBudget = RequestCorrelation.effectiveTimeout(waitBudget, Duration.ofSeconds(1));
        long waitMs = Math.max(1, Math.min(waitBudget.toMillis(), 20_000));
        SseEmitter emitter = new SseEmitter(waitMs + 1_000);
        ObjectNode initial = queries.detail(orderIdValue, caller);
        try {
            emitter.send(SseEmitter.event().name("order").data(initial, MediaType.APPLICATION_JSON));
        } catch (IOException e) {
            emitter.completeWithError(e);
            return emitter;
        }
        if (!waitBudget.isPositive() || reached(current, PaymentStatus.PAID) || closed.get() || !capacity.tryAcquire()) {
            emitter.complete();
            return emitter;
        }
        Waiter waiter = new Waiter(current.id(), orderIdValue, caller, PaymentStatus.PAID,
                RequestCorrelation.current(), null, emitter);
        emitter.onCompletion(waiter::abandon);
        emitter.onError(e -> waiter.abandon());
        emitter.onTimeout(waiter::completeEmitterOnTimeout);
        register(waiter, waitMs);
        return emitter;
    }

    public void signal(long orderId) {
        Set<Waiter> entries = waiting.get(orderId);
        if (entries != null) {
            entries.forEach(waiter -> waiter.check(false));
        }
    }

    public void reconcile() {
        if (closed.get() || waiting.isEmpty() || !sweeping.compareAndSet(false, true)) {
            return;
        }
        try {
            responses.execute(() -> {
                try {
                    List<Long> ids = new ArrayList<>(waiting.keySet());
                    for (int start = 0; start < ids.size(); start += config.batchSize()) {
                        var batch = ids.subList(start, Math.min(ids.size(), start + config.batchSize()));
                        for (OrderStore.StatusRow row : orders.statuses(batch)) {
                            Set<Waiter> entries = waiting.get(row.id());
                            if (entries != null) {
                                entries.forEach(waiter -> {
                                    if (reached(row.status(), row.paymentStatus(), waiter.targetPaymentStatus)) {
                                        waiter.check(true);
                                    }
                                });
                            }
                        }
                    }
                } catch (Exception error) {
                    log.warn("Order status waiter recovery failed: {}", error.getClass().getSimpleName());
                } finally {
                    sweeping.set(false);
                }
            });
        } catch (RejectedExecutionException busy) {
            sweeping.set(false);
        }
    }

    private void register(Waiter waiter, long waitMs) {
        waiting.compute(waiter.orderId, (key, entries) -> {
            Set<Waiter> next = entries == null ? ConcurrentHashMap.newKeySet() : entries;
            next.add(waiter);
            return next;
        });
        try {
            waiter.timer = timers.schedule(
                    waiter.emitter != null ? waiter::completeEmitterOnTimeout : waiter::completeWithCurrent,
                    waitMs, TimeUnit.MILLISECONDS);
            if (waiter.deferred != null) {
                waiter.responseTimer = timers.schedule(() -> waiter.fail(unavailable()), waitMs + 1_000,
                        TimeUnit.MILLISECONDS);
            }
            if (waiter.phase.get() == 2) {
                waiter.cancelTimer();
            } else {
                waiter.check(false);
            }
        } catch (RejectedExecutionException shutdown) {
            waiter.fail(unavailable());
        }
    }

    private static boolean reached(OrderRow row, PaymentStatus targetPaymentStatus) {
        return reached(row.status(), row.paymentStatus(), targetPaymentStatus);
    }

    private static boolean reached(OrderStatus status, PaymentStatus paymentStatus, PaymentStatus target) {
        return paymentStatus == target || status == OrderStatus.CANCELLED
                || status == OrderStatus.COMPLETED || status == OrderStatus.REFUNDED;
    }

    private static ApiException unavailable() {
        return new ApiException(ErrorCode.ORDER_UNAVAILABLE, "Order unavailable", List.of(), 2, Map.of());
    }

    private ResponseEntity<ObjectNode> okDetail(String orderIdValue, Caller caller) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(queries.detail(orderIdValue, caller));
    }

    private final class Waiter {
        private final long orderId;
        private final String orderIdValue;
        private final Caller caller;
        private final PaymentStatus targetPaymentStatus;
        private final RequestCorrelation correlation;
        private final DeferredResult<ResponseEntity<ObjectNode>> deferred;
        private final SseEmitter emitter;
        private final AtomicBoolean queued = new AtomicBoolean();
        private final AtomicBoolean cleaned = new AtomicBoolean();
        private final AtomicInteger phase = new AtomicInteger();
        private volatile ScheduledFuture<?> timer;
        private volatile ScheduledFuture<?> responseTimer;

        private Waiter(long orderId, String orderIdValue, Caller caller, PaymentStatus targetPaymentStatus,
                       RequestCorrelation correlation, DeferredResult<ResponseEntity<ObjectNode>> deferred,
                       SseEmitter emitter) {
            this.orderId = orderId;
            this.orderIdValue = orderIdValue;
            this.caller = caller;
            this.targetPaymentStatus = targetPaymentStatus;
            this.correlation = correlation;
            this.deferred = deferred;
            this.emitter = emitter;
        }

        private void check(boolean reachedInSweep) {
            if (phase.get() != 0 || !queued.compareAndSet(false, true)) {
                return;
            }
            try {
                responses.execute(() -> {
                    RequestCorrelation previous = RequestCorrelation.current();
                    Map<String, String> previousMdc = MDC.getCopyOfContextMap();
                    try {
                        if (phase.get() != 0) return;
                        RequestCorrelation.set(correlation);
                        MDC.clear();
                        if (correlation != null) {
                            MDC.put("request_id", correlation.requestId());
                            if (correlation.traceId() != null) MDC.put("trace_id", correlation.traceId());
                        }
                        boolean reached = reachedInSweep || orders.find(orderId)
                                .map(row -> reached(row, targetPaymentStatus)).orElse(false);
                        if (reached && phase.compareAndSet(0, 1)) {
                            ObjectNode body = queries.detail(orderIdValue, caller);
                            if (phase.compareAndSet(1, 2)) {
                                deliver(body);
                            }
                        }
                    } catch (Exception error) {
                        fail(error instanceof ApiException ? error : unavailable());
                    } finally {
                        if (previous == null) RequestCorrelation.clear();
                        else RequestCorrelation.set(previous);
                        if (previousMdc == null) MDC.clear();
                        else MDC.setContextMap(previousMdc);
                        queued.set(false);
                    }
                });
            } catch (RejectedExecutionException busy) {
                queued.set(false);
            }
        }

        private void deliver(ObjectNode body) {
            try {
                if (deferred != null) {
                    deferred.setResult(ResponseEntity.ok()
                            .cacheControl(CacheControl.noStore().cachePrivate())
                            .body(body));
                } else if (emitter != null) {
                    try {
                        emitter.send(SseEmitter.event().name("order").data(body, MediaType.APPLICATION_JSON));
                        emitter.complete();
                    } catch (IOException ignored) {
                        emitter.complete();
                    }
                }
            } finally {
                cleanup();
            }
        }

        private void completeWithCurrent() {
            if (phase.compareAndSet(0, 1)) {
                try {
                    responses.execute(() -> {
                        try {
                            if (phase.get() != 1) return;
                            ResponseEntity<ObjectNode> current = okDetail(orderIdValue, caller);
                            if (phase.compareAndSet(1, 2)) {
                                try { deferred.setResult(current); }
                                finally { cleanup(); }
                            }
                        } catch (Exception error) {
                            fail(error);
                        }
                    });
                } catch (RejectedExecutionException busy) {
                    fail(unavailable());
                }
            }
        }

        private void completeEmitterOnTimeout() {
            if (phase.getAndSet(2) != 2) {
                try { emitter.complete(); }
                finally { cleanup(); }
            }
        }

        private void abandon() {
            phase.set(2);
            cleanup();
        }

        private void fail(Exception error) {
            if (phase.getAndSet(2) != 2) {
                try {
                    if (deferred != null) {
                        deferred.setErrorResult(error);
                    } else {
                        emitter.completeWithError(error);
                    }
                } finally {
                    cleanup();
                }
            }
        }

        private void cleanup() {
            if (cleaned.compareAndSet(false, true)) {
                cancelTimer();
                waiting.computeIfPresent(orderId, (key, entries) -> {
                    entries.remove(this);
                    return entries.isEmpty() ? null : entries;
                });
                capacity.release();
            }
        }

        private void cancelTimer() {
            if (timer != null) timer.cancel(false);
            if (responseTimer != null) responseTimer.cancel(false);
        }
    }

    @PreDestroy
    public void close() {
        closed.set(true);
        waiting.values().forEach(entries -> entries.forEach(waiter -> waiter.fail(unavailable())));
        timers.shutdownNow();
        responses.shutdownNow();
    }
}
