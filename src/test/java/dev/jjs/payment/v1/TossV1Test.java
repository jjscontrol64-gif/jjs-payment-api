package dev.jjs.payment.v1;

import dev.jjs.payment.FakeToss;
import dev.jjs.payment.PaymentGateway;
import dev.jjs.payment.security.PaymentCaller;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.*;

/**
 * The v1 flow with the real Toss client and a local HTTP double of Toss. Names follow the failure list in
 * jjs-platform-docs/architecture/toss-v1-connection.md.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TossV1Test {
    private static final String KEY = "synthetic-toss-key";
    private V1Lab lab;
    private JdbcClient db;
    private V1Creation creation;
    private ApprovalStore approvals;
    private CancellationStore cancellations;
    private FakeToss toss;
    private V1Approval api;
    private LookupRecovery recovery;

    @BeforeAll
    void setup() throws Exception {
        lab = new V1Lab();
        db = lab.db;
        lab.env.setActiveProfiles("toss-test");
        lab.env.setProperty("payments.v1.approval.enabled","true");
        var config = new V1Database();
        creation = new V1Creation(config.creationStore(lab.env,lab.reads),lab.orders);
        approvals = config.approvalStore(lab.env,lab.reads);
        cancellations = config.cancellationStore(lab.env,lab.reads);
    }

    @AfterAll
    void close() throws Exception { if (lab!=null) lab.close(); }

    @BeforeEach
    void start() throws Exception {
        lab.reset();
        provider("TOSS");
        toss = new FakeToss();
        connect(toss.gateway());
    }

    @AfterEach
    void stop() { toss.close(); }

    private void connect(PaymentGateway gateway) {
        api = new V1Approval(approvals,lab.orders,gateway,Duration.ofMinutes(10),Duration.ofSeconds(90));
        recovery = new V1Database.RecoveryConfiguration().lookupRecovery(lab.env,lab.reads,gateway);
    }

    private void provider(String name) {
        db.sql("ALTER TABLE payment_v1.merchant_accounts DISABLE TRIGGER USER").update();
        db.sql("UPDATE payment_v1.merchant_accounts SET provider=?").param(name).update();
        db.sql("ALTER TABLE payment_v1.merchant_accounts ENABLE TRIGGER USER").update();
    }

    private static PaymentCaller game() {
        var c = V1AccessTest.GAME;
        return new PaymentCaller(c.project(),c.issuer(),c.client(),c.subject(),c.purpose(),Instant.now().minusSeconds(10));
    }

    private static MockHttpServletRequest request(String body, String key) {
        var request = new MockHttpServletRequest("POST","/v1/payments");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        request.setContentType("application/json");
        request.addHeader("Idempotency-Key",key);
        return request;
    }

    private static String key() { return UUID.randomUUID().toString(); }

    private UUID order() {
        var body = """
                {"externalOrderId":"ORDER-001","memberRef":"member-GAME","reservationVersion":1,"amount":10000,"currency":"KRW"}
                """;
        return ((V1Store.Snapshot)creation.create(game(),request(body,key()),UUID.randomUUID()).getBody()).paymentId();
    }

    private ResponseEntity<?> issue(UUID id) {
        return api.attempt(game(),id.toString(),new MockHttpServletRequest(),UUID.randomUUID());
    }

    private String body(UUID id) { return body((ApprovalStore.Attempt)issue(id).getBody(),10000); }

    private static String body(ApprovalStore.Attempt a, long amount) {
        return "{\"attemptId\":\"%s\",\"pgOrderId\":\"%s\",\"paymentKey\":\"%s\",\"amount\":%d}"
                .formatted(a.attemptId(),a.pgOrderId(),KEY,amount);
    }

    private ResponseEntity<?> confirm(UUID id, String body, String key) {
        return api.confirm(game(),id.toString(),request(body,key),UUID.randomUUID());
    }

    private ResponseEntity<?> cancel(UUID id, PaymentGateway gateway) {
        return new V1Cancellation(cancellations,lab.orders,gateway,Duration.ofMinutes(5))
                .cancel(game(),id.toString(),request("{\"cancelReason\":\"synthetic reason\"}",key()),UUID.randomUUID());
    }

    private static String code(ResponseEntity<?> response) {
        return response.getStatusCode().value()+" "+((V1Reads.Error)response.getBody()).code();
    }

    /** Status, last result code and number of result events. */
    private String state(UUID id) {
        return db.sql("""
                SELECT concat_ws(' ',p.status,(SELECT result_code FROM payment_v1.payment_history h
                    WHERE h.payment_id=p.payment_id ORDER BY version DESC LIMIT 1),
                    (SELECT count(*) FROM payment_v1.result_outbox o WHERE o.payment_id=p.payment_id))
                FROM payment_v1.payments p WHERE payment_id=?
                """).param(id).query(String.class).single();
    }

    /** Runs the automatic lookup as if its time had come. */
    private void lookUp() {
        db.sql("ALTER TABLE payment_v1.commands DISABLE TRIGGER USER").update();
        db.sql("UPDATE payment_v1.commands SET started_at=started_at-interval '91 seconds' WHERE finished_at IS NULL").update();
        db.sql("ALTER TABLE payment_v1.commands ENABLE TRIGGER USER").update();
        db.sql("UPDATE payment_v1.lookups SET due_at=now()").update();
        recovery.poll();
    }

    private UUID paid() {
        UUID id = order();
        assertThat(confirm(id,body(id),key()).getStatusCode().value()).isEqualTo(200);
        return id;
    }

    @Test
    void t01_approvesOnceWithThePublicKeyOfTheMerchant() {
        UUID id = order();
        var attempt = (ApprovalStore.Attempt)issue(id).getBody();
        assertThat(attempt.publicClientKey()).isEqualTo(FakeToss.CLIENT_KEY);
        assertThat(attempt.toString()).doesNotContain("gsk");
        assertThat(attempt.pgOrderId()).matches("[A-Za-z0-9_=-]{6,64}");
        assertThat(confirm(id,body(attempt,10000),key()).getStatusCode().value()).isEqualTo(200);
        assertThat(state(id)).isEqualTo("PAID APPROVED 1");
        assertThat(toss.calls).containsExactly("POST confirm");
    }

    @Test
    void t02_aLostApprovalIsLookedUpAndNeverSentAgain() {
        UUID id = order();
        String body = body(id), key = key();
        toss.loseReply = true;
        assertThat(confirm(id,body,key).getStatusCode().value()).isEqualTo(202);
        assertThat(state(id)).isEqualTo("UNKNOWN RESPONSE_LOST 0");
        assertThat(confirm(id,body,key).getStatusCode().value()).isEqualTo(202);
        assertThat(code(issue(id))).isEqualTo("409 STATE_CONFLICT");
        assertThat(code(confirm(id,body,key()))).isEqualTo("409 STATE_CONFLICT");
        assertThat(toss.calls).containsExactly("POST confirm");
        lookUp();
        assertThat(state(id)).isEqualTo("PAID APPROVED 1");
        assertThat(toss.calls).containsExactly("POST confirm","GET");
    }

    @Test
    void t03_sixSimultaneousRequestsApproveOnce() throws Exception {
        UUID id = order();
        String body = body(id), key = key();
        var pool = Executors.newFixedThreadPool(6);
        try {
            Callable<Integer> call = () -> confirm(id,body,key).getStatusCode().value();
            for (var reply : pool.invokeAll(IntStream.range(0,6).mapToObj(i -> call).toList()))
                assertThat(reply.get()).isIn(200,202);
        } finally {
            pool.shutdownNow();
        }
        assertThat(toss.calls).containsExactly("POST confirm");
        assertThat(state(id)).isEqualTo("PAID APPROVED 1");
    }

    @Test
    void t04_t06_aChangedAmountOrAnExpiredAttemptNeverReachesToss() {
        UUID id = order();
        var attempt = (ApprovalStore.Attempt)issue(id).getBody();
        assertThat(code(confirm(id,body(attempt,1),key()))).isEqualTo("400 AMOUNT_MISMATCH");
        assertThat(code(confirm(id,body(attempt,10000).replace(attempt.pgOrderId(),"PG-other"),key())))
                .isEqualTo("409 ATTEMPT_CONFLICT");
        db.sql("ALTER TABLE payment_v1.attempts DISABLE TRIGGER USER").update();
        db.sql("UPDATE payment_v1.attempts SET issued_at=issued_at-interval '11 minutes',expires_at=expires_at-interval '11 minutes'").update();
        db.sql("ALTER TABLE payment_v1.attempts ENABLE TRIGGER USER").update();
        assertThat(code(confirm(id,body(attempt,10000),key()))).isEqualTo("409 ATTEMPT_CONFLICT");
        assertThat(state(id)).isEqualTo("READY CREATED 0");
        assertThat(toss.calls).isEmpty();
        assertThat(confirm(id,body(id),key()).getStatusCode().value()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings={"totalAmount=1;balanceAmount=1","orderId=\"other\"","paymentKey=\"other\"","currency=\"USD\""})
    void t05_aReplyAboutAnotherPaymentSettlesNothing(String change) {
        UUID id = order();
        String body = body(id);
        toss.tamper = change;
        assertThat(confirm(id,body,key()).getStatusCode().value()).isEqualTo(202);
        assertThat(state(id)).isEqualTo("UNKNOWN PG_MISMATCH 0");
        lookUp();
        assertThat(state(id)).isEqualTo("UNKNOWN PG_MISMATCH 0");
        assertThat(toss.count("POST confirm")).isOne();
    }

    @Test
    void t09_aDeclineIsFinalOnlyAfterTheLookupSaysAborted() {
        UUID id = order();
        String body = body(id);
        toss.refuse = "403 REJECT_CARD_PAYMENT";
        assertThat(confirm(id,body,key()).getStatusCode().value()).isEqualTo(202);
        assertThat(state(id)).isEqualTo("UNKNOWN PG_REJECTED 0");
        String order = db.sql("SELECT pg_order_id FROM payment_v1.payments").query(String.class).single();
        toss.status(KEY,order,10000,"ABORTED");
        lookUp();
        assertThat(state(id)).isEqualTo("FAILED ABORTED 1");
        assertThat(toss.count("POST confirm")).isOne();
    }

    @Test
    void t10_aClaimLeftByACrashIsLookedUp() {
        UUID id = order();
        var body = body(id);
        // The process ends right after the claim: Toss approved, but nobody stored a result.
        connect(new Crash(toss.gateway()));
        assertThatThrownBy(() -> confirm(id,body,key())).isInstanceOf(Crash.Ended.class);
        assertThat(state(id)).isEqualTo("CONFIRMING CLAIMED 0");
        connect(toss.gateway());
        lookUp();
        assertThat(state(id)).isEqualTo("PAID APPROVED 1");
        assertThat(toss.calls).containsExactly("POST confirm","GET");
    }

    @ParameterizedTest
    @CsvSource({"500 UNKNOWN","429 TOO_MANY","404 NOT_FOUND_PAYMENT"})
    void t12_t13_anUnansweredLookupKeepsThePaymentOpen(String error) {
        UUID id = order();
        String body = body(id);
        toss.loseReply = true;
        confirm(id,body,key());
        toss.lookupError = error;
        for (int round=0; round<3; round++) lookUp();
        assertThat(state(id)).startsWith("UNKNOWN ").endsWith(" 0");
        assertThat(code(issue(id))).isEqualTo("409 STATE_CONFLICT");
        assertThat(toss.count("POST confirm")).isOne();
        toss.lookupError = null;
        lookUp();
        assertThat(state(id)).isEqualTo("PAID APPROVED 1");
    }

    @Test
    void t14_cancelsInFullOnce() {
        UUID id = paid();
        assertThat(cancel(id,toss.gateway()).getStatusCode().value()).isEqualTo(200);
        assertThat(state(id)).isEqualTo("CANCELED CANCELED 2");
        assertThat(toss.calls).containsExactly("POST confirm","POST cancel");
    }

    @Test
    void t15_aLostCancellationIsFoundByItsOwnMark() {
        UUID id = paid();
        toss.loseReply = true;
        assertThat(cancel(id,toss.gateway()).getStatusCode().value()).isEqualTo(202);
        lookUp();
        assertThat(state(id)).isEqualTo("CANCELED CANCELED 2");
        assertThat(toss.count("POST cancel")).isOne();
    }

    @Test
    void t16_aCancellationTossNeverSawStaysOpenAndIsNotSentAgain() {
        UUID id = paid();
        toss.refuse = "500 UNKNOWN";
        assertThat(cancel(id,toss.gateway()).getStatusCode().value()).isEqualTo(202);
        for (int round=0; round<3; round++) lookUp();
        assertThat(state(id)).startsWith("UNKNOWN ").endsWith(" 1");
        assertThat(toss.count("POST cancel")).isOne();
    }

    @Test
    void t19_aWrongKeyNeverCountsAsARefusal() {
        connect(toss.gateway("test_gsk_other"));
        UUID id = order();
        assertThat(confirm(id,body(id),key()).getStatusCode().value()).isEqualTo(202);
        lookUp();
        assertThat(state(id)).isEqualTo("UNKNOWN PG_AUTH 0");
    }

    @Test
    void t20_aMockPaymentIsNeverSentToToss() {
        UUID id = order();
        String body = body(id);
        toss.loseReply = true;
        confirm(id,body,key());
        lookupScheduled(id);
        int before = toss.calls.size();
        provider("MOCK");
        // Even a lookup that was scheduled while the other PG was connected stays untouched.
        lookUp();
        assertThat(code(api.reconcile(game(),id.toString(),new MockHttpServletRequest(),UUID.randomUUID())))
                .isEqualTo("503 UNAVAILABLE");
        lab.reset();
        assertThat(code(issue(order()))).isEqualTo("503 UNAVAILABLE");
        assertThat(toss.calls).hasSize(before);
    }

    private void lookupScheduled(UUID id) {
        toss.lookupError = "500 UNKNOWN";
        lookUp();
        toss.lookupError = null;
        assertThat(lab.count("lookups")).isOne();
    }

    @Test
    void t21_onlyOneKnownProfileAndNoExcludedFeature() {
        var env = lab.env;
        try {
            for (String[] profiles : new String[][]{{"mock","toss-test"},{"toss-test","mock"},{"toss"},{"prod"}}) {
                env.setActiveProfiles(profiles);
                assertThatIllegalStateException().isThrownBy(() -> new V1Database().v1Store(env));
            }
            env.setActiveProfiles("toss-test");
            for (String feature : List.of("payments.v1.closure.enabled","payments.v1.recovery.resend-cancellations")) {
                env.setProperty(feature,"true");
                assertThatIllegalStateException().isThrownBy(() -> new V1Database().v1Store(env)).withMessageContaining("Toss");
                env.setProperty(feature,"false");
            }
            assertThat(new V1Database().v1Store(env)).isNotNull();
        } finally {
            env.setActiveProfiles("toss-test");
        }
    }

    /** Lets Toss decide, then ends the request the way a killed process would. */
    private record Crash(PaymentGateway real) implements PaymentGateway {
        static final class Ended extends Error {}
        @Override public String provider() { return real.provider(); }
        @Override public String browserKey() { return real.browserKey(); }
        @Override public Result confirm(Approval approval) {
            real.confirm(approval);
            throw new Ended();
        }
        @Override public Result cancel(Cancellation cancellation) { throw new AssertionError("no cancellation"); }
        @Override public Result lookup(String paymentKey, UUID operationId) { throw new AssertionError("no lookup"); }
    }
}
