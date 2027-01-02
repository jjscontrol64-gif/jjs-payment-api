package dev.jjs.payment.v1;

import dev.jjs.payment.PaymentGateway;
import dev.jjs.payment.security.PaymentCaller;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

/**
 * Management path for a payment that lookups never settle. The operator names the command and a reason, nothing else.
 * This class decides from the PG's answers whether it may be closed, and never writes to the PG.
 */
@RestController
@ConditionalOnProperty(name="payments.v1.closure.enabled", havingValue="true")
class V1Closure {
    private static final List<String> REASONS = List.of("ALERT_REVIEW","CUSTOMER_REQUEST","PG_INQUIRY");
    private final ClosureStore store;
    private final PaymentGateway gateway;
    private final Duration maxAuthAge;

    record Closing(UUID paymentId, UUID commandId, String action, String status, boolean closedByOperator) {}

    V1Closure(ClosureStore store, PaymentGateway gateway,
              @Value("${payments.v1.closure.max-auth-age:5m}") Duration maxAuthAge) {
        if (maxAuthAge.toSeconds()<1) throw new IllegalStateException("Invalid reauthentication limit");
        this.store = store;
        this.gateway = gateway;
        this.maxAuthAge = maxAuthAge;
    }

    @PostMapping("/v1/operations/commands/{id}/close")
    ResponseEntity<?> close(@AuthenticationPrincipal PaymentCaller caller, @PathVariable String id,
                            HttpServletRequest request, @RequestAttribute UUID traceId) {
        UUID command = V1Reads.parse(id);
        String reason;
        try {
            if (command==null) return V1Approval.error(400,"INVALID_REQUEST",traceId);
            reason = parse(request);
        } catch (IOException | IllegalArgumentException | tools.jackson.core.JacksonException invalid) {
            return V1Approval.error(400,"INVALID_REQUEST",traceId);
        }
        return V1Approval.guarded(traceId,() -> {
            if (caller.purpose()!=PaymentCaller.Purpose.OPERATOR) throw new V1Approval.Refused();
            if (!V1Cancellation.recentlyAuthenticated(caller,maxAuthAge)) throw new V1Approval.Reauthenticate();
            var open = store.inspect(caller,command);
            if (open.finished()) return () -> ResponseEntity.ok(open.answer());
            // Only the local mock can answer everything closing needs. V1Database refuses closing with Toss.
            if (!"MOCK".equals(open.provider())) throw new V1Approval.Unavailable();
            if (!open.due()) throw new ApprovalStore.Conflict("TOO_EARLY");
            if (!open.sameKey()) throw new ApprovalStore.Conflict("CREDENTIAL_CHANGED");
            if (open.known()) throw new ApprovalStore.Conflict("NOT_CLOSABLE");
            if (open.operation().action().equals("CONFIRM") && open.remaining()!=null && open.remaining()>0)
                return () -> again(open,open.remaining());
            return () -> conclude(caller,open,reason,traceId);
        });
    }

    /** No transaction is open while the PG is asked. What was asked is stored before anything is decided. */
    private ResponseEntity<?> conclude(PaymentCaller caller, ClosureStore.Case open, String reason, UUID trace) {
        var evidence = PgEvidence.gather(store.base,gateway,open.operation());
        int number;
        try {
            number = store.record(caller,open,evidence,trace);
        } catch (DuplicateKeyException simultaneous) {
            throw new ApprovalStore.Conflict("STATE_CONFLICT");
        }
        if (!evidence.key().status().equals("UNKNOWN")) {
            store.hurry(open.operation().command());
            throw new ApprovalStore.Conflict("RESULT_AVAILABLE");
        }
        if (!evidence.absent() && !evidence.key().code().equals(PgEvidence.ELSEWHERE)) {
            if (evidence.unanswered()) throw new V1Approval.Unavailable();
            throw new ApprovalStore.Conflict(open.operation().action().equals("CONFIRM") && evidence.unproven()
                    ? "REFERENCE_FAILED" : "NOT_CLOSABLE");
        }
        var closed = store.close(caller,open,number,reason,trace);
        return closed.isPresent() ? ResponseEntity.ok(closed.get()) : again(open,ClosureStore.GAP);
    }

    private static ResponseEntity<?> again(ClosureStore.Case open, int seconds) {
        return ResponseEntity.accepted().header("Retry-After",Integer.toString(seconds)).body(open.answer());
    }

    private static String parse(HttpServletRequest request) throws IOException {
        var body = V1Creation.json(request);
        var reason = body.path("reasonCode");
        if (body.size()!=1 || !reason.isString() || !REASONS.contains(reason.asString())) throw new IllegalArgumentException();
        return reason.asString();
    }
}
