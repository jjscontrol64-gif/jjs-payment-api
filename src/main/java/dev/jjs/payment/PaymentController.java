package dev.jjs.payment;

import com.fasterxml.jackson.annotation.JsonCreator;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/payments")
class PaymentController {
    private final PaymentService service;

    PaymentController(PaymentService service) {
        this.service = service;
    }

    record Confirm(@NotBlank @Size(max = 64) @Pattern(regexp = "[^\\x00]*") String orderId,
                   @NotBlank @Size(max = 200) @Pattern(regexp = "[^\\x00]*") String paymentKey,
                   @Positive long amount) {
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        static Confirm parse(JsonNode input) {
            var order = input.path("orderId");
            var key = input.path("paymentKey");
            var amount = input.path("amount");
            return new Confirm(order.isString() ? order.asString() : null, key.isString() ? key.asString() : null,
                    amount.isIntegralNumber() && amount.canConvertToLong() ? amount.asLong() : 0);
        }
    }

    record Cancel(@NotBlank @Size(max = 200) @Pattern(regexp = "[^\\x00]*") String cancelReason) {
        // Reject partial-amount fields and scalar coercion before acquiring the cancellation.
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        static Cancel parse(JsonNode input) {
            var reason = input.path("cancelReason");
            return new Cancel(input.size() == 1 && reason.isString() ? reason.asString() : null);
        }
    }

    record View(UUID id, String orderId, String orderName, long amount, Payment.Status status, Payment.Operation operation,
                String lookupUrl, boolean reviewRequired, List<Payment.Event> events) {}

    private View view(Payment payment, List<Payment.Event> events) {
        return new View(payment.id(), payment.orderId(), payment.orderName(), payment.amount(),
                payment.status(), payment.operation(), "/api/payments/" + payment.id(),
                service.requiresReview(payment), events);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    View create(@RequestAttribute UUID traceId) {
        return view(service.create(traceId), null);
    }

    @GetMapping("/{id}")
    View detail(@PathVariable UUID id) {
        var detail = service.detail(id);
        return view(detail.payment(), detail.events());
    }

    @PostMapping("/confirm")
    ResponseEntity<View> confirm(@Valid @RequestBody Confirm input, @RequestAttribute UUID traceId) {
        return result(service.confirm(input.orderId(), input.paymentKey(), input.amount(), traceId));
    }

    @PostMapping("/{id}/cancel")
    ResponseEntity<View> cancel(@PathVariable UUID id, @Valid @RequestBody Cancel input, @RequestAttribute UUID traceId) {
        return result(service.cancel(id, input.cancelReason(), traceId));
    }

    @PostMapping("/{id}/reconcile")
    ResponseEntity<View> reconcile(@PathVariable UUID id, @RequestAttribute UUID traceId) {
        return result(service.reconcile(id, traceId));
    }

    private ResponseEntity<View> result(Payment payment) {
        HttpStatus status = switch (payment.status()) {
            case CONFIRMING, CANCELING, UNKNOWN -> HttpStatus.ACCEPTED;
            default -> HttpStatus.OK;
        };
        return ResponseEntity.status(status).body(view(payment, null));
    }

    record ErrorBody(String code, String message, UUID traceId) {}

    @ExceptionHandler(PaymentError.class)
    ResponseEntity<ErrorBody> paymentError(PaymentError error, @RequestAttribute UUID traceId) {
        PaymentLog.error(traceId, error.code);
        return ResponseEntity.status(error.status).body(new ErrorBody(error.code, error.getMessage(), traceId));
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    ErrorBody invalid(@RequestAttribute UUID traceId) {
        PaymentLog.error(traceId, "INVALID_REQUEST");
        return new ErrorBody("INVALID_REQUEST", "요청 형식을 확인하세요.", traceId);
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    ErrorBody unavailable(@RequestAttribute UUID traceId) {
        PaymentLog.error(traceId, "STORAGE_UNAVAILABLE");
        return new ErrorBody("STORAGE_UNAVAILABLE", "주문 상태를 다시 조회하세요.", traceId);
    }
}
