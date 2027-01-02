package dev.jjs.payment.v1;

import dev.jjs.payment.PaymentGateway;
import dev.jjs.payment.security.PaymentCaller;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

/** Full cancellation of an unfulfilled order. Unresolved results are settled by V1Approval's reconcile, by lookup only. */
@RestController
@ConditionalOnProperty(name="payments.v1.cancellation.enabled", havingValue="true")
class V1Cancellation {
    private final CancellationStore store;
    private final OrderReadVerifier orders;
    private final PaymentGateway gateway;
    private final Duration maxAuthAge;

    V1Cancellation(CancellationStore store, OrderReadVerifier orders, PaymentGateway gateway,
                   @Value("${payments.v1.cancellation.max-auth-age:5m}") Duration maxAuthAge) {
        if (maxAuthAge.toSeconds()<1) throw new IllegalStateException("Invalid reauthentication limit");
        this.store = store;
        this.orders = orders;
        this.gateway = gateway;
        this.maxAuthAge = maxAuthAge;
    }

    @PostMapping("/v1/payments/{id}/cancel")
    ResponseEntity<?> cancel(@AuthenticationPrincipal PaymentCaller caller, @PathVariable String id,
                             HttpServletRequest request, @RequestAttribute UUID traceId) {
        UUID payment = V1Reads.parse(id);
        CancellationStore.Cancel input;
        try {
            if (payment==null) return V1Approval.error(400,"INVALID_REQUEST",traceId);
            input = parse(request);
        } catch (IOException | IllegalArgumentException | tools.jackson.core.JacksonException invalid) {
            return V1Approval.error(400,"INVALID_REQUEST",traceId);
        }
        return V1Approval.guarded(traceId,() -> {
            var checked = store.inspect(caller,payment,input);
            boolean fresh = checked.keyed()==null && "PAID".equals(checked.target().status());
            V1Approval.authorize(orders,caller,checked,fresh ? "CANCEL" : "REPLAY",fresh ? input.intent() : null,
                    () -> store.inspect(caller,payment,input));
            if (checked.keyed()!=null) {
                if (!checked.keyed().sameRequest()) throw new ApprovalStore.Conflict("IDEMPOTENCY_CONFLICT");
                return () -> V1Approval.answer(store.base.result(caller,payment,"payments:cancel",checked.keyed().command()));
            }
            if (!fresh) throw new ApprovalStore.Conflict("STATE_CONFLICT");
            V1Approval.requireMerchant(checked,gateway);
            // Checked last, so a slow project reply cannot stretch the limit. Stored results never need it.
            if (!recentlyAuthenticated(caller,maxAuthAge)) throw new V1Approval.Reauthenticate();
            var claimed = store.claim(caller,checked,input,traceId);
            // The claim is committed. This is the only PG write, and the caller of guarded never repeats it.
            return () -> V1Approval.settle(store.base,caller,"payments:cancel",claimed,traceId,() -> gateway.cancel(
                    new PaymentGateway.Cancellation(claimed.command(),claimed.paymentKey(),input.reason())));
        });
    }

    static boolean recentlyAuthenticated(PaymentCaller caller, Duration maxAuthAge) {
        var now = Instant.now();
        return caller.authTime()!=null && !caller.authTime().isAfter(now)
                && !caller.authTime().isBefore(now.minus(maxAuthAge));
    }

    private static CancellationStore.Cancel parse(HttpServletRequest request) throws IOException {
        UUID intent = V1Creation.key(request);
        var body = V1Creation.json(request);
        var reason = body.path("cancelReason");
        if (body.size()!=1 || !reason.isString() || reason.asString().isBlank()
                || reason.asString().codePointCount(0,reason.asString().length())>161
                || !reason.asString().matches("[^\\x00-\\x1F\\x7F]+")) throw new IllegalArgumentException();
        return new CancellationStore.Cancel(intent,reason.asString());
    }
}
