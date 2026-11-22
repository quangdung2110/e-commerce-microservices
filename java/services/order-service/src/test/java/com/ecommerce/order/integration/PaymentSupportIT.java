package com.ecommerce.order.integration;

import com.ecommerce.order.support.AbstractIntegrationTest;
import com.ecommerce.order.support.ContractSchemas;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.ecommerce.order.support.ContractSchemas.PUBLIC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class PaymentSupportIT extends AbstractIntegrationTest {

    private static final String BUYER = "/api/v1/payment-support-tickets";
    private static final String ADMIN = "/api/v1/admin/payment-support-tickets";

    @Test
    void ownedTicketIsDurableAndRepliesAndStatusesNeverChangeOrderFinancialState() throws Exception {
        String user = newBuyer();
        String transaction = "txn-support-" + UUID.randomUUID();
        long order = seedOrder(user, transaction);
        String orderStatus = orderStatus(order);
        String requestKey = key();
        Response created = command(buyer(post(BUYER), user), requestKey,
                Map.of("order_id", Long.toString(order), "category", "DUPLICATE_CHARGE",
                        "description", "  Đã bị trừ tiền hai lần.\r\nXin kiểm tra.  "));
        assertThat(created.status()).isEqualTo(201);
        ContractSchemas.assertComponent(PUBLIC, "PaymentSupportTicketCreated", created.body());
        String ticket = created.body().path("ticket_id").asText();
        assertThat(created.raw().getResponse().getHeader("Location")).isEqualTo(BUYER + "/" + ticket);

        Response buyerDetail = buyerGet(BUYER + "/" + ticket, user);
        assertThat(buyerDetail.status()).isEqualTo(200);
        assertThat(buyerDetail.raw().getResponse().getHeader("Cache-Control")).contains("no-store", "private");
        ContractSchemas.assertComponent(PUBLIC, "PaymentSupportTicketDetail", buyerDetail.body());
        assertThat(buyerDetail.body().path("payment_transaction_id").asText()).isEqualTo(transaction);
        assertThat(buyerDetail.body().path("description").asText()).isEqualTo("Đã bị trừ tiền hai lần.\nXin kiểm tra.");
        assertThat(buyerDetail.body().at("/ticket/order_id").asText()).isEqualTo(Long.toString(order));
        assertThat(buyerDetail.body().at("/ticket/buyer_id").asText()).isEqualTo(user);

        String adminKey = key();
        var reply = Map.of("expected_version", 1, "status", "IN_PROGRESS", "message", "Chúng tôi đang kiểm tra.");
        Response firstReply = command(admin(post(ADMIN + "/" + ticket + "/updates")), adminKey, reply);
        assertThat(firstReply.status()).isEqualTo(200);
        ContractSchemas.assertComponent(PUBLIC, "PaymentSupportUpdateReceipt", firstReply.body());
        assertThat(firstReply.body().path("version").asInt()).isEqualTo(2);

        Response resolve = adminPost(ADMIN + "/" + ticket + "/updates",
                Map.of("expected_version", 2, "status", "RESOLVED"));
        assertThat(resolve.status()).isEqualTo(200);
        assertThat(resolve.body().path("status").asText()).isEqualTo("RESOLVED");

        Response replayReply = command(admin(post(ADMIN + "/" + ticket + "/updates")), adminKey, reply);
        assertThat(replayReply.body()).isEqualTo(firstReply.body());
        Response changedReply = command(admin(post(ADMIN + "/" + ticket + "/updates")), adminKey,
                Map.of("expected_version", 1, "status", "OPEN", "message", "Nội dung khác"));
        assertThat(changedReply.status()).isEqualTo(409);
        assertThat(changedReply.body().path("code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        Response stale = adminPost(ADMIN + "/" + ticket + "/updates",
                Map.of("expected_version", 2, "message", "Đã cập nhật ở nơi khác"));
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.body().path("code").asText()).isEqualTo("STALE_PAYMENT_SUPPORT_VERSION");

        String buyerKey = key();
        String followUpPath = BUYER + "/" + ticket + "/messages";
        var message = Map.of("message", "Tôi vẫn cần hỗ trợ. <b>Đây là văn bản.</b>");
        Response followUp = command(buyer(post(followUpPath), user), buyerKey, message);
        assertThat(followUp.status()).isEqualTo(200);
        assertThat(followUp.body().path("status").asText()).isEqualTo("OPEN");
        assertThat(command(buyer(post(followUpPath), user), buyerKey, message).body()).isEqualTo(followUp.body());
        assertThat(command(buyer(post(followUpPath), user), buyerKey, Map.of("message", "Nội dung mới")).status())
                .isEqualTo(409);

        Response current = call(admin(get(ADMIN + "/" + ticket)));
        assertThat(current.status()).isEqualTo(200);
        ContractSchemas.assertComponent(PUBLIC, "PaymentSupportTicketDetail", current.body());
        assertThat(current.body().path("updates").size()).isEqualTo(3);
        assertThat(current.body().at("/updates/0/author").asText()).isEqualTo("ADMIN");
        assertThat(current.body().at("/updates/0/message").asText()).isEqualTo("Chúng tôi đang kiểm tra.");
        assertThat(current.body().at("/updates/1/message").isNull()).isTrue();
        assertThat(current.body().at("/updates/2/previous_status").asText()).isEqualTo("RESOLVED");
        assertThat(current.body().at("/updates/2/author").asText()).isEqualTo("BUYER");
        assertThat(current.body().at("/updates/2/message").asText()).isEqualTo(message.get("message"));
        assertThat(buyerGet(BUYER + "/" + ticket, user).body()).isEqualTo(current.body());

        Response replayCreate = command(buyer(post(BUYER), user), requestKey,
                Map.of("order_id", Long.toString(order), "category", "DUPLICATE_CHARGE",
                        "description", "Đã bị trừ tiền hai lần.\nXin kiểm tra."));
        assertThat(replayCreate.status()).isEqualTo(201);
        assertThat(replayCreate.body()).isEqualTo(created.body());
        assertThat(orderStatus(order)).isEqualTo(orderStatus);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM order_operations WHERE order_id = ?", Long.class, order))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id = ?", Long.class,
                Long.toString(order))).isZero();
    }

    @Test
    void rolesAndOwnershipProtectOrderLinksTicketReadsAndConversationWrites() throws Exception {
        String owner = newBuyer();
        String other = newBuyer();
        long order = seedOrder(owner, null);
        assertThat(call(get(BUYER)).status()).isEqualTo(401);
        assertThat(call(get(ADMIN)).status()).isEqualTo(401);
        assertThat(buyerGet(ADMIN, other).status()).isEqualTo(403);
        assertThat(buyerGet("/api/v1/admin;x=1/payment-support-tickets", other).status()).isEqualTo(403);

        var body = Map.of("order_id", Long.toString(order), "category", "OTHER", "description", "Xin kiểm tra");
        assertThat(buyerPost(BUYER, other, body).status()).isEqualTo(404);
        String ticket = buyerPost(BUYER, owner, body).body().path("ticket_id").asText();
        assertThat(buyerGet(BUYER + "/" + ticket, other).status()).isEqualTo(404);
        assertThat(buyerPost(BUYER + "/" + ticket + "/messages", other, Map.of("message", "Xin kiểm tra")).status())
                .isEqualTo(404);
        assertThat(buyerPost(ADMIN + "/" + ticket + "/updates", other,
                Map.of("expected_version", 1, "status", "RESOLVED")).status()).isEqualTo(403);
        assertThat(buyerGet(BUYER + "?order_id=" + order, other).body().path("items").isEmpty()).isTrue();
        assertThat(buyerGet(BUYER + "/" + ticket, owner).body().path("payment_transaction_id").isNull()).isTrue();
    }

    @Test
    void independentMissingOrderTicketsValidateInputsAndPaginateWithFilters() throws Exception {
        String user = newBuyer();
        var missingOrder = Map.of("category", "CHARGED_NO_ORDER", "description", "22:30, giao dịch 150000đ đã trừ.");
        assertThat(call(buyer(post(BUYER), user).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(missingOrder))).status()).isEqualTo(400);
        assertThat(command(buyer(post(BUYER), user), "short", missingOrder).status()).isEqualTo(400);
        assertThat(buyerPost(BUYER, user, Map.of("category", "DUPLICATE_CHARGE", "description", "Test")).status())
                .isEqualTo(400);
        assertThat(buyerPost(BUYER, user, Map.of("category", "CHARGED_NO_ORDER", "description", " \n\t ")).status())
                .isEqualTo(400);
        assertThat(buyerPost(BUYER, user, Map.of("category", "CHARGED_NO_ORDER", "description", "a\u0000b")).status())
                .isEqualTo(400);
        assertThat(buyerPost(BUYER, user, Map.of("category", "CHARGED_NO_ORDER", "description", "a".repeat(2001))).status())
                .isEqualTo(400);
        assertThat(buyerPost(BUYER, user, Map.of("order_id", "01", "category", "OTHER", "description", "Test")).status())
                .isEqualTo(400);
        assertThat(buyerPost(BUYER, user, Map.of("category", "CHARGED_NO_ORDER", "description", "Test",
                "payment_transaction_id", "untrusted")).status()).isEqualTo(400);

        Response first = buyerPost(BUYER, user, missingOrder);
        Response second = buyerPost(BUYER, user, missingOrder);
        assertThat(first.status()).isEqualTo(201);
        assertThat(second.status()).isEqualTo(201);
        String firstId = first.body().path("ticket_id").asText();
        String secondId = second.body().path("ticket_id").asText();
        assertThat(buyerGet(BUYER + "/" + firstId, user).body().at("/ticket/order_id").isNull()).isTrue();
        assertThat(buyerGet(BUYER + "/" + firstId, user).body().path("payment_transaction_id").isNull()).isTrue();
        assertThat(buyerGet(BUYER + "?cursor=bad!", user).status()).isEqualTo(400);
        assertThat(buyerGet(BUYER + "?limit=0", user).status()).isEqualTo(400);
        assertThat(buyerGet(BUYER + "?status=INVALID", user).status()).isEqualTo(400);

        Response page = buyerGet(BUYER + "?status=OPEN&limit=1", user);
        ContractSchemas.assertComponent(PUBLIC, "PaymentSupportTicketPage", page.body());
        assertThat(page.body().at("/items/0/ticket_id").asText()).isEqualTo(secondId);
        Response later = buyerGet(BUYER + "?status=OPEN&limit=1&cursor=" + page.body().path("next_cursor").asText(), user);
        assertThat(later.body().at("/items/0/ticket_id").asText()).isEqualTo(firstId);
        assertThat(later.body().path("next_cursor").isNull()).isTrue();

        long order = seedOrder(user, null);
        var ordered = buyerPost(BUYER, user, Map.of("category", "REFUND_NOT_RECEIVED",
                "order_id", Long.toString(order), "description", "Chưa thấy tiền hoàn"));
        assertThat(ordered.status()).isEqualTo(201);
        String id = ordered.body().path("ticket_id").asText();
        String adminQuery = ADMIN + "?category=REFUND_NOT_RECEIVED&order_id=" + order;
        assertThat(call(admin(get(adminQuery + "&status=OPEN"))).body().at("/items/0/ticket_id").asText()).isEqualTo(id);
        assertThat(adminPost(ADMIN + "/" + id + "/updates", Map.of("expected_version", 1)).status()).isEqualTo(400);
        assertThat(adminPost(ADMIN + "/" + id + "/updates", Map.of("expected_version", 1, "status", "RESOLVED")).status())
                .isEqualTo(200);
        assertThat(call(admin(get(adminQuery + "&status=OPEN"))).body().path("items").isEmpty()).isTrue();
        assertThat(call(admin(get(adminQuery + "&status=RESOLVED"))).body().at("/items/0/ticket_id").asText()).isEqualTo(id);
    }

    @Test
    void simultaneousSubmissionsReplayAndOnlyOneAdminUpdateCanUseTheSameVersion() throws Exception {
        String user = newBuyer();
        String duplicateKey = key();
        var body = Map.of("category", "CHARGED_NO_ORDER", "description", "22:30, giao dịch 120000đ đã trừ.");
        Callable<Response> create = () -> command(buyer(post(BUYER), user), duplicateKey, body);
        List<Response> created = concurrently(create, create);
        assertThat(created).extracting(Response::status).containsExactly(201, 201);
        assertThat(created.getFirst().body()).isEqualTo(created.getLast().body());
        String ticket = created.getFirst().body().path("ticket_id").asText();
        assertThat(command(buyer(post(BUYER), user), duplicateKey,
                Map.of("category", "CHARGED_NO_ORDER", "description", "Một giao dịch khác")).status()).isEqualTo(409);
        assertThat(buyerGet(BUYER, user).body().path("items").size()).isEqualTo(1);

        String update = ADMIN + "/" + ticket + "/updates";
        List<Response> replies = concurrently(
                () -> adminPost(update, Map.of("expected_version", 1, "message", "Admin A")),
                () -> adminPost(update, Map.of("expected_version", 1, "message", "Admin B")));
        assertThat(replies).extracting(Response::status).containsExactlyInAnyOrder(200, 409);
        assertThat(buyerGet(BUYER + "/" + ticket, user).body().path("updates").size()).isEqualTo(1);
    }

    @Test
    void simultaneousBuyerFollowUpAndAdminResolutionKeepTheConversationConsistent() throws Exception {
        String user = newBuyer();
        String ticket = buyerPost(BUYER, user, Map.of("category", "CHARGED_NO_ORDER", "description", "10:15, đã trừ 80000đ"))
                .body().path("ticket_id").asText();
        String requestKey = key();
        String message = BUYER + "/" + ticket + "/messages";
        String update = ADMIN + "/" + ticket + "/updates";
        var reply = Map.of("message", "Tôi vẫn cần hỗ trợ.");
        List<Response> attempts = concurrently(
                () -> command(buyer(post(message), user), requestKey, reply),
                () -> command(admin(post(update)), requestKey, Map.of("expected_version", 1, "status", "RESOLVED")));

        assertThat(attempts.getFirst().status()).isEqualTo(200);
        assertThat(command(buyer(post(message), user), requestKey, reply).body()).isEqualTo(attempts.getFirst().body());
        Response detail = buyerGet(BUYER + "/" + ticket, user);
        assertThat(detail.body().at("/ticket/status").asText()).isEqualTo("OPEN");
        if (attempts.getLast().status() == 200) {
            assertThat(detail.body().path("version").asInt()).isEqualTo(3);
            assertThat(detail.body().at("/updates/0/status").asText()).isEqualTo("RESOLVED");
            assertThat(detail.body().at("/updates/1/message").asText()).isEqualTo(reply.get("message"));
            assertThat(detail.body().at("/updates/1/status").asText()).isEqualTo("OPEN");
        } else {
            assertThat(attempts.getLast().status()).isEqualTo(409);
            assertThat(attempts.getLast().body().path("code").asText()).isEqualTo("STALE_PAYMENT_SUPPORT_VERSION");
            assertThat(detail.body().path("version").asInt()).isEqualTo(2);
            assertThat(detail.body().at("/updates/0/message").asText()).isEqualTo(reply.get("message"));
        }
    }

    private Response command(MockHttpServletRequestBuilder request, String key, Object body) throws Exception {
        return call(request.header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(body)));
    }

    private long seedOrder(String user, String transaction) {
        String suffix = UUID.randomUUID().toString();
        return jdbc.queryForObject("""
                INSERT INTO orders(order_code, user_id, checkout_token, pricing_hash, items_hash,
                    promotion_campaign_revision, total_amount_minor, total_discount_minor, final_amount_minor,
                    inventory_allocation_plan_id, status, payment_status, saga_phase, payment_deadline_at,
                    active_payment_transaction_id, captured_payment_transaction_id)
                VALUES (?, ?::uuid, ?, 'pricing', 'items', 0, 150000, 0, 150000, 'allocation',
                    'PROCESSING', 'PAID', 'PROCESSING', now() + interval '1 hour', ?, ?) RETURNING id
                """, Long.class, "SUP-" + suffix.substring(0, 8), user, suffix,
                transaction == null ? null : transaction + "-active", transaction);
    }

    private static String newBuyer() {
        return UUID.randomUUID().toString();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static List<Response> concurrently(Callable<Response> left, Callable<Response> right) throws Exception {
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var a = executor.submit(() -> { start.await(); return left.call(); });
            var b = executor.submit(() -> { start.await(); return right.call(); });
            start.countDown();
            return List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
        }
    }
}
