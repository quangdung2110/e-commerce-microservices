package com.ecommerce.checkout.observability;

import io.lettuce.core.metrics.CommandLatencyRecorder;
import io.lettuce.core.protocol.CommandType;
import io.lettuce.core.protocol.ProtocolKeyword;
import io.lettuce.core.protocol.RedisCommand;
import io.lettuce.core.resource.ClientResources;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.boot.data.redis.autoconfigure.ClientResourcesBuilderCustomizer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.net.SocketAddress;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(name = "checkout.preview.redis-timing", havingValue = "true")
public class PreviewRedisTiming implements ClientResourcesBuilderCustomizer, CommandLatencyRecorder {

    public static final String REQUEST_ARRIVAL_NANOS = "checkout.request-arrival-nanos";

    private final String scriptSha;
    private final Timer arrivalToSubscription;
    private final Timer subscriptionToResult;
    private final Timer subscriptionToError;
    private final Timer writeToFirstResponse;
    private final Timer firstResponseToCompletion;

    public PreviewRedisTiming(MeterRegistry meters) {
        var script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("lua/peek_preview.lua"));
        scriptSha = script.getSha1();
        arrivalToSubscription = timer(meters, "arrival_to_subscription");
        subscriptionToResult = timer(meters, "subscription_to_result");
        subscriptionToError = timer(meters, "subscription_to_error");
        writeToFirstResponse = timer(meters, "write_to_first_response");
        firstResponseToCompletion = timer(meters, "first_response_to_completion");
    }

    public <T> Mono<T> measure(Mono<T> read) {
        return Mono.deferContextual(context -> {
            long started = System.nanoTime();
            context.<Long>getOrEmpty(REQUEST_ARRIVAL_NANOS)
                    .ifPresent(arrival -> arrivalToSubscription.record(started - arrival, TimeUnit.NANOSECONDS));
            return read.doOnSuccess(value -> recordElapsed(subscriptionToResult, started))
                    .doOnError(error -> recordElapsed(subscriptionToError, started));
        });
    }

    @Override
    public void customize(ClientResources.Builder builder) {
        builder.commandLatencyRecorder(this);
    }

    @Override
    public void recordCommandLatency(SocketAddress local, SocketAddress remote, RedisCommand<?, ?, ?> command,
                                     long firstResponseNanos, long completionNanos) {
        if (command.getType() == CommandType.EVALSHA && scriptSha.equals(command.getArgs().getFirstString())) {
            writeToFirstResponse.record(firstResponseNanos, TimeUnit.NANOSECONDS);
            firstResponseToCompletion.record(completionNanos - firstResponseNanos, TimeUnit.NANOSECONDS);
        }
    }

    @Override
    public void recordCommandLatency(SocketAddress local, SocketAddress remote, ProtocolKeyword command,
                                     long firstResponseNanos, long completionNanos) {
        // The command name alone cannot identify the script.
    }

    @Override
    public boolean isEnabled() {
        return true;
    }

    private static Timer timer(MeterRegistry meters, String stage) {
        return Timer.builder("checkout.preview.redis.timing").tag("stage", stage)
                .publishPercentileHistogram().register(meters);
    }

    private static void recordElapsed(Timer timer, long started) {
        timer.record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
    }
}
