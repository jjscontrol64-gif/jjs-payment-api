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

    enum Issue { RESPONSE_LOST, NOT_FOUND, UNAVAILABLE }

    class Uncertain extends RuntimeException {
        final Issue issue;

        Uncertain(Issue issue) {
            super(issue.name());
            this.issue = issue;
        }
    }
}
