package com.ecommerce.order.web;

import com.ecommerce.order.common.ApiException;
import com.ecommerce.order.common.ErrorCode;
import com.ecommerce.order.common.Ids;
import com.ecommerce.order.service.PaymentSupportService;
import com.ecommerce.order.web.dto.PaymentSupportDtos.AdminUpdate;
import com.ecommerce.order.web.dto.PaymentSupportDtos.BuyerMessage;
import com.ecommerce.order.web.dto.PaymentSupportDtos.Category;
import com.ecommerce.order.web.dto.PaymentSupportDtos.CreateTicket;
import com.ecommerce.order.web.dto.PaymentSupportDtos.Status;
import com.ecommerce.order.web.dto.PaymentSupportDtos.TicketCreated;
import com.ecommerce.order.web.dto.PaymentSupportDtos.TicketDetail;
import com.ecommerce.order.web.dto.PaymentSupportDtos.TicketPage;
import com.ecommerce.order.web.dto.PaymentSupportDtos.UpdateReceipt;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.UUID;

@RestController
@Validated
public class PaymentSupportController {

    private static final String BUYER = "/api/v1/payment-support-tickets";
    private static final String ADMIN = "/api/v1/admin/payment-support-tickets";
    private static final CacheControl PRIVATE = CacheControl.noStore().cachePrivate();

    private final PaymentSupportService service;

    public PaymentSupportController(PaymentSupportService service) {
        this.service = service;
    }

    @PostMapping(BUYER)
    public ResponseEntity<TicketCreated> create(
            @RequestHeader("Idempotency-Key") @NotBlank @Size(min = 16, max = 128) String key,
            @Valid @RequestBody CreateTicket request) {
        var result = service.create(actor(Caller.Kind.BUYER), key, request);
        return ResponseEntity.created(URI.create(BUYER + "/" + result.ticketId())).cacheControl(PRIVATE).body(result);
    }

    @GetMapping(BUYER)
    public ResponseEntity<TicketPage> listMine(
            @RequestParam(name = "order_id", required = false) @Size(max = 19) String orderId,
            @RequestParam(required = false) Status status,
            @RequestParam(required = false) @Size(min = 1, max = 128) String cursor,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        return privateOk(service.list(actor(Caller.Kind.BUYER), orderId, null, status, cursor, limit));
    }

    @GetMapping(BUYER + "/{ticketId}")
    public ResponseEntity<TicketDetail> mine(@PathVariable String ticketId) {
        return privateOk(service.detail(ticketId(ticketId), actor(Caller.Kind.BUYER)));
    }

    @PostMapping(BUYER + "/{ticketId}/messages")
    public ResponseEntity<UpdateReceipt> message(
            @PathVariable String ticketId,
            @RequestHeader("Idempotency-Key") @NotBlank @Size(min = 16, max = 128) String key,
            @Valid @RequestBody BuyerMessage request) {
        return privateOk(service.message(ticketId(ticketId), actor(Caller.Kind.BUYER), key, request));
    }

    @GetMapping(ADMIN)
    public ResponseEntity<TicketPage> listAdmin(
            @RequestParam(name = "order_id", required = false) @Size(max = 19) String orderId,
            @RequestParam(required = false) Category category,
            @RequestParam(required = false) Status status,
            @RequestParam(required = false) @Size(min = 1, max = 128) String cursor,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        actor(Caller.Kind.ADMIN);
        return privateOk(service.list(null, orderId, category, status, cursor, limit));
    }

    @GetMapping(ADMIN + "/{ticketId}")
    public ResponseEntity<TicketDetail> admin(@PathVariable String ticketId) {
        actor(Caller.Kind.ADMIN);
        return privateOk(service.detail(ticketId(ticketId), null));
    }

    @PostMapping(ADMIN + "/{ticketId}/updates")
    public ResponseEntity<UpdateReceipt> update(
            @PathVariable String ticketId,
            @RequestHeader("Idempotency-Key") @NotBlank @Size(min = 16, max = 128) String key,
            @Valid @RequestBody AdminUpdate request) {
        return privateOk(service.update(ticketId(ticketId), actor(Caller.Kind.ADMIN), key, request));
    }

    private static UUID ticketId(String value) {
        UUID id = Ids.parseUuid(value);
        if (id == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "Payment support ticket not found");
        }
        return id;
    }

    private static UUID actor(Caller.Kind kind) {
        Caller caller = Caller.current();
        if (caller == null) {
            throw new ApiException(ErrorCode.UNAUTHENTICATED, "Missing trusted identity from the API Gateway");
        }
        if (caller.kind() != kind) {
            throw new ApiException(ErrorCode.FORBIDDEN, "Caller does not have access to this payment support route");
        }
        return caller.userId();
    }

    private static <T> ResponseEntity<T> privateOk(T body) {
        return ResponseEntity.ok().cacheControl(PRIVATE).body(body);
    }
}
