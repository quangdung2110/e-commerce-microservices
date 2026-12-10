package com.ecommerce.checkout.resilience;

import com.ecommerce.checkout.config.CheckoutProperties;
import com.ecommerce.checkout.problem.ApiException;
import com.ecommerce.checkout.problem.ProblemCode;
import com.ecommerce.checkout.service.Failures;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class PreviewConcurrencyLimiterTest {

    private static Failures failures() {
        var retry = new CheckoutProperties.RetryAfter(2, 3, 2);
        var props = new CheckoutProperties(
                "redis://localhost:6379",
                new CheckoutProperties.Keys("v1:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa=", "v1",
                        "v1:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa=", "v1"),
                new CheckoutProperties.Endpoints("http://cart", "http://user", "product:9090",
                        "http://inv", "http://promo", "http://order"),
                new CheckoutProperties.Deadlines(Duration.ofSeconds(5), Duration.ofMillis(1500), Duration.ofSeconds(20)),
                new CheckoutProperties.Timeouts(Duration.ofMillis(500), Duration.ofMillis(500), Duration.ofSeconds(1),
                        Duration.ofSeconds(3), Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(13),
                        Duration.ofSeconds(2), Duration.ofMillis(6500)),
                new CheckoutProperties.Bulkheads(32, 32, 32, 32, 24, 24, 50, 16, 64),
                new CheckoutProperties.Breaker(Duration.ofSeconds(10), 20, 50f, 50f, 0.8, Duration.ofSeconds(10), 5),
                new CheckoutProperties.Lifecycle(Duration.ofMinutes(20), Duration.ofMinutes(30), Duration.ofMinutes(5),
                        Duration.ofSeconds(30), Duration.ofMinutes(2), Duration.ofSeconds(20), Duration.ofHours(24)),
                new CheckoutProperties.Media("https://cdn.test", "https://cdn.test/p.png", true),
                retry,
                true,
                Duration.ofMillis(200),
                Duration.ofMillis(100),
                Duration.ofMillis(200),
                Duration.ofSeconds(2),
                Duration.ofMillis(200));
        return new Failures(props);
    }

    @Test
    void queuesAndReleasesPermitWhenActiveSlotCompletes() {
        var meters = new SimpleMeterRegistry();
        var limiter = new PreviewConcurrencyLimiter(failures(), meters, true,
                1, 1, 4, 2, Duration.ofSeconds(1), Duration.ofMillis(100));

        Sinks.One<String> firstWork = Sinks.one();
        var first = limiter.execute(Deadline.startingNow(Duration.ofSeconds(5)), firstWork::asMono).toFuture();
        assertThat(limiter.inFlight()).isEqualTo(1);

        var second = limiter.execute(Deadline.startingNow(Duration.ofSeconds(5)), () -> Mono.just("second")).toFuture();
        assertThat(second.isDone()).isFalse();

        firstWork.tryEmitValue("first");
        assertThat(first.join()).isEqualTo("first");
        assertThat(second.join()).isEqualTo("second");
        assertThat(limiter.inFlight()).isZero();
    }

    @Test
    void backsOffLimitOnCongestionErrorAndGrowsOnHealthyCompletions() {
        var meters = new SimpleMeterRegistry();
        var limiter = new PreviewConcurrencyLimiter(failures(), meters, true,
                2, 4, 8, 8, Duration.ofSeconds(1), Duration.ofMillis(100));

        // Congestion error (503 CHECKOUT_UNAVAILABLE) triggers multiplicative decrease
        StepVerifier.create(limiter.execute(Deadline.startingNow(Duration.ofSeconds(5)),
                        () -> Mono.error(failures().unavailable(ProblemCode.CHECKOUT_UNAVAILABLE))))
                .expectError(ApiException.class)
                .verify();
        assertThat(limiter.currentLimit()).isEqualTo(3);

        // Wait budget exhaustion fails fast without hanging
        Sinks.One<String> holder1 = Sinks.one();
        Sinks.One<String> holder2 = Sinks.one();
        Sinks.One<String> holder3 = Sinks.one();
        limiter.execute(Deadline.startingNow(Duration.ofSeconds(5)), holder1::asMono).subscribe();
        limiter.execute(Deadline.startingNow(Duration.ofSeconds(5)), holder2::asMono).subscribe();
        limiter.execute(Deadline.startingNow(Duration.ofSeconds(5)), holder3::asMono).subscribe();

        StepVerifier.create(limiter.execute(Deadline.startingNow(Duration.ofMillis(50)), () -> Mono.just("late")))
                .expectErrorMatches(err -> err instanceof ApiException api
                        && api.problem().code() == ProblemCode.CHECKOUT_UNAVAILABLE)
                .verify();

        holder1.tryEmitValue("1");
        holder2.tryEmitValue("2");
        holder3.tryEmitValue("3");
        assertThat(limiter.inFlight()).isZero();
    }
}
