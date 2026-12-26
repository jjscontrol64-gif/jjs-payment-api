package dev.jjs.payment.security;

/** A verified client binding. Membership and transaction ownership still require service checks. */
public record PaymentCaller(String project, String issuer, String client, String subject, Purpose purpose) {
    public enum Purpose { CUSTOMER, WORKER }

    @Override public String toString() {
        return "PaymentCaller[" + purpose + "]";
    }
}
