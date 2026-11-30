package com.ecommerce.order.web.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class PaymentSupportDtos {

    private PaymentSupportDtos() {}

    public enum Category { DUPLICATE_CHARGE, CHARGED_NO_ORDER, REFUND_NOT_RECEIVED, OTHER }

    public enum Status { OPEN, IN_PROGRESS, RESOLVED }

    public enum Author { BUYER, ADMIN }

    public record CreateTicket(@Size(max = 19) String orderId, @NotNull Category category,
                               @NotBlank @Size(max = 2000) String description) {}

    public record BuyerMessage(@NotBlank @Size(max = 2000) String message) {}

    public record AdminUpdate(@NotNull @Min(1) Integer expectedVersion, Status status,
                              @Size(max = 2000) String message) {}

    public record TicketCreated(UUID ticketId) {}

    public record UpdateReceipt(UUID ticketId, int version, Status status) {}

    public record TicketSummary(UUID ticketId, UUID buyerId, String orderId, String orderCode, Category category,
                                Status status, Instant createdAt, Instant updatedAt) {}

    public record TicketPage(List<TicketSummary> items, String nextCursor) {}

    public record TicketDetail(TicketSummary ticket, String paymentTransactionId, String description, int version,
                               List<TicketUpdate> updates) {}

    public record TicketUpdate(int version, Author author, String message, Status previousStatus, Status status,
                               Instant createdAt) {}
}
