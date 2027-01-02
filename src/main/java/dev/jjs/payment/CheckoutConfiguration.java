package dev.jjs.payment;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(CheckoutConfiguration.TossKeys.class)
class CheckoutConfiguration {
    @ConfigurationProperties("payments.toss")
    record TossKeys(String clientKey, String secretKey) {
        @Override public String toString() { return "TossKeys[redacted]"; }
    }

    // Check the profile and all schema selectors before any Flyway migration runs.
    @Bean
    static BeanFactoryPostProcessor paymentIsolation(Environment env) {
        return factory -> {
            boolean toss = env.matchesProfiles("toss-test");
            String schema = toss ? "payment_toss_test" : "payment_mock";
            String schemas = toss ? schema : schema + ",mock_pg";
            String locations = "classpath:db/migration" + (toss ? "" : ",classpath:db/mock");
            if (toss == env.matchesProfiles("mock")
                    || !schema.equals(env.getProperty("spring.datasource.hikari.schema"))
                    || !schema.equals(env.getProperty("spring.flyway.default-schema"))
                    || !schemas.equals(env.getProperty("spring.flyway.schemas"))
                    || !locations.equals(env.getProperty("spring.flyway.locations"))) {
                throw new IllegalStateException("Select one payment profile with its dedicated schemas");
            }
            if (!env.getProperty("spring.flyway.enabled", Boolean.class, true)
                    || env.containsProperty("spring.flyway.url") || env.containsProperty("spring.flyway.user")
                    || env.containsProperty("spring.flyway.password")) {
                throw new IllegalStateException("Flyway must use the application data source");
            }
        };
    }

    static void requireTestKeys(String client, String secret) {
        if (client == null || !client.matches("test_gck_[a-zA-Z0-9_-]+")
                || secret == null || !secret.matches("test_gsk_[a-zA-Z0-9_-]+")) {
            throw new IllegalStateException("Matching Toss test payment window keys required");
        }
    }

    @Bean
    @Profile("toss-test & !mock")
    TossPaymentGateway tossGateway(TossKeys keys) {
        return new TossPaymentGateway(URI.create("https://api.tosspayments.com"),
                keys.clientKey(), keys.secretKey(), Duration.ofSeconds(60));
    }

    // The database name is the one verified against the live connection before migration.
    record Checkout(String mode, String clientKey, int reasonLimit, String database, Instant startedAt) {}

    @Bean
    Checkout checkout(Environment env, PaymentGateway gateway, TossKeys keys,
            PaymentDatabaseConfiguration.Target target) {
        boolean toss = env.matchesProfiles("toss-test");
        return new Checkout(toss ? "toss-test" : "mock", toss ? keys.clientKey() : null,
                gateway.reasonLimit(), target.database(), Instant.now());
    }
}
