package dev.jjs.payment;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.Assert;

import static dev.jjs.payment.Payment.Status.*;

@Service
class PaymentService {
    private final PaymentStore store;
    private final PaymentGateway gateway;
    private final Clock clock;
    private final Duration staleAfter;

    PaymentService(PaymentStore store, PaymentGateway gateway, Clock clock,
                   @Value("${payments.stale-after}") Duration staleAfter) {
        this.store = store;
        this.gateway = gateway;
        this.clock = clock;
        this.staleAfter = staleAfter;
    }

    public Payment create(UUID trace) {
        return store.create(trace);
    }

    public PaymentStore.Detail detail(UUID id) {
        return store.detail(id);
    }

    public Payment confirm(String orderId, String key, long amount, UUID trace) {
        requireNoTransaction();
        Payment payment = store.byOrder(orderId);
        if (amount != payment.amount()) {
            throw new PaymentError(HttpStatus.BAD_REQUEST, "AMOUNT_MISMATCH", "주문 금액과 일치하지 않습니다.");
        }
        if (payment.status() != READY) {
            return replay(payment, key, trace);
        }

        PaymentStore.Claim claim;
        try {
            claim = store.claimConfirmation(payment, key, clock.instant(), trace);
        } catch (DuplicateKeyException keyAlreadyBound) {
            throw PaymentError.conflict();
        }
        if (!claim.acquired()) {
            return replay(claim.payment(), key, trace);
        }
        Payment saved = claim.payment();
        var request = new PaymentGateway.Approval(saved.operationId(), saved.orderId(),
                saved.paymentKey(), saved.amount());
        return resolve(saved, "CONFIRM", trace, () -> gateway.confirm(request));
    }

    private Payment replay(Payment payment, String key, UUID trace) {
        if (!key.equals(payment.paymentKey())) {
            throw PaymentError.conflict();
        }
        PaymentLog.duplicate(trace, payment, "CONFIRM");
        return payment;
    }

    public Payment cancel(UUID id, String reason, UUID trace) {
        requireNoTransaction();
        Payment payment = store.byId(id);
        if (payment.status() != PAID) {
            if (payment.operation() == Payment.Operation.CANCEL) {
                PaymentLog.duplicate(trace, payment, "CANCEL");
                return payment;
            }
            throw PaymentError.conflict();
        }
        if (reason.length() > gateway.reasonLimit()) {
            throw new PaymentError(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "취소 사유가 너무 깁니다.");
        }
        var claim = store.claimCancellation(payment, clock.instant(), trace);
        if (!claim.acquired()) {
            PaymentLog.duplicate(trace, claim.payment(), "CANCEL");
            return claim.payment();
        }
        Payment saved = claim.payment();
        var request = new PaymentGateway.Cancellation(saved.operationId(), saved.paymentKey(), reason);
        return resolve(saved, "CANCEL", trace, () -> gateway.cancel(request));
    }

    boolean requiresReview(Payment payment) {
        return payment.status() == UNKNOWN && stale(payment);
    }

    private boolean stale(Payment payment) {
        return !clock.instant().isBefore(payment.startedAt().plus(staleAfter));
    }

    public Payment reconcile(UUID id, UUID trace) {
        requireNoTransaction();
        Payment payment = store.byId(id);
        switch (payment.status()) {
            case READY -> throw PaymentError.conflict();
            case FAILED, PAID, CANCELED -> {
                PaymentLog.skipped(trace, payment);
                return payment;
            }
            case CONFIRMING, CANCELING -> {
                if (!stale(payment)) {
                    PaymentLog.skipped(trace, payment);
                    return payment;
                }
            }
            case UNKNOWN -> { /* The gateway call ended without a conclusive result. */ }
        }
        return resolve(payment, "RECONCILE", trace,
                () -> gateway.lookup(payment.paymentKey(), payment.operationId()));
    }

    private Payment resolve(Payment expected, String operation, UUID trace,
                            Supplier<PaymentGateway.Result> call) {
        PaymentGateway.Result result;
        String action = "RECONCILE".equals(operation) ? "LOOKUP" : operation;
        PaymentLog.pgStarted(trace, expected, action);
        long start = System.nanoTime();
        try {
            result = call.get();
        } catch (PaymentGateway.Uncertain ex) {
            PaymentLog.pgFinished(trace, expected, action, start, null, ex.issue);
            return store.finish(expected, UNKNOWN, operation, ex.issue.name(), trace);
        } catch (RuntimeException failure) {
            PaymentLog.pgFinished(trace, expected, action, start, null, PaymentGateway.Issue.UNAVAILABLE);
            throw failure;
        }
        PaymentLog.pgFinished(trace, expected, action, start, result, null);

        if (result == null || result.status() == null) {
            return store.finish(expected, UNKNOWN, operation, "PG_INVALID_RESPONSE", trace);
        }
        if (!expected.orderId().equals(result.orderId()) || !expected.paymentKey().equals(result.paymentKey())
                || expected.amount() != result.totalAmount() || !"KRW".equals(result.currency())) {
            return store.finish(expected, UNKNOWN, operation, "PG_MISMATCH", trace);
        }
        return switch (expected.operation()) {
            case CONFIRM -> resolveApproval(expected, operation, trace, result);
            case CANCEL -> resolveCancellation(expected, operation, trace, result);
        };
    }

    private Payment resolveApproval(Payment expected, String operation, UUID trace, PaymentGateway.Result result) {
        return switch (result.status()) {
            case "DONE" -> Long.valueOf(expected.amount()).equals(result.balanceAmount())
                    && result.cancelStatus() == null && result.cancelAmount() == null
                    ? store.finish(expected, PAID, operation, "APPROVED", trace)
                    : store.finish(expected, UNKNOWN, operation, "PG_INVALID_RESPONSE", trace);
            case "ABORTED", "EXPIRED" -> store.finish(expected, FAILED, operation, result.status(), trace);
            case "READY", "IN_PROGRESS" -> store.finish(expected, UNKNOWN, operation, "PG_PENDING", trace);
            case "CANCELED", "PARTIAL_CANCELED" ->
                    store.finish(expected, UNKNOWN, operation, "PG_UNEXPECTED_CANCEL", trace);
            default -> store.finish(expected, UNKNOWN, operation, "PG_UNRESOLVED", trace);
        };
    }

    private Payment resolveCancellation(Payment expected, String operation, UUID trace, PaymentGateway.Result result) {
        boolean fullAmount = Long.valueOf(expected.amount()).equals(result.cancelAmount());
        if ("CANCELED".equals(result.status()) && Long.valueOf(0).equals(result.balanceAmount())
                && fullAmount && "DONE".equals(result.cancelStatus())) {
            return store.finish(expected, CANCELED, operation, "CANCELED", trace);
        }
        if ("DONE".equals(result.status()) && Long.valueOf(expected.amount()).equals(result.balanceAmount())) {
            if (fullAmount && "REJECTED".equals(result.cancelStatus())) {
                return store.finish(expected, PAID, operation, "CANCEL_REJECTED", trace);
            }
            if (result.cancelStatus() == null && result.cancelAmount() == null) {
                return store.finish(expected, UNKNOWN, operation, "CANCEL_PENDING", trace);
            }
        }
        return store.finish(expected, UNKNOWN, operation, "PG_INVALID_CANCEL", trace);
    }

    private static void requireNoTransaction() {
        Assert.state(!TransactionSynchronizationManager.isActualTransactionActive(),
                "Payment gateway orchestration must run outside a transaction");
    }
}
