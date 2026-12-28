package dev.jjs.payment.v1;

import dev.jjs.payment.security.PaymentCaller;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name="payments.v1.database.enabled", havingValue="true")
class V1Reads {
    private final V1Store store;
    private final OrderReadVerifier orders;

    V1Reads(V1Store store, OrderReadVerifier orders) {
        this.store = store;
        this.orders = orders;
    }

    @GetMapping("/v1/payments/{id}")
    ResponseEntity<?> payment(@AuthenticationPrincipal PaymentCaller caller, @PathVariable String id,
                              @RequestAttribute UUID traceId) {
        UUID paymentId = parse(id);
        if (paymentId==null) return invalid(traceId);
        var candidate = store.owned(caller,paymentId);
        if (candidate.isEmpty()) return missing(traceId);
        var owned = candidate.get();
        // No DB transaction or connection is held across the project call.
        return switch (orders.verify(caller,owned)) {
            case MISSING -> missing(traceId);
            case INACTIVE -> ResponseEntity.status(403).body(new Error("FORBIDDEN","Access denied",traceId));
            case UNAVAILABLE, STATE_CONFLICT, RESERVATION_CONFLICT, AMOUNT_MISMATCH -> unavailable(traceId);
            case ALLOW -> {
                var current = store.owned(caller,paymentId);
                if (current.isEmpty()) yield missing(traceId);
                if (!current.get().equals(owned)) yield unavailable(traceId);
                yield ResponseEntity.ok(owned.snapshot());
            }
        };
    }

    @GetMapping("/v1/events/{id}")
    ResponseEntity<?> event(@AuthenticationPrincipal PaymentCaller caller, @PathVariable String id,
                            @RequestAttribute UUID traceId) {
        UUID eventId = parse(id);
        if (eventId==null) return invalid(traceId);
        var event = store.event(caller,eventId);
        return event.isPresent() ? ResponseEntity.ok(event.get()) : missing(traceId);
    }

    @GetMapping("/v1/payments/{id}/events/{sequence}")
    ResponseEntity<?> bySequence(@AuthenticationPrincipal PaymentCaller caller, @PathVariable String id,
                                 @PathVariable String sequence, @RequestAttribute UUID traceId) {
        UUID payment = parse(id);
        if (payment==null || !sequence.matches("[1-9][0-9]{0,15}") || Long.parseLong(sequence)>9007199254740991L)
            return invalid(traceId);
        var event = store.event(caller,payment,Long.parseLong(sequence));
        return event.isPresent() ? ResponseEntity.ok(event.get()) : missing(traceId);
    }

    static UUID parse(String text) {
        try {
            UUID id = UUID.fromString(text);
            return id.toString().equalsIgnoreCase(text) ? id : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    record Error(String code,String message,UUID traceId) {}

    private static ResponseEntity<Error> invalid(UUID trace) {
        return ResponseEntity.badRequest().body(new Error("INVALID_REQUEST","Invalid identifier",trace));
    }

    private static ResponseEntity<Error> missing(UUID trace) {
        return ResponseEntity.status(404).body(new Error("NOT_FOUND","Resource not found",trace));
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Error> unavailable(@RequestAttribute UUID traceId) {
        return ResponseEntity.status(503).body(new Error("UNAVAILABLE","Verification unavailable",traceId));
    }
}
