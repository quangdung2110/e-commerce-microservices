package com.ecommerce.order.service;

import com.ecommerce.order.common.ApiException;
import com.ecommerce.order.config.SubmissionWaiterProperties;
import com.ecommerce.order.domain.OrderStatus;
import com.ecommerce.order.domain.PaymentStatus;
import com.ecommerce.order.store.OrderStore;
import com.ecommerce.order.web.Caller;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

class OrderStatusWaitersTest {
    private final OrderStore orders = mock(OrderStore.class);
    private final OrderQueryService queries = mock(OrderQueryService.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final Caller buyer = new Caller(Caller.Kind.BUYER, "buyer", UUID.randomUUID(), null);
    private final SubmissionWaiterProperties config =
            new SubmissionWaiterProperties(8, 2, 1, Duration.ofMinutes(1), Duration.ofSeconds(1));

    @Test
    void reconciliationUsesStatusBatchesWhenNotificationsAreLost() {
        pendingOrder(1);
        pendingOrder(2);
        when(orders.statuses(List.of(1L))).thenReturn(
                List.of(new OrderStore.StatusRow(1, OrderStatus.PROCESSING, PaymentStatus.PAID)));
        when(orders.statuses(List.of(2L))).thenReturn(
                List.of(new OrderStore.StatusRow(2, OrderStatus.PROCESSING, PaymentStatus.PAID)));
        when(queries.detail(anyString(), same(buyer))).thenReturn(JsonNodeFactory.instance.objectNode());
        var waiters = new OrderStatusWaiters(orders, queries, config, meters);
        try {
            var first = waiters.awaitDetail("1", buyer, PaymentStatus.PAID, Duration.ofSeconds(5));
            var second = waiters.awaitDetail("2", buyer, PaymentStatus.PAID, Duration.ofSeconds(5));
            await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> verify(orders).find(2L));
            await().atMost(Duration.ofSeconds(2)).until(() -> {
                waiters.reconcile();
                return first.hasResult() && second.hasResult();
            });
            verify(orders, atLeastOnce()).statuses(List.of(1L));
            verify(orders, atLeastOnce()).statuses(List.of(2L));
            verify(orders).find(1L);
            verify(orders).find(2L);
            await().atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                    assertThat(meters.get("order.status.waiters").gauge().value()).isZero());
        } finally {
            waiters.close();
        }
    }

    @Test
    void deadlineReleasesTheWaiterWhileDetailRenderingIsBlocked() throws Exception {
        pendingOrder(1);
        var renderStarted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(queries.detail("1", buyer)).thenAnswer(call -> {
            renderStarted.countDown();
            release.await(5, TimeUnit.SECONDS);
            return JsonNodeFactory.instance.objectNode();
        });
        var waiters = new OrderStatusWaiters(orders, queries, config, meters);
        try {
            var result = waiters.awaitDetail("1", buyer, PaymentStatus.PAID, Duration.ofMillis(20));
            assertThat(renderStarted.await(2, TimeUnit.SECONDS)).isTrue();
            await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
                assertThat(result.getResult()).isInstanceOf(ApiException.class);
                assertThat(meters.get("order.status.waiters").gauge().value()).isZero();
            });
        } finally {
            release.countDown();
            waiters.close();
        }
    }

    private void pendingOrder(long id) {
        var row = mock(OrderStore.OrderRow.class);
        when(row.id()).thenReturn(id);
        when(row.status()).thenReturn(OrderStatus.PENDING_PAYMENT);
        when(row.paymentStatus()).thenReturn(PaymentStatus.PENDING);
        when(queries.visible(Long.toString(id), buyer)).thenReturn(row);
        when(orders.find(id)).thenReturn(Optional.of(row));
    }
}
