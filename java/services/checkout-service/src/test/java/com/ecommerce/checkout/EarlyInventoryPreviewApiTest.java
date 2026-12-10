package com.ecommerce.checkout;

import com.ecommerce.checkout.support.Fixtures;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "checkout.preview.early-inventory=true")
class EarlyInventoryPreviewApiTest extends AbstractCheckoutTest {

    @Test
    void inventoryStartsBeforeAddressCompletes() {
        var userRoute = urlPathMatching(USER_PATH);
        UPSTREAMS.stubFor(get(userRoute).willReturn(problem(404, "ADDRESS_NOT_FOUND").withFixedDelay(350)));
        UPSTREAMS.stubFor(post(urlEqualTo(INVENTORY_PATH))
                .willReturn(problem(503, "INVENTORY_UNAVAILABLE")));

        var response = bodyOf(preview(newUser()).expectStatus().isEqualTo(422));

        assertThat(response.path("code").asText()).isEqualTo("ADDRESS_NOT_FOUND");
        var request = posted(INVENTORY_PATH).getFirst();
        assertThat(requestBody(request).path("lines").get(0).path("sku_id").asText()).isNotBlank();
        assertThat(posted(PROMOTION_CALC_PATH)).isEmpty();
    }

    @Test
    void validQuoteStillUsesPromotionAndInventory() {
        var response = previewOk(newUser(), null, Fixtures.PROMOTION_ID);

        assertThat(response.path("pricing").path("final_amount").path("amount_minor").asLong()).isEqualTo(225_000);
        assertThat(posted(INVENTORY_PATH)).hasSize(1);
        assertThat(posted(PROMOTION_CALC_PATH)).hasSize(1);
    }
}
