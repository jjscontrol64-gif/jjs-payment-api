package dev.jjs.payment;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.SpringApplication;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.*;

class TossPaymentGatewayTest {
    private final String secret = "test_gsk_" + UUID.randomUUID();
    private final UUID operation = UUID.randomUUID();
    private final JsonMapper json = JsonMapper.builder().build();
    private final LinkedBlockingQueue<Call> calls = new LinkedBlockingQueue<>();
    private HttpServer server;
    private TossPaymentGateway gateway;
    private volatile int status = 200;
    private final CountDownLatch releaseBody = new CountDownLatch(1);
    private volatile boolean stall;
    private volatile String response = payment("DONE", 10000, "null");

    record Call(String method, String path, String idempotency, boolean authenticated, String body) {}

    private static String payment(String status, long balance, String cancels) {
        return """
                {"orderId":"ORDER_12345","paymentKey":"key/+?","currency":"KRW","totalAmount":10000,
                 "balanceAmount":%d,"status":"%s","cancels":%s,"method":"카드","card":{"installmentPlanMonths":0}}
                """.formatted(balance, status, cancels);
    }

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                var headers = exchange.getRequestHeaders();
                var auth = "Basic " + Base64.getEncoder().encodeToString((secret + ":").getBytes(StandardCharsets.UTF_8));
                calls.add(new Call(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                        headers.getFirst("Idempotency-Key"), auth.equals(headers.getFirst("Authorization")),
                        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                if (status == 0) return;
                if (status == 307) exchange.getResponseHeaders().add("Location", "/redirect");
                byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, bytes.length);
                if (stall) {
                    try {
                        releaseBody.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        gateway = new TossPaymentGateway(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                secret, Duration.ofSeconds(3));
    }

    @AfterEach
    void stop() { server.stop(0); }

    private PaymentGateway.Result confirm() {
        return gateway.confirm(new PaymentGateway.Approval(operation, "ORDER_12345", "key/+?", 10000));
    }

    @Test
    void sendsAuthenticatedSinglePostsAndCorrelatesLookupToCancellation() {
        assertThat(confirm().status()).isEqualTo("DONE");
        var approval = calls.remove();
        assertThat(approval.method()).isEqualTo("POST");
        assertThat(approval.path()).isEqualTo("/v1/payments/confirm");
        assertThat(approval.authenticated()).isTrue();
        assertThat(approval.idempotency()).isEqualTo(operation.toString());
        assertThat(json.readTree(approval.body())).isEqualTo(json.readTree("""
                {"orderId":"ORDER_12345","paymentKey":"key/+?","amount":10000}
                """));

        var cancel = UUID.randomUUID();
        var reason = "[" + cancel + "] 변경";
        response = payment("CANCELED", 0, """
                [{"cancelStatus":"DONE","cancelAmount":10000,"cancelReason":"%s","cancelRequestId":null}]
                """.formatted(reason));
        var result = gateway.cancel(new PaymentGateway.Cancellation(cancel, "key/+?", "변경"));
        var sent = calls.remove();
        assertThat(sent.path()).isEqualTo("/v1/payments/key%2F%2B%3F/cancel");
        assertThat(sent.method()).isEqualTo("POST");
        assertThat(sent.authenticated()).isTrue();
        assertThat(sent.idempotency()).isEqualTo(cancel.toString());
        assertThat(json.readTree(sent.body())).isEqualTo(json.readTree("{\"cancelReason\":\"" + reason + "\"}"));
        assertThat(result.cancelAmount()).isEqualTo(10000);
        assertThat(result.cancelStatus()).isEqualTo("DONE");
        assertThat(result.balanceAmount()).isZero();
        assertThat(gateway.lookup("key/+?", cancel)).isEqualTo(result);
        assertThat(calls.remove()).isEqualTo(new Call("GET", "/v1/payments/key%2F%2B%3F", null, true, ""));
        assertThat(gateway.lookup("key/+?", UUID.randomUUID()).cancelStatus()).isNull();
    }

    @Test
    void refusesMissingLiveOrWrongProductKeys() {
        for (String key : new String[]{"", "live_gsk_invalid", "test_sk_invalid", "test_gsk_"}) {
            assertThatThrownBy(() -> CheckoutConfiguration.requireTestKeys("test_gck_example", key))
                    .isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> CheckoutConfiguration.requireTestKeys("live_gck_invalid", secret))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void noPostRetryAfterDisconnectOrRedirect() {
        status = 0;
        assertThatThrownBy(this::confirm).isInstanceOf(PaymentGateway.Uncertain.class);
        assertThat(calls).hasSize(1);
        status = 307;
        assertThatThrownBy(this::confirm).isInstanceOf(PaymentGateway.Uncertain.class);
        assertThat(calls).hasSize(2);
    }

    @Test
    void errorsNeverManufactureApprovalOrExposeProviderBody() {
        for (var entry : new String[][] {
                {"404","NOT_FOUND_PAYMENT","NOT_FOUND"}, {"403","REJECT_CARD_PAYMENT","PG_REJECTED"},
                {"401","UNAUTHORIZED_KEY","PG_AUTH"}, {"409","IDEMPOTENT_REQUEST_PROCESSING","PG_PENDING"},
                {"400","ALREADY_CANCELED_PAYMENT","PG_CONFLICT"}, {"500","UNKNOWN","UNAVAILABLE"},
                {"200","BAD","PG_INVALID_RESPONSE"}}) {
            status = Integer.parseInt(entry[0]);
            response = "{\"code\":\"" + entry[1] + "\",\"message\":\"private message\"}";
            assertThatThrownBy(this::confirm).isInstanceOf(PaymentGateway.Uncertain.class).hasMessage(entry[2]);
        }
        assertThat(calls).hasSize(7);
    }

    @Test
    void httpRateLimitWithoutJsonIsClassifiedBeforeParsing() {
        status = 429;
        response = "";
        assertThatThrownBy(() -> gateway.lookup("key", operation))
                .isInstanceOf(PaymentGateway.Uncertain.class).hasMessage("PG_RATE_LIMITED");
        assertThat(calls).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({"404, NOT_FOUND, NOT_FOUND", "403, INCORRECT_BASIC_AUTH_FORMAT, PG_AUTH",
            "403, FORBIDDEN_CONSECUTIVE_REQUEST, PG_RATE_LIMITED", "400, PROVIDER_ERROR, UNAVAILABLE",
            "403, NOT_CANCELABLE_PAYMENT, PG_CONFLICT", "400, REFUND_REJECTED, PG_REJECTED",
            "400, NOT_MATCHES_REFUNDABLE_AMOUNT, PG_CONFLICT"})
    void cancelAndLookupErrorsStayUncertain(int http, String code, String expected) {
        status = http;
        response = "{\"code\":\"" + code + "\",\"message\":\"private message\"}";
        assertThatThrownBy(() -> {
            if (http == 404) gateway.lookup("key", operation);
            else gateway.cancel(new PaymentGateway.Cancellation(operation, "key", "test"));
        }).isInstanceOf(PaymentGateway.Uncertain.class).hasMessage(expected);
        assertThat(calls).hasSize(1);
    }

    @Test
    void timeoutAfterHeadersDoesNotRepeatPost() {
        gateway = new TossPaymentGateway(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                secret, Duration.ofSeconds(1));
        stall = true;
        try {
            assertThatThrownBy(this::confirm).isInstanceOf(PaymentGateway.Uncertain.class).hasMessage("PG_TIMEOUT");
            assertThat(calls).hasSize(1);
        } finally {
            releaseBody.countDown();
        }
    }

    @Test
    void realStoreRecoversBothLostHttpResponsesUsingOnlyLookups() throws Exception {
        try (var pg = Demo.database();
             var ctx = SpringApplication.run(PaymentApplication.class,
                     "--spring.main.web-application-type=none", "--spring.profiles.active=mock",
                     "--spring.datasource.url=" + Demo.url(pg), "--spring.datasource.username=postgres",
                     "--spring.datasource.password=")) {
            var service = new PaymentService(ctx.getBean(PaymentStore.class), gateway,
                    Clock.systemUTC(), Duration.ofSeconds(90));
            var order = service.create(UUID.randomUUID());
            var id = order.id();
            status = 0;
            var confirming = service.confirm(order.orderId(), "key/+?", 10000, UUID.randomUUID());
            assertThat(confirming.status()).isEqualTo(Payment.Status.UNKNOWN);
            assertThat(calls.remove().idempotency()).isEqualTo(confirming.operationId().toString());
            status = 200;
            response = response.replace("ORDER_12345", order.orderId());
            assertThat(service.reconcile(id, UUID.randomUUID()).status()).isEqualTo(Payment.Status.PAID);
            assertThatThrownBy(() -> service.cancel(id, "x".repeat(162), UUID.randomUUID()))
                    .isInstanceOf(PaymentError.class);
            status = 0;
            var lost = service.cancel(id, "test", UUID.randomUUID());
            assertThat(lost.status()).isEqualTo(Payment.Status.UNKNOWN);
            status = 200;
            assertThat(service.reconcile(id, UUID.randomUUID()).status()).isEqualTo(Payment.Status.UNKNOWN);
            service.cancel(id, "again", UUID.randomUUID());
            response = payment("CANCELED", 0, """
                    [{"cancelStatus":"DONE","cancelAmount":10000,"cancelReason":"[%s] test"}]
                    """.formatted(lost.operationId())).replace("ORDER_12345", order.orderId());
            assertThat(service.reconcile(id, UUID.randomUUID()).status()).isEqualTo(Payment.Status.CANCELED);
            assertThat(calls).extracting(Call::method).containsExactly("GET", "POST", "GET", "GET");
            assertThat(service.detail(id).events()).extracting(Payment.Event::resultCode)
                    .containsExactly("CREATED", "CLAIMED", "RESPONSE_LOST", "APPROVED",
                            "CLAIMED", "RESPONSE_LOST", "CANCEL_PENDING", "CANCELED");
        }
    }

    @Test
    void conflictingMethodCannotBeApprovedFromCardDetailsAlone() {
        response = response.replace("카드", "간편결제");
        assertThatThrownBy(this::confirm).isInstanceOf(PaymentGateway.Uncertain.class)
                .hasMessage("PG_INVALID_RESPONSE");
        assertThat(calls).hasSize(1);
    }

    @Test
    void invalidSuccessIsNeverAccepted() {
        var valid = response;
        for (String body : new String[]{"", "{", valid.replace("10000", "10000.9"),
                valid.replace("\"balanceAmount\":10000", "\"balanceAmount\":10"),
                valid.replace("\"installmentPlanMonths\":0", "\"installmentPlanMonths\":3")}) {
            response = body;
            assertThatThrownBy(this::confirm).isInstanceOf(PaymentGateway.Uncertain.class);
        }
    }
}
