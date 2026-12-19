package dev.jjs.payment;

import java.util.UUID;

interface PaymentGateway {
    record Approval(UUID operationId, String orderId, String paymentKey, long amount) {}
    record Cancellation(UUID operationId, String paymentKey, String reason) {}
    // Cancel evidence must belong to the requested operation, never an earlier rejection.
    record Result(String orderId, String paymentKey, long totalAmount, String currency, String status,
                  Long balanceAmount, String cancelStatus, Long cancelAmount) {}

    Result confirm(Approval approval);
    Result cancel(Cancellation cancellation);
    Result lookup(String paymentKey, UUID operationId);

    default int reasonLimit() { return 200; }

    enum Issue { RESPONSE_LOST, NOT_FOUND, UNAVAILABLE, PG_INVALID_RESPONSE, PG_AUTH, PG_PENDING,
        PG_CONFLICT, PG_REJECTED, PG_INVALID_REQUEST, PG_TIMEOUT, PG_RATE_LIMITED }

    class Uncertain extends RuntimeException {
        final Issue issue;

        Uncertain(Issue issue) {
            super(issue.name());
            this.issue = issue;
        }
    }
}
