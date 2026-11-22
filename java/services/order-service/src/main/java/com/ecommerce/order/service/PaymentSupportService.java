package com.ecommerce.order.service;

import com.ecommerce.order.common.ApiException;
import com.ecommerce.order.common.ErrorCode;
import com.ecommerce.order.common.Ids;
import com.ecommerce.order.common.Json;
import com.ecommerce.order.store.PaymentSupportStore;
import com.ecommerce.order.store.PaymentSupportStore.Cursor;
import com.ecommerce.order.store.PaymentSupportStore.TicketRow;
import com.ecommerce.order.web.dto.PaymentSupportDtos.AdminUpdate;
import com.ecommerce.order.web.dto.PaymentSupportDtos.Author;
import com.ecommerce.order.web.dto.PaymentSupportDtos.BuyerMessage;
import com.ecommerce.order.web.dto.PaymentSupportDtos.Category;
import com.ecommerce.order.web.dto.PaymentSupportDtos.CreateTicket;
import com.ecommerce.order.web.dto.PaymentSupportDtos.Status;
import com.ecommerce.order.web.dto.PaymentSupportDtos.TicketCreated;
import com.ecommerce.order.web.dto.PaymentSupportDtos.TicketDetail;
import com.ecommerce.order.web.dto.PaymentSupportDtos.TicketPage;
import com.ecommerce.order.web.dto.PaymentSupportDtos.TicketSummary;
import com.ecommerce.order.web.dto.PaymentSupportDtos.UpdateReceipt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/** Synchronous merchant support. Ticket mutations only write support state and its conversation. */
@Service
public class PaymentSupportService {

    private static final Instant EARLIEST_CURSOR = Instant.parse("0001-01-01T00:00:00Z");
    private static final Instant LATEST_CURSOR = Instant.parse("9999-12-31T23:59:59Z");

    private final PaymentSupportStore store;
    private final Json json;
    private final TransactionTemplate tx;

    public PaymentSupportService(PaymentSupportStore store, Json json, TransactionTemplate tx) {
        this.store = store;
        this.json = json;
        this.tx = tx;
    }

    public TicketCreated create(UUID buyer, String key, CreateTicket request) {
        Long orderId = orderId(request.orderId());
        if (orderId == null && request.category() != Category.CHARGED_NO_ORDER) {
            throw ApiException.invalid("An order is required for this payment issue");
        }
        String description = plainText(request.description());
        String digest = json.digest(new CreateTicket(request.orderId(), request.category(), description));
        return tx.execute(ignored -> {
            var existing = store.findByKey(buyer, key);
            if (existing.isPresent()) {
                return replayCreation(existing.get(), digest);
            }
            var order = orderId == null ? null : store.orderReference(orderId, buyer).orElseThrow(ApiException::notFound);
            UUID id = Ids.newUuid();
            if (store.create(id, buyer, order, request.category(), description, key, digest)) {
                return new TicketCreated(id);
            }
            // The unique key makes concurrent requests wait for the winning write. Read its committed receipt.
            return replayCreation(store.findByKey(buyer, key).orElseThrow(), digest);
        });
    }

    public TicketPage list(UUID buyer, String orderId, Category category, Status status, String cursor, int limit) {
        List<TicketSummary> rows = store.list(new PaymentSupportStore.Search(buyer, orderId(orderId), category, status,
                decodeCursor(cursor), limit + 1));
        if (rows.size() <= limit) {
            return new TicketPage(rows, null);
        }
        TicketSummary tail = rows.get(limit - 1);
        String raw = tail.createdAt() + "|" + tail.ticketId();
        String next = Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        return new TicketPage(rows.subList(0, limit), next);
    }

    public TicketDetail detail(UUID ticketId, UUID buyer) {
        TicketRow row = ticket(ticketId, buyer, false);
        // Bound the conversation to the version read above so a concurrent update cannot split the snapshot.
        return new TicketDetail(row.summary(), row.transactionId(), row.description(), row.version(),
                store.updates(ticketId, row.version()));
    }

