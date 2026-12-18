package dev.jjs.payment;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.simple.JdbcClient;

import static dev.jjs.payment.Payment.Status.*;
import static org.assertj.core.api.Assertions.assertThat;

class PaymentLateResponseTest {
    @Test
    void delayedSuccessfulApprovalCannotOverwriteRecoveredAndCanceledPayment() throws Exception {
        try (var postgres = Demo.database();
             var context = SpringApplication.run(PaymentApplication.class,
                     "--spring.main.web-application-type=none", "--spring.profiles.active=mock",
                     "--spring.datasource.url=" + Demo.url(postgres), "--spring.datasource.username=postgres",
                     "--spring.datasource.password=", "--payments.stale-after=90s",
                     "--payments.mock.lose-cancel-response=false")) {
            var service = context.getBean(PaymentService.class);
            var order = service.create(UUID.randomUUID());
            var db = JdbcClient.create(postgres.getPostgresDatabase());
            // Deliver the original DONE only after another request has reconciled and canceled it.
            var delayed = new MockPaymentGateway(db, false, false) {
                @Override
                public Result confirm(Approval approval) {
                    var original = super.confirm(approval);
                    assertThat(original.status()).isEqualTo("DONE");
                    assertThat(service.reconcile(order.id(), UUID.randomUUID()).status()).isEqualTo(PAID);
                    assertThat(service.cancel(order.id(), "test", UUID.randomUUID()).status()).isEqualTo(CANCELED);
                    return original;
                }
            };
            var earlier = Clock.offset(Clock.systemUTC(), Duration.ofMinutes(-2));
            var caller = new PaymentService(context.getBean(PaymentStore.class), delayed, earlier, Duration.ofSeconds(90));
            var key = UUID.randomUUID().toString();
            var reply = caller.confirm(order.orderId(), key, order.amount(), UUID.randomUUID());
            assertThat(reply.status()).isEqualTo(CANCELED);
            assertThat(reply.paymentKey()).isEqualTo(key);
            assertThat(service.detail(order.id()).events()).extracting(Payment.Event::nextStatus)
                    .containsExactly(READY, CONFIRMING, PAID, CANCELING, CANCELED);
            assertThat(db.sql("SELECT operation FROM mock_pg.requests ORDER BY id").query(String.class).list())
                    .containsExactly("CONFIRM", "LOOKUP", "CANCEL");
        }
    }
}
