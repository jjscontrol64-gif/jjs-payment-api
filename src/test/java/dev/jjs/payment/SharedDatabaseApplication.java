package dev.jjs.payment;

import org.springframework.boot.SpringApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

// Only the schema-isolation regression deliberately co-locates the two profiles.
// This entry point and target are not part of the application's bootJar.
public class SharedDatabaseApplication {
    public static void main(String[] args) {
        SpringApplication.run(new Class<?>[]{PaymentApplication.class, SharedDatabaseApplication.class}, args);
    }

    @Bean
    @Primary
    PaymentDatabaseConfiguration.Target sharedTestTarget() {
        return new PaymentDatabaseConfiguration.Target("postgres", "postgres");
    }
}