    public UpdateReceipt message(UUID ticketId, UUID buyer, String key, BuyerMessage request) {
        String message = plainText(request.message());
        return update(ticketId, buyer, Author.BUYER, key, null, null, message, json.digest(new BuyerMessage(message)));
    }

    public UpdateReceipt update(UUID ticketId, UUID admin, String key, AdminUpdate request) {
        String message = request.message() == null ? null : plainText(request.message());
        String digest = json.digest(new AdminUpdate(request.expectedVersion(), request.status(), message));
        return update(ticketId, admin, Author.ADMIN, key, request.expectedVersion(), request.status(), message, digest);
    }

    private UpdateReceipt update(UUID ticketId, UUID actor, Author author, String key, Integer expectedVersion,
                                 Status target, String message, String digest) {
        return tx.execute(ignored -> {
            TicketRow row = ticket(ticketId, author == Author.BUYER ? actor : null, true);
            // Check replay first so a retry after a subsequent conversation update returns the original receipt.
            var replay = store.updateByKey(ticketId, author, actor, key);
            if (replay.isPresent()) {
                requireMatchingDigest(replay.get().requestDigest(), digest);
                var update = replay.get().update();
                return new UpdateReceipt(ticketId, update.version(), update.status());
            }
            if (expectedVersion != null && expectedVersion != row.version()) {
                throw new ApiException(ErrorCode.STALE_PAYMENT_SUPPORT_VERSION,
                        "Reload the current conversation before submitting an administrative update");
            }
            Status previous = row.summary().status();
            Status next = author == Author.BUYER && previous == Status.RESOLVED ? Status.OPEN
                    : target == null ? previous : target;
            if (message == null && next == previous) {
                throw ApiException.invalid("An update must include a message or change the status");
            }
            int version = row.version() + 1;
            store.appendUpdate(ticketId, version, author, actor, message, previous, next, key, digest);
            return new UpdateReceipt(ticketId, version, next);
        });
    }

    private TicketRow ticket(UUID ticketId, UUID buyer, boolean lock) {
        return store.find(ticketId, buyer, lock)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Payment support ticket not found"));
    }

    private static TicketCreated replayCreation(TicketRow row, String digest) {
        requireMatchingDigest(row.requestDigest(), digest);
        return new TicketCreated(row.summary().ticketId());
    }

    private static void requireMatchingDigest(String stored, String digest) {
        if (!stored.equals(digest)) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "Idempotency-Key reused with a different payload");
        }
    }

    private static Long orderId(String value) {
        if (value == null) {
            return null;
        }
        Long id = Ids.parseCanonical(value);
        if (id == null) {
            throw ApiException.invalid("order_id must be a canonical order ID");
        }
        return id;
    }

    private static String plainText(String value) {
        String text = value.replace("\r\n", "\n").replace('\r', '\n').strip();
        if (text.isBlank() || text.codePoints().anyMatch(c ->
                (Character.isISOControl(c) && c != '\n' && c != '\t') || Character.getType(c) == Character.SURROGATE)) {
            throw ApiException.invalid("The message must contain valid, non-empty plain text");
        }
        return text;
    }

    private static Cursor decodeCursor(String value) {
        if (value == null) {
            return null;
        }
        try {
            String raw = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
            String[] parts = raw.split("\\|", -1);
            if (parts.length == 2) {
                Instant createdAt = Instant.parse(parts[0]);
                UUID id = Ids.parseUuid(parts[1]);
                if (id != null && !createdAt.isBefore(EARLIEST_CURSOR) && !createdAt.isAfter(LATEST_CURSOR)) {
                    return new Cursor(createdAt, id);
                }
            }
        } catch (IllegalArgumentException | DateTimeParseException ignored) {
            // Malformed base64 and timestamps use the same invalid cursor response.
        }
        throw ApiException.invalid("Invalid payment support cursor");
    }
}
