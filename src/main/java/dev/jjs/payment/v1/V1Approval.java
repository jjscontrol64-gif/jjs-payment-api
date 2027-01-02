package dev.jjs.payment.v1;

import dev.jjs.payment.PaymentGateway;
import dev.jjs.payment.PaymentGateway.Verdict;
import dev.jjs.payment.security.PaymentCaller;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Duration;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name="payments.v1.approval.enabled", havingValue="true")
class V1Approval {
    private static final String CONFIRM = "payments:confirm";
    private static final String RECONCILE = "payments:reconcile";
    private final ApprovalStore store;
    private final OrderReadVerifier orders;
    private final PaymentGateway gateway;
    private final Duration attemptTtl;
    private final Duration staleAfter;

    V1Approval(ApprovalStore store, OrderReadVerifier orders, PaymentGateway gateway,
               @Value("${payments.v1.approval.attempt-ttl:10m}") Duration attemptTtl,
               @Value("${payments.stale-after}") Duration staleAfter) {
        if (attemptTtl.toSeconds()<1 || staleAfter.toSeconds()<1) throw new IllegalStateException("Invalid approval timing");
        this.store = store;
        this.orders = orders;
        this.gateway = gateway;
        this.attemptTtl = attemptTtl;
        this.staleAfter = staleAfter;
    }

    @PostMapping("/v1/payments/{id}/attempts")
    ResponseEntity<?> attempt(@AuthenticationPrincipal PaymentCaller caller, @PathVariable String id,
                              HttpServletRequest request, @RequestAttribute UUID traceId) {
        UUID payment = V1Reads.parse(id);
        if (payment==null || hasBody(request)) return error(400,"INVALID_REQUEST",traceId);
        return guarded(traceId,() -> {
            var checked = store.inspect(caller,payment,CONFIRM,null);
            boolean ready = ready(checked);
            authorize(caller,payment,CONFIRM,null,checked,ready ? "ATTEMPT" : "REPLAY");
            if (!ready) throw new ApprovalStore.Conflict("STATE_CONFLICT");
            requireMerchant(checked,gateway);
            var issued = store.issue(caller,checked.target(),attemptTtl,gateway.browserKey());
            return () -> ResponseEntity.status(201).body(issued);
        });
    }

    @PostMapping("/v1/payments/{id}/confirm")
    ResponseEntity<?> confirm(@AuthenticationPrincipal PaymentCaller caller, @PathVariable String id,
                              HttpServletRequest request, @RequestAttribute UUID traceId) {
        UUID payment = V1Reads.parse(id);
        ApprovalStore.Confirm input;
        try {
            if (payment==null) return error(400,"INVALID_REQUEST",traceId);
            input = parse(request);
        } catch (IOException | IllegalArgumentException | tools.jackson.core.JacksonException invalid) {
            return error(400,"INVALID_REQUEST",traceId);
        }
        return guarded(traceId,() -> {
            var checked = store.inspect(caller,payment,CONFIRM,input);
            boolean fresh = checked.keyed()==null && ready(checked);
            authorize(caller,payment,CONFIRM,input,checked,fresh ? "CONFIRM" : "REPLAY");
            if (checked.keyed()!=null) {
                if (!checked.keyed().sameRequest()) throw new ApprovalStore.Conflict("IDEMPOTENCY_CONFLICT");
                return () -> answer(store.result(caller,payment,CONFIRM,checked.keyed().command()));
            }
            if (!fresh) throw new ApprovalStore.Conflict("STATE_CONFLICT");
            if (input.amount()!=checked.target().row().snapshot().amount()) throw new AmountMismatch();
            if (!input.pgOrder().equals(checked.target().pgOrder())) throw new ApprovalStore.Conflict("ATTEMPT_CONFLICT");
            requireMerchant(checked,gateway);
            var claimed = store.claim(caller,checked,input,traceId);
            // The claim is committed. This is the only PG write, and the caller of guarded never repeats it.
            return () -> settle(store,caller,CONFIRM,claimed,traceId,() -> gateway.confirm(new PaymentGateway.Approval(
                    claimed.command(),claimed.pgOrder(),claimed.paymentKey(),claimed.amount())));
        });
    }

    @PostMapping("/v1/payments/{id}/reconcile")
    ResponseEntity<?> reconcile(@AuthenticationPrincipal PaymentCaller caller, @PathVariable String id,
                                HttpServletRequest request, @RequestAttribute UUID traceId) {
        UUID payment = V1Reads.parse(id);
        if (payment==null || hasBody(request)) return error(400,"INVALID_REQUEST",traceId);
        return guarded(traceId,() -> {
            var checked = store.inspect(caller,payment,RECONCILE,null);
            var now = checked.target().row().snapshot();
            boolean pending = "PENDING".equals(now.outcome());
            authorize(caller,payment,RECONCILE,null,checked,pending ? "RECONCILE" : "REPLAY");
            if (!pending) throw new ApprovalStore.Conflict("STATE_CONFLICT");
            requireMerchant(checked,gateway);
            var unresolved = store.recover(caller,checked.target(),staleAfter);
            return () -> settle(store,caller,RECONCILE,unresolved,traceId,
                    () -> gateway.lookup(unresolved.paymentKey(),unresolved.command()));
        });
    }

    private static class AmountMismatch extends RuntimeException {}
    static class Refused extends RuntimeException {}
    static class Unavailable extends RuntimeException {}
    static class Reauthenticate extends RuntimeException {}

