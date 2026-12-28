package dev.jjs.payment.security;

import java.util.Set;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/** A missing registration never grants a fallback identity. */
public interface PaymentRegistry {
    record Registration(String project, PaymentCaller.Purpose purpose, String workerSubject, Set<String> scopes) {
        // Static settings bind through this constructor, so they can grant reads but never payment writes.
        @ConstructorBinding
        public Registration(String project, PaymentCaller.Purpose purpose, String workerSubject) {
            this(project,purpose,workerSubject,Set.of("payments:read","payment-events:read"));
        }
    }

    Registration resolve(String issuer, String client);
}
