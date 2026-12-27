package dev.jjs.payment.security;

/** A missing registration never grants a fallback identity. */
public interface PaymentRegistry {
    record Registration(String project, PaymentCaller.Purpose purpose, String workerSubject) {}

    Registration resolve(String issuer, String client);
}
