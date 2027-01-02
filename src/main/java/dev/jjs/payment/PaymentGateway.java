package dev.jjs.payment;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

public interface PaymentGateway {
    record Approval(UUID operationId, String orderId, String paymentKey, long amount) {}
    record Cancellation(UUID operationId, String paymentKey, String reason) {}
    // Cancel evidence must belong to the requested operation, never an earlier rejection.
    record Result(String orderId, String paymentKey, long totalAmount, String currency, String status,
                  Long balanceAmount, String cancelStatus, Long cancelAmount) {}

    /** The merchant_accounts.provider whose payments this gateway may handle. Any other payment must be refused. */
    String provider();
    /** Public browser setting of the connected merchant. Never a secret. */
    String browserKey();

    Result confirm(Approval approval);
    Result cancel(Cancellation cancellation);
    Result lookup(String paymentKey, UUID operationId);

    // Only closing an approval needs these two. A gateway that cannot answer them completely makes closing impossible.
    default Result lookupOrder(String orderId, UUID operationId) { throw new Uncertain(Issue.UNAVAILABLE); }
    /** Every order ID the PG processed in the period, or an exception. Never a partial list. */
    default Set<String> orders(Instant from, Instant to, UUID operationId) { throw new Uncertain(Issue.UNAVAILABLE); }

    record Verdict(String status, String code) {}

    /** Only matching, complete evidence settles an approval. Everything else stays UNKNOWN. */
    static Verdict judgeApproval(Result result, String orderId, String paymentKey, long amount) {
        if (result == null || result.status() == null) return new Verdict("UNKNOWN", "PG_INVALID_RESPONSE");
        if (!orderId.equals(result.orderId()) || !paymentKey.equals(result.paymentKey())
                || amount != result.totalAmount() || !"KRW".equals(result.currency())) {
            return new Verdict("UNKNOWN", "PG_MISMATCH");
        }
        return switch (result.status()) {
            case "DONE" -> Long.valueOf(amount).equals(result.balanceAmount())
                    && result.cancelStatus() == null && result.cancelAmount() == null
                    ? new Verdict("PAID", "APPROVED") : new Verdict("UNKNOWN", "PG_INVALID_RESPONSE");
            case "ABORTED", "EXPIRED" -> new Verdict("FAILED", result.status());
            case "READY", "IN_PROGRESS" -> new Verdict("UNKNOWN", "PG_PENDING");
            case "CANCELED", "PARTIAL_CANCELED" -> new Verdict("UNKNOWN", "PG_UNEXPECTED_CANCEL");
            default -> new Verdict("UNKNOWN", "PG_UNRESOLVED");
        };
    }

    /** An approval that is still intact proves nothing about a cancellation. Only its own refusal does. */
    static Verdict judgeCancellation(Result result, String orderId, String paymentKey, long amount) {
        if (result == null || result.status() == null) return new Verdict("UNKNOWN", "PG_INVALID_RESPONSE");
        if (!orderId.equals(result.orderId()) || !paymentKey.equals(result.paymentKey())
                || amount != result.totalAmount() || !"KRW".equals(result.currency())) {
            return new Verdict("UNKNOWN", "PG_MISMATCH");
        }
        boolean full = Long.valueOf(amount).equals(result.cancelAmount());
        if ("CANCELED".equals(result.status()) && Long.valueOf(0).equals(result.balanceAmount())
                && full && "DONE".equals(result.cancelStatus())) return new Verdict("CANCELED", "CANCELED");
        if ("DONE".equals(result.status()) && Long.valueOf(amount).equals(result.balanceAmount())) {
            if (full && "REJECTED".equals(result.cancelStatus())) return new Verdict("PAID", "CANCEL_REJECTED");
            if (result.cancelStatus() == null && result.cancelAmount() == null) {
                return new Verdict("UNKNOWN", "CANCEL_PENDING");
            }
        }
        return new Verdict("UNKNOWN", "PG_INVALID_CANCEL");
    }

    default int reasonLimit() { return 200; }

    enum Issue { RESPONSE_LOST, NOT_FOUND, UNAVAILABLE, PG_INVALID_RESPONSE, PG_AUTH, PG_PENDING,
        PG_CONFLICT, PG_REJECTED, PG_INVALID_REQUEST, PG_TIMEOUT, PG_RATE_LIMITED }

    class Uncertain extends RuntimeException {
        public final Issue issue;

        public Uncertain(Issue issue) {
            super(issue.name());
            this.issue = issue;
        }
    }
}
