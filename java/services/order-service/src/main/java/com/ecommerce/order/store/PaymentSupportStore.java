package com.ecommerce.order.store;

import com.ecommerce.order.common.Ids;
import com.ecommerce.order.web.dto.PaymentSupportDtos.Author;
import com.ecommerce.order.web.dto.PaymentSupportDtos.Category;
import com.ecommerce.order.web.dto.PaymentSupportDtos.Status;
import com.ecommerce.order.web.dto.PaymentSupportDtos.TicketSummary;
import com.ecommerce.order.web.dto.PaymentSupportDtos.TicketUpdate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
public class PaymentSupportStore {

    public record OrderReference(long id, String code, String transactionId) {}

    public record TicketRow(TicketSummary summary, String description, String transactionId, int version,
                            String requestDigest) {}

    public record UpdateRow(TicketUpdate update, String requestDigest) {}

    public record Cursor(Instant createdAt, UUID ticketId) {}

    public record Search(UUID buyerId, Long orderId, Category category, Status status, Cursor cursor, int limit) {}

    private static final RowMapper<TicketSummary> SUMMARY = (rs, i) -> {
        Long orderId = Db.nullableLong(rs, "order_id");
        return new TicketSummary(Db.uuid(rs, "id"), Db.uuid(rs, "buyer_id"),
                orderId == null ? null : Ids.wire(orderId), rs.getString("order_code"),
                Category.valueOf(rs.getString("category")), Status.valueOf(rs.getString("status")),
                Db.instant(rs, "created_at"), Db.instant(rs, "updated_at"));
    };

    private static final RowMapper<TicketRow> TICKET = (rs, i) -> new TicketRow(SUMMARY.mapRow(rs, i),
            rs.getString("description"), rs.getString("payment_transaction_id"), rs.getInt("version"),
            rs.getString("request_digest"));

    private static final RowMapper<TicketUpdate> UPDATE = (rs, i) -> new TicketUpdate(rs.getInt("version"),
            Author.valueOf(rs.getString("author")), rs.getString("message"),
            Status.valueOf(rs.getString("previous_status")), Status.valueOf(rs.getString("status")),
            Db.instant(rs, "created_at"));

    private final NamedParameterJdbcTemplate jdbc;

    public PaymentSupportStore(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<OrderReference> orderReference(long orderId, UUID buyer) {
        return jdbc.query("""
                SELECT id, order_code, COALESCE(captured_payment_transaction_id, active_payment_transaction_id) AS txn
                FROM orders WHERE id = :id AND user_id = :buyer
                """, Map.of("id", orderId, "buyer", buyer), (rs, i) ->
                new OrderReference(rs.getLong("id"), rs.getString("order_code"), rs.getString("txn")))
                .stream().findFirst();
    }

    public boolean create(UUID ticketId, UUID buyerId, OrderReference order, Category category, String description,
                          String key, String digest) {
        return jdbc.update("""
                INSERT INTO payment_support_tickets
                    (id, buyer_id, order_id, order_code, payment_transaction_id, category, description,
                     idempotency_key, request_digest)
                VALUES (:id, :buyer, :order, :code, :transaction, :category, :description, :key, :digest)
                ON CONFLICT (buyer_id, idempotency_key) DO NOTHING
                """, new MapSqlParameterSource("id", ticketId).addValue("buyer", buyerId)
                .addValue("order", order == null ? null : order.id())
                .addValue("code", order == null ? null : order.code())
                .addValue("transaction", order == null ? null : order.transactionId())
                .addValue("category", category.name()).addValue("description", description)
                .addValue("key", key).addValue("digest", digest)) == 1;
    }

    public Optional<TicketRow> findByKey(UUID buyer, String key) {
        return jdbc.query("""
                SELECT * FROM payment_support_tickets WHERE buyer_id = :buyer AND idempotency_key = :key
                """, Map.of("buyer", buyer, "key", key), TICKET).stream().findFirst();
    }

    public Optional<TicketRow> find(UUID id, UUID buyer, boolean lock) {
        String sql = "SELECT * FROM payment_support_tickets WHERE id = :id";
        MapSqlParameterSource params = new MapSqlParameterSource("id", id);
        if (buyer != null) {
            sql += " AND buyer_id = :buyer";
            params.addValue("buyer", buyer);
        }
        return jdbc.query(sql + (lock ? " FOR UPDATE" : ""), params, TICKET).stream().findFirst();
    }

    public List<TicketSummary> list(Search search) {
        StringBuilder query = new StringBuilder("""
                SELECT id, buyer_id, order_id, order_code, category, status, created_at, updated_at
                FROM payment_support_tickets WHERE TRUE
                """);
        MapSqlParameterSource params = new MapSqlParameterSource("limit", search.limit());
        if (search.buyerId() != null) {
            query.append(" AND buyer_id = :buyer");
            params.addValue("buyer", search.buyerId());
        }
        if (search.orderId() != null) {
            query.append(" AND order_id = :order");
            params.addValue("order", search.orderId());
        }
        if (search.category() != null) {
            query.append(" AND category = :category");
            params.addValue("category", search.category().name());
        }
        if (search.status() != null) {
            query.append(" AND status = :status");
            params.addValue("status", search.status().name());
        }
        if (search.cursor() != null) {
            query.append(" AND (created_at, id) < (:createdAt, :ticketId)");
            params.addValue("createdAt", Db.ts(search.cursor().createdAt()));
            params.addValue("ticketId", search.cursor().ticketId());
        }
        query.append(" ORDER BY created_at DESC, id DESC LIMIT :limit");
        return jdbc.query(query.toString(), params, SUMMARY);
    }

    public List<TicketUpdate> updates(UUID id, int version) {
        return jdbc.query("""
                SELECT * FROM payment_support_updates WHERE ticket_id = :id AND version <= :version ORDER BY version
                """, Map.of("id", id, "version", version), UPDATE);
    }

    public Optional<UpdateRow> updateByKey(UUID id, Author author, UUID actor, String key) {
        return jdbc.query("""
                SELECT * FROM payment_support_updates
                WHERE ticket_id = :id AND author = :author AND actor_id = :actor AND idempotency_key = :key
                """, Map.of("id", id, "author", author.name(), "actor", actor, "key", key),
                (rs, i) -> new UpdateRow(UPDATE.mapRow(rs, i), rs.getString("request_digest"))).stream().findFirst();
    }

    public void appendUpdate(UUID id, int version, Author author, UUID actor, String message, Status previous,
                             Status status, String key, String digest) {
        jdbc.update("""
                INSERT INTO payment_support_updates
                    (ticket_id, version, author, actor_id, message, previous_status, status, idempotency_key, request_digest)
                VALUES (:id, :version, :author, :actor, :message, :previous, :status, :key, :digest)
                """, new MapSqlParameterSource("id", id).addValue("version", version).addValue("author", author.name())
                .addValue("actor", actor).addValue("message", message).addValue("previous", previous.name())
                .addValue("status", status.name()).addValue("key", key).addValue("digest", digest));
        jdbc.update("""
                UPDATE payment_support_tickets SET version = :version, status = :status, updated_at = clock_timestamp()
                WHERE id = :id
                """, Map.of("id", id, "version", version, "status", status.name()));
    }
}
