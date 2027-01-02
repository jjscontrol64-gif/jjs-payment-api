package dev.jjs.payment;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.SpringApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

// The HTTPS sample test sends Toss calls to its own local double. This entry point is not part of the
// application's bootJar, where the Toss address is fixed and no setting can change it.
public class FakeTossApplication {
    public static void main(String[] args) {
        SpringApplication.run(new Class<?>[]{PaymentApplication.class, FakeTossApplication.class}, args);
    }

    @Bean
    @Primary
    PaymentGateway fakeTossGateway(CheckoutConfiguration.TossKeys keys) {
        var origin = URI.create(System.getProperty("fake.toss"));
        if (!"127.0.0.1".equals(origin.getHost())) throw new IllegalStateException("Local double only");
        return new TossPaymentGateway(origin, keys.clientKey(), keys.secretKey(), Duration.ofSeconds(60));
    }
}
