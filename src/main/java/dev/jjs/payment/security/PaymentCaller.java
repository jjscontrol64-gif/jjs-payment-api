package dev.jjs.payment.security;

import java.time.Instant;

/**
 * A verified client binding. Membership and transaction ownership still require service checks.
 * authTime is the signed login time, or null if the token has none. It is never derived from the issue time.
 */
public record PaymentCaller(String project, String issuer, String client, String subject, Purpose purpose,
                            Instant authTime) {
    public PaymentCaller(String project, String issuer, String client, String subject, Purpose purpose) {
        this(project,issuer,client,subject,purpose,null);
    }

    public enum Purpose { CUSTOMER, WORKER, OPERATOR }

    @Override public String toString() {
        return "PaymentCaller[" + purpose + "]";
    }
}
