package com.ecommerce.checkout;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "checkout.preview.redis-timing=true")
class PreviewRedisTimingApiTest extends AbstractCheckoutTest {

    @Test
    void recordsAppAndLettuceStagesForPeekOnly() {
        long arrivedBefore = count("arrival_to_subscription");
        long resultBefore = count("subscription_to_result");
        long writeBefore = count("write_to_first_response");
        long responseBefore = count("first_response_to_completion");

        previewOk(newUser());

        assertThat(count("arrival_to_subscription") - arrivedBefore).isEqualTo(1);
        assertThat(count("subscription_to_result") - resultBefore).isEqualTo(1);
        assertThat(count("write_to_first_response") - writeBefore).isEqualTo(1);
        assertThat(count("first_response_to_completion") - responseBefore).isEqualTo(1);
    }

    private long count(String stage) {
        return meters.get("checkout.preview.redis.timing").tag("stage", stage).timer().count();
    }
}