    /**
     * Repeats authorization and local claims after a lost race, up to three times.
     * The returned step runs once, outside the retry, because it may contact the PG.
     */
    static ResponseEntity<?> guarded(UUID trace, Supplier<Supplier<ResponseEntity<?>>> prepare) {
        try {
            for (int round=0; round<3; round++) {
                Supplier<ResponseEntity<?>> step;
                try {
                    step = prepare.get();
                } catch (ApprovalStore.Changed | DuplicateKeyException | TransientDataAccessException race) {
                    continue;
                }
                return step.get();
            }
        } catch (ApprovalStore.Missing denied) {
            return error(404,"NOT_FOUND",trace);
        } catch (Refused inactive) {
            return error(403,"FORBIDDEN",trace);
        } catch (Reauthenticate stale) {
            return error(403,"REAUTHENTICATION_REQUIRED",trace);
        } catch (AmountMismatch mismatch) {
            return error(400,"AMOUNT_MISMATCH",trace);
        } catch (ApprovalStore.Conflict conflict) {
            return error(409,conflict.code,trace);
        } catch (Unavailable | DataAccessException | TransactionException | IllegalStateException unavailable) {
            // Never expose SQL, keys or PG details. An already claimed payment is recovered by lookup.
        }
        return error(503,"UNAVAILABLE",trace);
    }

    private void authorize(PaymentCaller caller, UUID id, String scope, ApprovalStore.Confirm input,
                           ApprovalStore.Candidate checked, String action) {
        authorize(orders,caller,checked,action,null,() -> store.inspect(caller,id,scope,input));
    }

    static void authorize(OrderReadVerifier orders, PaymentCaller caller, ApprovalStore.Candidate checked, String action,
                          UUID intent, Supplier<ApprovalStore.Candidate> again) {
        var decision = orders.verify(caller,checked.target().row(),action,intent);
        switch (decision) {
            case ALLOW -> {}
            case MISSING -> throw new ApprovalStore.Missing();
            case INACTIVE -> throw new Refused();
            case UNAVAILABLE -> throw new Unavailable();
            case AMOUNT_MISMATCH -> throw new AmountMismatch();
            case STATE_CONFLICT, RESERVATION_CONFLICT -> {
                // The same request may have won meanwhile. Start over and return its result instead.
                if (!checked.equals(again.get())) throw new ApprovalStore.Changed();
                throw new ApprovalStore.Conflict(decision.name());
            }
        }
    }

    static ResponseEntity<?> settle(ApprovalStore store, PaymentCaller caller, String scope, ApprovalStore.Operation op,
                                    UUID trace, Supplier<PaymentGateway.Result> call) {
        store.finish(op,judge(op,call),trace);
        return answer(store.result(caller,op.payment(),scope,op.command()));
    }

    /** Calls the PG once. A failed call is an unresolved result, never a refusal. */
    static Verdict judge(ApprovalStore.Operation op, Supplier<PaymentGateway.Result> call) {
        try {
            var reply = call.get();
            return op.action().equals("CANCEL")
                    ? PaymentGateway.judgeCancellation(reply,op.pgOrder(),op.paymentKey(),op.amount())
                    : PaymentGateway.judgeApproval(reply,op.pgOrder(),op.paymentKey(),op.amount());
        } catch (PaymentGateway.Uncertain uncertain) {
            return new Verdict("UNKNOWN",uncertain.issue.name());
        } catch (RuntimeException failure) {
            return new Verdict("UNKNOWN","UNAVAILABLE");
        }
    }

    private static boolean ready(ApprovalStore.Candidate checked) { return "READY".equals(checked.target().status()); }

    // One gateway is connected at a time. Never send another provider's payment through it.
    static void requireMerchant(ApprovalStore.Candidate checked, PaymentGateway gateway) {
        if (!gateway.provider().equals(checked.target().provider())) throw new Unavailable();
    }

    static ResponseEntity<?> answer(V1Store.Snapshot result) {
        return "PENDING".equals(result.outcome()) ? ResponseEntity.accepted().header("Retry-After","5").body(result)
                : ResponseEntity.ok(result);
    }

    private static boolean hasBody(HttpServletRequest request) {
        try {
            return request.getInputStream().read()!=-1;
        } catch (IOException unreadable) {
            return true;
        }
    }

    static ResponseEntity<?> error(int status, String code, UUID trace) {
        return ResponseEntity.status(status).body(new V1Reads.Error(code,"Payment request failed",trace));
    }

    private static ApprovalStore.Confirm parse(HttpServletRequest request) throws IOException {
        UUID key = V1Creation.key(request);
        var body = V1Creation.json(request);
        var attempt = body.path("attemptId");
        var order = body.path("pgOrderId");
        var paymentKey = body.path("paymentKey");
        if (body.size()!=4 || !attempt.isString() || !order.isString() || !paymentKey.isString()
                || V1Reads.parse(attempt.asString())==null || !order.asString().matches("[A-Za-z0-9_-]{1,64}")
                || !paymentKey.asString().matches("(?U)[^\\s\\p{Cntrl}]{1,200}")) throw new IllegalArgumentException();
        return new ApprovalStore.Confirm(V1Reads.parse(attempt.asString()),order.asString(),paymentKey.asString(),
                V1Creation.number(body.path("amount")),key);
    }
}
