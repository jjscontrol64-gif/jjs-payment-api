package dev.jjs.payment.security;

import org.springframework.boot.context.properties.bind.ConstructorBinding;

/** A missing registration never grants a fallback identity. */
public interface PaymentRegistry {
    record Registration(String project, PaymentCaller.Purpose purpose, String workerSubject,
                        boolean readable, boolean creatable) {
        // Static settings bind through this constructor, so they can grant reads but never payment creation.
        @ConstructorBinding
        public Registration(String project, PaymentCaller.Purpose purpose, String workerSubject) {
            this(project,purpose,workerSubject,true,false);
        }
    }

    Registration resolve(String issuer, String client);
}
