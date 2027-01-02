package dev.jjs.payment.v1;

import dev.jjs.payment.PaymentGateway;
import dev.jjs.payment.PaymentGateway.Issue;
import dev.jjs.payment.PaymentGateway.Uncertain;
import dev.jjs.payment.security.PaymentCaller;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.stream.IntStream;
import org.junit.jupiter.api.*;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static dev.jjs.payment.security.PaymentCaller.Purpose.CUSTOMER;
import static org.assertj.core.api.Assertions.*;

/** Full cancellations on a real PostgreSQL. The project check and the PG are counted doubles. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class V1CancellationTest {
    private static final class Pg implements PaymentGateway {
        @Override public String provider() { return "MOCK"; }
        @Override public String browserKey() { return "mock-only"; }
        final List<Cancellation> cancels = Collections.synchronizedList(new ArrayList<>());
        final List<UUID> lookups = Collections.synchronizedList(new ArrayList<>());
        volatile Approval approval;
        volatile Function<Cancellation,Result> onCancel;
        volatile Function<UUID,Result> onLookup;

        Result answer(String status, long balance, String cancelStatus, Long cancelAmount) {
            return new Result(approval.orderId(),approval.paymentKey(),approval.amount(),"KRW",status,balance,
                    cancelStatus,cancelAmount);
        }
        Result canceled() { return answer("CANCELED",0,"DONE",approval.amount()); }
        Result refused() { return answer("DONE",approval.amount(),"REJECTED",approval.amount()); }
        Result intact() { return answer("DONE",approval.amount(),null,null); }

        @Override public Result confirm(Approval request) {
            approval = request;
            return intact();
        }
        @Override public Result cancel(Cancellation request) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(request.paymentKey()).isEqualTo(approval.paymentKey());
            cancels.add(request);
            return onCancel.apply(request);
        }
        @Override public Result lookup(String paymentKey, UUID operationId) {
            lookups.add(operationId);
            return onLookup.apply(operationId);
        }
    }

    private V1Lab lab;
    private JdbcClient db;
    private V1Creation creation;
    private ApprovalStore approvals;
    private V1Approval approval;
    private CancellationStore store;
    private V1Cancellation api;
    private Pg pg;

    @BeforeAll
    void setup() throws Exception {
        lab = new V1Lab();
        db = lab.db;
        var config = new V1Database();
        creation = new V1Creation(config.creationStore(lab.env,lab.reads),lab.orders);
        approvals = config.approvalStore(lab.env,lab.reads);
        assertThatIllegalStateException().isThrownBy(() -> config.cancellationStore(lab.env,lab.reads));
        lab.env.setProperty("payments.v1.approval.enabled","true");
        store = config.cancellationStore(lab.env,lab.reads);
    }

    @AfterAll
    void close() throws Exception { if (lab!=null) lab.close(); }

    @BeforeEach
    void empty() {
        lab.reset();
        pg = new Pg();
        pg.onCancel = request -> pg.canceled();
        pg.onLookup = id -> { throw new AssertionError("no lookup"); };
        approval = approval(Duration.ofSeconds(90));
        api = new V1Cancellation(store,lab.orders,pg,Duration.ofMinutes(5));
    }

    private V1Approval approval(Duration stale) {
        return new V1Approval(approvals,lab.orders,pg,Duration.ofMinutes(10),stale);
    }

    private static PaymentCaller login(PaymentCaller c, Instant at) {
        return new PaymentCaller(c.project(),c.issuer(),c.client(),c.subject(),c.purpose(),at);
    }

    private static PaymentCaller game() { return login(V1AccessTest.GAME,Instant.now().minusSeconds(10)); }

    private static MockHttpServletRequest request(String body, String... keys) {
        var request = new MockHttpServletRequest("POST","/v1/payments");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        request.setContentType("application/json");
        for (String key : keys) request.addHeader("Idempotency-Key",key);
        return request;
    }

    private UUID ready() {
        var body = """
                {"externalOrderId":"ORDER-001","memberRef":"member-GAME","reservationVersion":1,"amount":10000,"currency":"KRW"}
                """;
        return ((V1Store.Snapshot)creation.create(game(),request(body,key()),UUID.randomUUID()).getBody()).paymentId();
    }

    private UUID paid() {
        UUID id = ready();
        var attempt = (ApprovalStore.Attempt)approval.attempt(game(),id.toString(),new MockHttpServletRequest(),
                UUID.randomUUID()).getBody();
        var body = "{\"attemptId\":\"%s\",\"pgOrderId\":\"%s\",\"paymentKey\":\"synthetic-key\",\"amount\":10000}"
                .formatted(attempt.attemptId(),attempt.pgOrderId());
        assertThat(approval.confirm(game(),id.toString(),request(body,key()),UUID.randomUUID()).getStatusCode().value())
                .isEqualTo(200);
        lab.checks.clear();
        return id;
    }

    private static String key() { return UUID.randomUUID().toString(); }

    private ResponseEntity<?> cancel(PaymentCaller caller, UUID id, String intent) {
        return cancel(caller,id,"{\"cancelReason\":\"synthetic reason\"}",intent);
    }

    private ResponseEntity<?> cancel(PaymentCaller caller, UUID id, String body, String... keys) {
        return api.cancel(caller,id.toString(),request(body,keys),UUID.randomUUID());
    }

    private ResponseEntity<?> reconcile(UUID id) {
        return approval.reconcile(game(),id.toString(),new MockHttpServletRequest(),UUID.randomUUID());
    }

    private static void rejected(ResponseEntity<?> response, int status, String code) {
        assertThat(response.getBody()).isInstanceOf(V1Reads.Error.class);
        assertThat(response.getStatusCode().value()+" "+((V1Reads.Error)response.getBody()).code()).isEqualTo(status+" "+code);
    }

    private static void state(ResponseEntity<?> response, int status, String state, String outcome) {
        assertThat(response.getBody()).isInstanceOf(V1Store.Snapshot.class);
        var body = (V1Store.Snapshot)response.getBody();
        assertThat(List.of(response.getStatusCode().value(),body.status(),body.operation(),body.outcome()))
                .containsExactly(status,state,"CANCEL",outcome);
        assertThat(response.getHeaders().containsHeader("Retry-After")).isEqualTo(status==202);
    }

    private List<String> history() {
        return db.sql("SELECT concat_ws(' ',version,next_status,result_code) FROM payment_v1.payment_history ORDER BY version")
                .query(String.class).list();
    }

    private List<String> events() {
        return db.sql("""
                SELECT concat_ws(' ',sequence,o.event_type,cancel_intent) FROM payment_v1.result_outbox o
                JOIN payment_v1.commands USING(command_id) ORDER BY sequence
                """).query(String.class).list();
    }

    // Everything a refused request must leave alone.
    private List<Object> ledger() {
        return List.of(db.sql("SELECT status||version||last_sequence FROM payment_v1.payments").query(String.class).list(),
                lab.count("commands"),history(),events(),pg.cancels.size(),pg.lookups.size());
    }

    private List<ResponseEntity<?>> together(int size, IntFunction<ResponseEntity<?>> call) throws Exception {
        var barrier = new CyclicBarrier(size);
        var pool = Executors.newFixedThreadPool(size);
        try {
            var calls = IntStream.range(0,size).<Callable<ResponseEntity<?>>>mapToObj(i -> () -> {
                barrier.await();
                return call.apply(i);
            }).toList();
            var responses = new ArrayList<ResponseEntity<?>>();
            for (var future : pool.invokeAll(calls)) responses.add(future.get());
            return responses;
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void cancelsOnceAndNamesTheIntentInTheResult() {
        UUID id = paid();
        String intent = key();
        var held = new ArrayList<Integer>();
        pg.onCancel = request -> {
            held.add(db.sql("SELECT count(*) FROM pg_stat_activity WHERE usename='jjs_v1_canceler' AND xact_start IS NOT NULL")
                    .query(Integer.class).single());
            assertThat(history()).endsWith("3 CANCELING CLAIMED");
            return pg.canceled();
        };
        state(cancel(game(),id,intent),200,"CANCELED","CANCELED");
        assertThat(held).containsExactly(0);
        assertThat(lab.checks).hasSize(1);
        assertThat(lab.checks.get(0).path("action").asString()).isEqualTo("CANCEL");
        assertThat(lab.checks.get(0).path("cancelIntentId").asString()).isEqualTo(intent);
        assertThat(history()).endsWith("3 CANCELING CLAIMED","4 CANCELED CANCELED");
        assertThat(events()).containsExactly("1 PAYMENT_APPROVED","2 PAYMENT_CANCELED "+intent);
        assertThat(pg.cancels.get(0).reason()).isEqualTo("synthetic reason");

        // A repeat needs neither a recent login nor the hold, and never reaches the PG.
        var before = ledger();
        state(cancel(V1AccessTest.GAME,id,intent.toUpperCase()),200,"CANCELED","CANCELED");
        assertThat(lab.checks.get(1).path("action").asString()).isEqualTo("REPLAY");
        assertThat(lab.checks.get(1).has("cancelIntentId")).isFalse();
        rejected(cancel(game(),id,"{\"cancelReason\":\"another\"}",intent),409,"IDEMPOTENCY_CONFLICT");
        rejected(cancel(game(),id,key()),409,"STATE_CONFLICT");
        assertThat(ledger()).isEqualTo(before);
        assertThat(db.sql("SELECT count(*) FROM payment_v1.commands c WHERE c::text LIKE '%synthetic%'")
                .query(Integer.class).single()).isZero();
    }

    @Test
    void workerReadsTheIntentButApprovalEventsKeepTheirShape() {
        UUID id = paid();
        String intent = key();
        cancel(game(),id,intent);
        var json = tools.jackson.databind.json.JsonMapper.builder().build();
        var first = json.valueToTree(lab.reads.event(V1AccessTest.JOB,id,1).orElseThrow());
        var second = json.valueToTree(lab.reads.event(V1AccessTest.JOB,id,2).orElseThrow());
        assertThat(first.has("cancelIntentId")).isFalse();
        assertThat(first.size()).isEqualTo(10);
        assertThat(second.path("cancelIntentId").asString()).isEqualTo(intent);
        assertThat(second.path("eventType").asString()).isEqualTo("PAYMENT_CANCELED");
        assertThat(lab.reads.event(V1AccessTest.OTHER,id,2)).isEmpty();
    }

    @Test
    void recentLoginIsRequiredForANewCancellationOnly() {
        UUID id = paid();
        var before = ledger();
        for (Instant at : new Instant[]{null,Instant.now().minusSeconds(302),Instant.now().plusSeconds(60),Instant.EPOCH})
            rejected(cancel(login(V1AccessTest.GAME,at),id,key()),403,"REAUTHENTICATION_REQUIRED");
        assertThat(ledger()).isEqualTo(before);
        state(cancel(login(V1AccessTest.GAME,Instant.now().minusSeconds(290)),id,key()),200,"CANCELED","CANCELED");
    }

    @Test
    void refusalsReachNoPgAndChangeNothing() {
        UUID id = paid();
        var before = ledger();
        rejected(cancel(login(V1AccessTest.SHOP,Instant.now()),id,key()),404,"NOT_FOUND");
        rejected(cancel(new PaymentCaller("GAME",V1AccessTest.ISSUER,"game-web","different-person",CUSTOMER,Instant.now()),
                id,key()),404,"NOT_FOUND");
        rejected(cancel(login(V1AccessTest.JOB,Instant.now()),id,key()),404,"NOT_FOUND");
        rejected(cancel(game(),UUID.randomUUID(),key()),404,"NOT_FOUND");
        assertThat(lab.checks).isEmpty();
        for (String[] item : new String[][]{{"409 STATE_CONFLICT","409","STATE_CONFLICT"},
                {"409 RESERVATION_CONFLICT","409","RESERVATION_CONFLICT"},{"409 AMOUNT_MISMATCH","400","AMOUNT_MISMATCH"},
                {"403 MEMBER_INACTIVE","403","FORBIDDEN"},{"404 NOT_FOUND","404","NOT_FOUND"},
                {"500 INTERNAL_ERROR","503","UNAVAILABLE"}}) {
            lab.rejection = item[0];
            rejected(cancel(game(),id,key()),Integer.parseInt(item[1]),item[2]);
        }
        lab.rejection = null;
        for (String body : List.of("{}","{\"cancelReason\":\" \"}","{\"cancelReason\":1}","{\"cancelReason\":\"a\\nb\"}",
                "{\"cancelReason\":\"x\",\"amount\":1}","{\"cancelReason\":\"x\",\"cancelReason\":\"x\"}",
                "{\"cancelReason\":\""+"a".repeat(162)+"\"}"))
            rejected(cancel(game(),id,body,key()),400,"INVALID_REQUEST");
        rejected(cancel(game(),id,"{\"cancelReason\":\"x\"}"),400,"INVALID_REQUEST");
        rejected(cancel(game(),id,"{\"cancelReason\":\"x\"}",key(),key()),400,"INVALID_REQUEST");
        db.sql("DELETE FROM payment_v1.client_scopes WHERE project_id='GAME' AND scope='payments:cancel'").update();
        try {
            rejected(cancel(game(),id,key()),404,"NOT_FOUND");
        } finally {
            db.sql("INSERT INTO payment_v1.client_scopes SELECT client_id,project_id,issuer,purpose,'payments:cancel' FROM payment_v1.clients WHERE azp='game-web'").update();
        }
        assertThat(ledger()).isEqualTo(before);
        assertThat(pg.cancels).isEmpty();
    }

    @Test
    void onlyAPaidPaymentCanBeCanceled() {
        UUID id = ready();
        lab.checks.clear();
        rejected(cancel(game(),id,key()),409,"STATE_CONFLICT");
        assertThat(lab.checks.get(0).path("action").asString()).isEqualTo("REPLAY");
        assertThat(pg.cancels).isEmpty();
    }

    @Test
    void accessRevokedDuringTheProjectCheckStopsTheClaim() {
        UUID id = paid();
        var before = ledger();
        lab.duringCheck = () -> db.sql("UPDATE payment_v1.projects SET enabled=false WHERE project_id='GAME'").update();
        try {
            rejected(cancel(game(),id,key()),404,"NOT_FOUND");
        } finally {
            db.sql("UPDATE payment_v1.projects SET enabled=true").update();
        }
        assertThat(ledger()).isEqualTo(before);
    }

    @Test
    void sameIntentTogetherReachesThePgOnce() throws Exception {
        UUID id = paid();
        String intent = key();
        for (var response : together(8,i -> cancel(game(),id,intent)))
            assertThat(response.getStatusCode().value()).isIn(200,202);
        assertThat(pg.cancels).hasSize(1);
        assertThat(events()).containsExactly("1 PAYMENT_APPROVED","2 PAYMENT_CANCELED "+intent);
    }

    @Test
    void differentIntentsTogetherHaveOneWinner() throws Exception {
        UUID id = paid();
        var statuses = together(8,i -> cancel(game(),id,key())).stream().map(r -> r.getStatusCode().value()).sorted().toList();
        assertThat(statuses).containsExactly(200,409,409,409,409,409,409,409);
        assertThat(pg.cancels).hasSize(1);
        assertThat(events()).hasSize(2);
    }

    @Test
    void lostReplyStaysPendingAndIsSettledByLookupOnly() {
        UUID id = paid();
        String intent = key();
        pg.onCancel = request -> { throw new Uncertain(Issue.RESPONSE_LOST); };
        state(cancel(game(),id,intent),202,"UNKNOWN","PENDING");
        state(cancel(game(),id,intent),202,"UNKNOWN","PENDING");
        rejected(cancel(game(),id,key()),409,"STATE_CONFLICT");
        assertThat(events()).containsExactly("1 PAYMENT_APPROVED");

        // The original approval alone does not prove that the cancellation failed.
        pg.onLookup = command -> pg.intact();
        state(reconcile(id),202,"UNKNOWN","PENDING");
        assertThat(events()).hasSize(1);
        pg.onLookup = command -> pg.canceled();
        state(reconcile(id),200,"CANCELED","CANCELED");
        assertThat(pg.cancels).hasSize(1);
        assertThat(pg.lookups).containsOnly(pg.cancels.get(0).operationId()).hasSize(2);
        assertThat(events()).containsExactly("1 PAYMENT_APPROVED","2 PAYMENT_CANCELED "+intent);
        rejected(reconcile(id),409,"STATE_CONFLICT");
    }

    @Test
    void crashAfterTheClaimNeverSendsAutomatically() {
        UUID id = paid();
        String intent = key();
        var input = new CancellationStore.Cancel(UUID.fromString(intent),"synthetic reason");
        store.claim(game(),store.inspect(game(),id,input),input,UUID.randomUUID());
        state(cancel(game(),id,intent),202,"CANCELING","PENDING");
        rejected(reconcile(id),409,"STATE_CONFLICT");
        db.sql("ALTER TABLE payment_v1.commands DISABLE TRIGGER permanent_command").update();
        db.sql("ALTER TABLE payment_v1.commands DISABLE TRIGGER advance_command").update();
        db.sql("UPDATE payment_v1.commands SET started_at=now()-interval '10 min' WHERE action='CANCEL'").update();
        db.sql("ALTER TABLE payment_v1.commands ENABLE TRIGGER permanent_command").update();
        db.sql("ALTER TABLE payment_v1.commands ENABLE TRIGGER advance_command").update();
        pg.onLookup = command -> pg.intact();
        state(reconcile(id),202,"UNKNOWN","PENDING");
        assertThat(pg.cancels).isEmpty();
        assertThat(events()).containsExactly("1 PAYMENT_APPROVED");
    }

    @Test
    void refusalKeepsThePaymentAndALateRepeatNeverOpensANewCancellation() {
        UUID id = paid();
        String first = key(), second = key();
        pg.onCancel = request -> pg.refused();
        state(cancel(game(),id,first),200,"PAID","CANCEL_REJECTED");
        assertThat(events()).containsExactly("1 PAYMENT_APPROVED","2 PAYMENT_CANCEL_REJECTED "+first);
        pg.onCancel = request -> { throw new Uncertain(Issue.RESPONSE_LOST); };
        state(cancel(game(),id,second),202,"UNKNOWN","PENDING");
        state(cancel(game(),id,first),200,"PAID","CANCEL_REJECTED");
        pg.onLookup = command -> pg.canceled();
        state(reconcile(id),200,"CANCELED","CANCELED");
        state(cancel(game(),id,first),200,"PAID","CANCEL_REJECTED");
        assertThat(pg.cancels).hasSize(2);
        assertThat(events()).containsExactly("1 PAYMENT_APPROVED","2 PAYMENT_CANCEL_REJECTED "+first,
                "3 PAYMENT_CANCELED "+second);
    }

    @Test
    void onlyCompleteMatchingEvidenceSettles() {
        paid();
        var a = pg.approval;
        record Case(PaymentGateway.Result reply, String verdict) {}
        for (var c : List.of(new Case(pg.canceled(),"CANCELED CANCELED"),new Case(pg.refused(),"PAID CANCEL_REJECTED"),
                new Case(pg.intact(),"UNKNOWN CANCEL_PENDING"),new Case(null,"UNKNOWN PG_INVALID_RESPONSE"),
                new Case(pg.answer("CANCELED",0,"DONE",9999L),"UNKNOWN PG_INVALID_CANCEL"),
                new Case(pg.answer("CANCELED",1,"DONE",10000L),"UNKNOWN PG_INVALID_CANCEL"),
                new Case(pg.answer("CANCELED",0,null,null),"UNKNOWN PG_INVALID_CANCEL"),
                new Case(pg.answer("PARTIAL_CANCELED",5000,"DONE",5000L),"UNKNOWN PG_INVALID_CANCEL"),
                new Case(new PaymentGateway.Result(a.orderId(),"other",10000,"KRW","CANCELED",0L,"DONE",10000L),
                        "UNKNOWN PG_MISMATCH"),
                new Case(new PaymentGateway.Result(a.orderId(),a.paymentKey(),1,"KRW","CANCELED",0L,"DONE",1L),
                        "UNKNOWN PG_MISMATCH"))) {
            var verdict = PaymentGateway.judgeCancellation(c.reply,a.orderId(),a.paymentKey(),a.amount());
            assertThat(verdict.status()+" "+verdict.code()).isEqualTo(c.verdict);
        }
    }

    @Test
    void theAccountsKeepTheirLimits() {
        UUID id = paid();
        var canceler = lab.as("jjs_v1_canceler");
        for (String sql : List.of("UPDATE payment_v1.payments SET amount=1","DELETE FROM payment_v1.commands",
                "UPDATE payment_v1.commands SET cancel_intent=gen_random_uuid()","SELECT count(*) FROM payment_v1.attempts",
                "UPDATE payment_v1.payments SET pg_key_ref='x'","UPDATE payment_v1.projects SET enabled=true",
                "INSERT INTO payment_v1.client_scopes(scope) VALUES ('payments:cancel')",
                "INSERT INTO payment_v1.payments(payment_id) VALUES (gen_random_uuid())"))
            assertThatThrownBy(() -> canceler.sql(sql).update()).as(sql).isInstanceOf(DataAccessException.class);
        // The approval account must not be able to open a cancellation, even one that names an intent.
        assertThatThrownBy(() -> lab.as("jjs_v1_approver").sql("""
                INSERT INTO payment_v1.commands(command_id,project_id,payment_id,owner_id,issuer,client_id,action,
                    key_digest,request_digest,digest_version,status,cancel_intent)
                SELECT gen_random_uuid(),project_id,payment_id,owner_id,issuer,client_id,'CANCEL',decode(repeat('09',32),'hex'),
                    request_digest,1,'CANCELING',gen_random_uuid() FROM payment_v1.commands WHERE action='CONFIRM'
                """).update()).isInstanceOf(DataAccessException.class).hasMessageContaining("permission denied");
        assertThatThrownBy(() -> db.sql("UPDATE payment_v1.commands SET cancel_intent=gen_random_uuid() WHERE payment_id=?")
                .param(id).update()).isInstanceOf(DataAccessException.class);
    }

    @Test
    void failedResultStorageRollsBackAndIsRecoveredByLookup() {
        UUID id = paid();
        String intent = key();
        db.sql("ALTER TABLE payment_v1.result_outbox ADD CONSTRAINT fail_test CHECK (sequence<2)").update();
        try {
            rejected(cancel(game(),id,intent),503,"UNAVAILABLE");
        } finally {
            db.sql("ALTER TABLE payment_v1.result_outbox DROP CONSTRAINT fail_test").update();
        }
        assertThat(history()).endsWith("3 CANCELING CLAIMED");
        assertThat(events()).hasSize(1);
        approval = approval(Duration.ofSeconds(1));
        db.sql("SELECT pg_sleep(1.2)").query((r,n) -> 0).single();
        pg.onLookup = command -> pg.canceled();
        state(reconcile(id),200,"CANCELED","CANCELED");
        assertThat(pg.cancels).hasSize(1);
        assertThat(events()).containsExactly("1 PAYMENT_APPROVED","2 PAYMENT_CANCELED "+intent);
    }
}
