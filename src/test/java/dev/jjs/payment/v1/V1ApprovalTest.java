package dev.jjs.payment.v1;

import dev.jjs.payment.PaymentGateway;
import dev.jjs.payment.security.PaymentCaller;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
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

/** Attempts, approvals and recovery on a real PostgreSQL. The project check and the PG are counted doubles. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class V1ApprovalTest {
    private static final PaymentCaller GAME = V1AccessTest.GAME;
    private static final PaymentCaller SHOP = V1AccessTest.SHOP;
    private static final Duration STALE = Duration.ofSeconds(90);

    /** Behaves like a PG ledger: a decision can exist although its reply was lost. */
    private static final class Pg implements PaymentGateway {
        @Override public String provider() { return "MOCK"; }
        @Override public String browserKey() { return "mock-only"; }
        final List<Approval> confirms = Collections.synchronizedList(new ArrayList<>());
        final List<UUID> lookups = Collections.synchronizedList(new ArrayList<>());
        volatile Function<Approval,Result> onConfirm;
        volatile Function<UUID,Result> onLookup;

        static Result paid(Approval a) {
            return new Result(a.orderId(),a.paymentKey(),a.amount(),"KRW","DONE",a.amount(),null,null);
        }

        @Override public Result confirm(Approval approval) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            confirms.add(approval);
            return onConfirm.apply(approval);
        }
        @Override public Result cancel(Cancellation cancellation) { throw new AssertionError("no cancellation"); }
        @Override public Result lookup(String paymentKey, UUID operationId) {
            lookups.add(operationId);
            assertThat(paymentKey).isEqualTo(confirms.get(0).paymentKey());
            return onLookup.apply(operationId);
        }
    }

    private V1Lab lab;
    private JdbcClient db;
    private V1Creation creation;
    private ApprovalStore store;
    private V1Approval api;
    private Pg pg;

    @BeforeAll
    void setup() throws Exception {
        lab = new V1Lab();
        db = lab.db;
        var config = new V1Database();
        lab.admin.sql("GRANT jjs_v1_owner TO jjs_v1_approver").update();
        assertThatIllegalStateException().isThrownBy(() -> config.approvalStore(lab.env,lab.reads));
        lab.admin.sql("REVOKE jjs_v1_owner FROM jjs_v1_approver").update();
        creation = new V1Creation(config.creationStore(lab.env,lab.reads),lab.orders);
        store = config.approvalStore(lab.env,lab.reads);
    }

    @AfterAll
    void close() throws Exception { if (lab!=null) lab.close(); }

    @BeforeEach
    void empty() {
        lab.reset();
        pg = new Pg();
        pg.onConfirm = Pg::paid;
        pg.onLookup = id -> Pg.paid(pg.confirms.get(0));
        api = api(Duration.ofMinutes(10),STALE);
    }

    private V1Approval api(Duration ttl, Duration stale) { return new V1Approval(store,lab.orders,pg,ttl,stale); }

    private UUID register(PaymentCaller caller, String order, long amount) {
        var request = request("""
                {"externalOrderId":"%s","memberRef":"member-%s","reservationVersion":1,"amount":%d,"currency":"KRW"}
                """.formatted(order,caller.project(),amount),UUID.randomUUID().toString());
        UUID id = ((V1Store.Snapshot)creation.create(caller,request,UUID.randomUUID()).getBody()).paymentId();
        lab.checks.clear();
        return id;
    }

    private static MockHttpServletRequest request(String body, String... keys) {
        var request = new MockHttpServletRequest("POST","/v1/payments");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        request.setContentType("application/json");
        for (String key : keys) request.addHeader("Idempotency-Key",key);
        return request;
    }

    private ResponseEntity<?> issue(PaymentCaller caller, UUID id) {
        return api.attempt(caller,id.toString(),new MockHttpServletRequest(),UUID.randomUUID());
    }

    private ApprovalStore.Attempt issued(PaymentCaller caller, UUID id) {
        var response = issue(caller,id);
        assertThat(response.getStatusCode().value()).isEqualTo(201);
        return (ApprovalStore.Attempt)response.getBody();
    }

    private static String body(ApprovalStore.Attempt a, String paymentKey) { return body(a,paymentKey,a.amount()); }

    private static String body(ApprovalStore.Attempt a, String paymentKey, Object amount) {
        return "{\"attemptId\":\"%s\",\"pgOrderId\":\"%s\",\"paymentKey\":\"%s\",\"amount\":%s}"
                .formatted(a.attemptId(),a.pgOrderId(),paymentKey,amount);
    }

    private ResponseEntity<?> confirm(PaymentCaller caller, UUID id, String body, String... keys) {
        return api.confirm(caller,id.toString(),request(body,keys),UUID.randomUUID());
    }

    private ResponseEntity<?> reconcile(PaymentCaller caller, UUID id) {
        return api.reconcile(caller,id.toString(),new MockHttpServletRequest(),UUID.randomUUID());
    }

    private static String key() { return UUID.randomUUID().toString(); }

    private static void rejected(ResponseEntity<?> response, int status, String code) {
        assertThat(response.getBody()).isInstanceOf(V1Reads.Error.class);
        assertThat(response.getStatusCode().value()+" "+((V1Reads.Error)response.getBody()).code()).isEqualTo(status+" "+code);
    }

    private static void state(ResponseEntity<?> response, int status, String state, String outcome) {
        var body = (V1Store.Snapshot)response.getBody();
        assertThat(List.of(response.getStatusCode().value(),body.status(),body.operation(),body.outcome()))
                .containsExactly(status,state,"CONFIRM",outcome);
        assertThat(response.getHeaders().containsHeader("Retry-After")).isEqualTo(status==202);
    }

    private List<String> history(UUID id) {
        return db.sql("SELECT concat_ws(' ',version,next_status,result_code) FROM payment_v1.payment_history WHERE payment_id=? ORDER BY version")
                .param(id).query(String.class).list();
    }

    private List<String> events(UUID id) {
        return db.sql("SELECT sequence||' '||event_type FROM payment_v1.result_outbox WHERE payment_id=? ORDER BY sequence")
                .param(id).query(String.class).list();
    }

    private List<String> attempts() {
        return db.sql("SELECT state FROM payment_v1.attempts ORDER BY issued_at").query(String.class).list();
    }

    // Everything a rejected request must leave alone.
    private List<Object> ledger() {
        return List.of(db.sql("SELECT status||version||last_sequence FROM payment_v1.payments ORDER BY payment_id").query(String.class).list(),
                lab.count("commands"),lab.count("payment_history"),lab.count("result_outbox"),lab.count("pg_keys"),
                attempts(),pg.confirms.size(),pg.lookups.size());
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
    void approvalChargesOnceAndRecordsEvidence() {
        UUID id = register(GAME,"ORDER-001",10000);
        var attempt = issued(GAME,id);
        assertThat(attempt.amount()).isEqualTo(10000);
        assertThat(attempt.pgOrderId()).startsWith("PG-").isNotEqualTo("ORDER-001");
        assertThat(attempt.expiresAt()).isBetween(java.time.Instant.now().plusSeconds(590),java.time.Instant.now().plusSeconds(601));
        assertThat(history(id)).containsExactly("0 READY CREATED");

        String key = key();
        var held = new ArrayList<Integer>();
        pg.onConfirm = a -> {
            held.add(db.sql("SELECT count(*) FROM pg_stat_activity WHERE usename='jjs_v1_approver' AND xact_start IS NOT NULL")
                    .query(Integer.class).single());
            return Pg.paid(a);
        };
        state(confirm(GAME,id,body(attempt,"pay-1"),key),200,"PAID","APPROVED");
        assertThat(held).containsExactly(0);
        assertThat(lab.checks).extracting(c -> c.path("action").asString()).containsExactly("ATTEMPT","CONFIRM");
        assertThat(lab.checks).allMatch(c -> c.path("paymentId").asString().equals(id.toString()));
        assertThat(history(id)).containsExactly("0 READY CREATED","1 CONFIRMING CLAIMED","2 PAID APPROVED");
        assertThat(events(id)).containsExactly("1 PAYMENT_APPROVED");
        assertThat(attempts()).containsExactly("CONSUMED");
        var sent = pg.confirms.get(0);
        assertThat(sent).isEqualTo(new PaymentGateway.Approval(
                db.sql("SELECT current_command_id FROM payment_v1.payments").query(UUID.class).single(),
                attempt.pgOrderId(),"pay-1",10000));

        // Replays return the stored result, even though the attempt is consumed and the order has moved on.
        var before = ledger();
        state(confirm(GAME,id,body(attempt,"pay-1"),key),200,"PAID","APPROVED");
        assertThat(lab.checks.get(2).path("action").asString()).isEqualTo("REPLAY");
        rejected(confirm(GAME,id,body(attempt,"pay-1"),key()),409,"STATE_CONFLICT");
        rejected(issue(GAME,id),409,"STATE_CONFLICT");
        rejected(reconcile(GAME,id),409,"STATE_CONFLICT");
        assertThat(ledger()).isEqualTo(before);
    }

    @Test
    void newAttemptReplacesTheUnusedOne() throws Exception {
        UUID id = register(GAME,"ORDER-001",10000);
        var old = issued(GAME,id);
        var current = issued(GAME,id);
        assertThat(attempts()).containsExactly("REPLACED","ISSUED");
        var before = ledger();
        rejected(confirm(GAME,id,body(old,"pay-1"),key()),409,"ATTEMPT_CONFLICT");
        assertThat(ledger()).isEqualTo(before);
        assertThat(together(8,i -> issue(GAME,id))).allMatch(r -> r.getStatusCode().value()==201);
        assertThat(attempts()).hasSize(10).filteredOn("ISSUED"::equals).hasSize(1);
        rejected(confirm(GAME,id,body(current,"pay-1"),key()),409,"ATTEMPT_CONFLICT");
        assertThat(pg.confirms).isEmpty();
    }

    @Test
    void expiredAttemptCannotBeUsed() throws Exception {
        UUID id = register(GAME,"ORDER-001",10000);
        api = api(Duration.ofSeconds(1),STALE);
        var attempt = issued(GAME,id);
        Thread.sleep(1100);
        var before = ledger();
        rejected(confirm(GAME,id,body(attempt,"pay-1"),key()),409,"ATTEMPT_CONFLICT");
        assertThat(ledger()).isEqualTo(before);
        api = api(Duration.ofMinutes(10),STALE);
        var next = issued(GAME,id);
        assertThat(attempts()).containsExactly("EXPIRED","ISSUED");
        state(confirm(GAME,id,body(next,"pay-1"),key()),200,"PAID","APPROVED");
    }

    @Test
    void sameRequestTenTimesIsOneApproval() throws Exception {
        UUID id = register(GAME,"ORDER-001",10000);
        var attempt = issued(GAME,id);
        String key = key();
        var responses = together(10,i -> confirm(GAME,id,body(attempt,"pay-1"),key));
        assertThat(responses).extracting(r -> r.getStatusCode().value()).containsAnyOf(200).isSubsetOf(200,202);
        assertThat(pg.confirms).hasSize(1);
        assertThat(history(id)).hasSize(3);
        assertThat(events(id)).containsExactly("1 PAYMENT_APPROVED");
        assertThat(lab.count("commands")).isEqualTo(2);
    }

    @Test
    void differentKeysCompeteForOneClaim() throws Exception {
        UUID id = register(GAME,"ORDER-001",10000);
        var attempt = issued(GAME,id);
        var responses = together(10,i -> confirm(GAME,id,body(attempt,"pay-"+i),key()));
        assertThat(responses).filteredOn(r -> r.getStatusCode().value()==200).hasSize(1);
        assertThat(responses).filteredOn(r -> r.getStatusCode().value()==409).hasSize(9);
        assertThat(pg.confirms).hasSize(1);
        assertThat(events(id)).hasSize(1);
        assertThat(List.of(lab.count("commands"),lab.count("pg_keys"))).containsExactly(2,1);
    }

    @Test
    void changedContentAndForeignAttemptsAreRefused() {
        UUID first = register(GAME,"ORDER-001",10000);
        UUID second = register(GAME,"ORDER-002",10000);
        var a = issued(GAME,first);
        var b = issued(GAME,second);
        var before = ledger();
        rejected(confirm(GAME,first,body(a,"pay-1",1),key()),400,"AMOUNT_MISMATCH");
        rejected(confirm(GAME,first,body(b,"pay-1"),key()),409,"ATTEMPT_CONFLICT");
        rejected(confirm(GAME,first,body(b,"pay-1").replace(b.pgOrderId(),a.pgOrderId()),key()),409,"ATTEMPT_CONFLICT");
        rejected(confirm(GAME,first,body(a,"pay-1").replace(a.attemptId().toString(),key()),key()),409,"ATTEMPT_CONFLICT");
        assertThat(ledger()).isEqualTo(before);

        String key = key();
        state(confirm(GAME,first,body(a,"pay-1"),key),200,"PAID","APPROVED");
        before = ledger();
        for (String changed : List.of(body(a,"pay-1",1),body(a,"pay-2"),body(a,"pay-1").replace(a.pgOrderId(),"PG-x"),
                body(a,"pay-1").replace(a.attemptId().toString(),key()))) {
            rejected(confirm(GAME,first,changed,key),409,"IDEMPOTENCY_CONFLICT");
        }
        rejected(confirm(GAME,second,body(b,"pay-2"),key),409,"IDEMPOTENCY_CONFLICT");
        // One PG authentication cannot pay for two orders.
        rejected(confirm(GAME,second,body(b,"pay-1"),key()),409,"STATE_CONFLICT");
        assertThat(ledger()).isEqualTo(before);
    }

    @Test
    void onlyTheCurrentOwnerAndProjectCanAct() {
        UUID id = register(GAME,"ORDER-001",10000);
        var attempt = issued(GAME,id);
        String key = key();
        lab.checks.clear();
        var before = ledger();
        var other = new PaymentCaller("GAME",V1AccessTest.ISSUER,"game-web","different-person",CUSTOMER);
        for (var stranger : List.of(other,SHOP,V1AccessTest.JOB)) {
            rejected(issue(stranger,id),404,"NOT_FOUND");
            rejected(confirm(stranger,id,body(attempt,"pay-1"),key),404,"NOT_FOUND");
            rejected(reconcile(stranger,id),404,"NOT_FOUND");
        }
        rejected(issue(GAME,UUID.randomUUID()),404,"NOT_FOUND");
        assertThat(lab.checks).isEmpty();
        for (var item : Map.of("404 NOT_FOUND","404 NOT_FOUND","403 MEMBER_INACTIVE","403 FORBIDDEN",
                "403 CALLER_FORBIDDEN","503 UNAVAILABLE","500 INTERNAL_ERROR","503 UNAVAILABLE",
                "409 STATE_CONFLICT","409 STATE_CONFLICT","409 RESERVATION_CONFLICT","409 RESERVATION_CONFLICT").entrySet()) {
            lab.rejection = item.getKey();
            String[] expected = item.getValue().split(" ");
            rejected(issue(GAME,id),Integer.parseInt(expected[0]),expected[1]);
            // Ownership is settled before an amount or attempt mismatch could reveal anything.
            rejected(confirm(GAME,id,body(attempt,"pay-1",1),key),Integer.parseInt(expected[0]),expected[1]);
        }
        assertThat(ledger()).isEqualTo(before);
    }

    @Test
    void revocationDuringTheOrderCheckPreventsTheClaim() {
        UUID id = register(GAME,"ORDER-001",10000);
        var attempt = issued(GAME,id);
        var before = ledger();
        for (String change : List.of("projects SET enabled=%s WHERE project_id='GAME'","clients SET enabled=%s WHERE azp='game-web'")) {
            lab.duringCheck = () -> db.sql("UPDATE payment_v1."+change.formatted("false")).update();
            try {
                rejected(confirm(GAME,id,body(attempt,"pay-1"),key()),404,"NOT_FOUND");
                db.sql("UPDATE payment_v1."+change.formatted("true")).update();
                rejected(issue(GAME,id),404,"NOT_FOUND");
            } finally {
                db.sql("UPDATE payment_v1."+change.formatted("true")).update();
            }
        }
        lab.duringCheck = V1Lab.NOTHING;
        db.sql("DELETE FROM payment_v1.client_scopes WHERE project_id='GAME' AND scope='payments:confirm'").update();
        try {
            rejected(confirm(GAME,id,body(attempt,"pay-1"),key()),404,"NOT_FOUND");
        } finally {
            db.sql("INSERT INTO payment_v1.client_scopes SELECT client_id,project_id,issuer,purpose,'payments:confirm' FROM payment_v1.clients WHERE azp='game-web'").update();
        }
        assertThat(ledger()).isEqualTo(before);
    }

    @Test
    void changesDuringTheOrderCheckRestartAuthorization() {
        UUID id = register(GAME,"ORDER-001",10000);
        var attempt = issued(GAME,id);
        // The payment is approved while another window is still asking for a new attempt.
        lab.duringCheck = () -> {
            lab.duringCheck = V1Lab.NOTHING;
            state(confirm(GAME,id,body(attempt,"pay-1"),key()),200,"PAID","APPROVED");
        };
        rejected(issue(GAME,id),409,"STATE_CONFLICT");
        assertThat(attempts()).containsExactly("CONSUMED");

        // A changed registration invalidates the earlier confirmation, so the project is asked again.
        UUID second = register(GAME,"ORDER-002",10000);
        var next = issued(GAME,second);
        lab.checks.clear();
        lab.duringCheck = () -> {
            lab.duringCheck = V1Lab.NOTHING;
            db.sql("UPDATE payment_v1.projects SET revision=revision+1 WHERE project_id='GAME'").update();
        };
        state(confirm(GAME,second,body(next,"pay-2"),key()),200,"PAID","APPROVED");
        assertThat(lab.checks).extracting(c -> c.path("action").asString()).containsExactly("CONFIRM","CONFIRM");
        assertThat(pg.confirms).hasSize(2);
    }

    @Test
    void registrationCannotChangeInsideAClaim() throws Exception {
        try (var approver = lab.pg.getDatabase("jjs_v1_approver","jjs_payment_v1").getConnection()) {
            approver.setAutoCommit(false);
            try (var held = approver.createStatement().executeQuery(
                    "SELECT payment_v1.hold_access('GAME','"+V1AccessTest.ISSUER+"','game-web','payments:confirm')")) {
                assertThat(held.next() && held.getBoolean(1)).isTrue();
            }
            for (String change : List.of("UPDATE payment_v1.projects SET enabled=false WHERE project_id='GAME'",
                    "UPDATE payment_v1.clients SET enabled=false WHERE azp='game-web'",
                    "DELETE FROM payment_v1.client_scopes WHERE project_id='GAME' AND scope='payments:confirm'")) {
                assertThatThrownBy(() -> db.sql("SET lock_timeout='200ms'; "+change).update()).as(change)
                        .rootCause().hasMessageContaining("lock timeout");
            }
            approver.rollback();
        }
    }

    @Test
    void definiteRejectionIsFinal() {
        UUID id = register(GAME,"ORDER-001",10000);
        var attempt = issued(GAME,id);
        pg.onConfirm = a -> new PaymentGateway.Result(a.orderId(),a.paymentKey(),a.amount(),"KRW","ABORTED",null,null,null);
        String key = key();
        state(confirm(GAME,id,body(attempt,"pay-1"),key),200,"FAILED","CONFIRM_REJECTED");
        state(confirm(GAME,id,body(attempt,"pay-1"),key),200,"FAILED","CONFIRM_REJECTED");
        rejected(issue(GAME,id),409,"STATE_CONFLICT");
        assertThat(events(id)).containsExactly("1 PAYMENT_CONFIRM_REJECTED");
        assertThat(pg.confirms).hasSize(1);
    }

    @Test
    void unclearRepliesStayUnresolvedUntilALookupSettlesThem() {
        List<Function<PaymentGateway.Approval,PaymentGateway.Result>> replies = List.of(
                a -> { throw new PaymentGateway.Uncertain(PaymentGateway.Issue.RESPONSE_LOST); },
                a -> { throw new IllegalStateException("broken client"); },
                a -> null,
                a -> new PaymentGateway.Result(a.orderId(),a.paymentKey(),1,"KRW","DONE",1L,null,null),
                a -> new PaymentGateway.Result("PG-other",a.paymentKey(),a.amount(),"KRW","DONE",a.amount(),null,null),
                a -> new PaymentGateway.Result(a.orderId(),a.paymentKey(),a.amount(),"KRW","DONE",1L,null,null),
                a -> new PaymentGateway.Result(a.orderId(),a.paymentKey(),a.amount(),"KRW","IN_PROGRESS",null,null,null));
        for (var reply : replies) {
            empty();
            UUID id = register(GAME,"ORDER-001",10000);
            var attempt = issued(GAME,id);
            pg.onConfirm = reply;
            String key = key();
            state(confirm(GAME,id,body(attempt,"pay-1"),key),202,"UNKNOWN","PENDING");
            state(confirm(GAME,id,body(attempt,"pay-1"),key),202,"UNKNOWN","PENDING");
            rejected(issue(GAME,id),409,"STATE_CONFLICT");
            assertThat(events(id)).isEmpty();
            assertThat(pg.lookups).isEmpty();

            pg.onLookup = op -> { throw new PaymentGateway.Uncertain(PaymentGateway.Issue.NOT_FOUND); };
            state(reconcile(GAME,id),202,"UNKNOWN","PENDING");
            pg.onLookup = op -> Pg.paid(pg.confirms.get(0));
            state(reconcile(GAME,id),200,"PAID","APPROVED");
            assertThat(lab.checks.get(lab.checks.size()-1).path("action").asString()).isEqualTo("RECONCILE");
            state(confirm(GAME,id,body(attempt,"pay-1"),key),200,"PAID","APPROVED");
            assertThat(pg.confirms).hasSize(1);
            assertThat(pg.lookups).hasSize(2).containsOnly(pg.confirms.get(0).operationId());
            assertThat(events(id)).containsExactly("1 PAYMENT_APPROVED");
            assertThat(history(id)).hasSize(5).endsWith("3 UNKNOWN NOT_FOUND","4 PAID APPROVED");
        }
    }

    @Test
    void lookupWaitsForTheDeadlineAndNeverApproves() {
        UUID id = register(GAME,"ORDER-001",10000);
        rejected(reconcile(GAME,id),409,"STATE_CONFLICT");
        var attempt = issued(GAME,id);
        // Look again while the first call is still open: too early by default, allowed once it is overdue.
        pg.onConfirm = a -> {
            rejected(reconcile(GAME,id),409,"STATE_CONFLICT");
            assertThat(pg.lookups).isEmpty();
            sleep(1100);
            api = api(Duration.ofMinutes(10),Duration.ofSeconds(1));
            state(reconcile(GAME,id),200,"PAID","APPROVED");
            throw new PaymentGateway.Uncertain(PaymentGateway.Issue.PG_TIMEOUT);
        };
        // The late unresolved reply must not overwrite what the lookup settled.
        state(confirm(GAME,id,body(attempt,"pay-1"),key()),200,"PAID","APPROVED");
        assertThat(history(id)).containsExactly("0 READY CREATED","1 CONFIRMING CLAIMED","2 PAID APPROVED");
        assertThat(events(id)).hasSize(1);
        assertThat(List.of(pg.confirms.size(),pg.lookups.size())).containsExactly(1,1);
    }

    @Test
    void lateApprovalSettlesAnUnresolvedLookupOnce() {
        UUID id = register(GAME,"ORDER-001",10000);
        var attempt = issued(GAME,id);
        api = api(Duration.ofMinutes(10),Duration.ofSeconds(1));
        pg.onLookup = op -> { throw new PaymentGateway.Uncertain(PaymentGateway.Issue.NOT_FOUND); };
        pg.onConfirm = a -> {
            sleep(1100);
            state(reconcile(GAME,id),202,"UNKNOWN","PENDING");
            return Pg.paid(a);
        };
        state(confirm(GAME,id,body(attempt,"pay-1"),key()),200,"PAID","APPROVED");
        assertThat(history(id)).containsExactly("0 READY CREATED","1 CONFIRMING CLAIMED","2 UNKNOWN NOT_FOUND","3 PAID APPROVED");
        assertThat(events(id)).containsExactly("1 PAYMENT_APPROVED");
    }

    @Test
    void lateUnresolvedReplyAddsNothingToANewerLookup() {
        UUID id = register(GAME,"ORDER-001",10000);
        var attempt = issued(GAME,id);
        api = api(Duration.ofMinutes(10),Duration.ofSeconds(1));
        pg.onLookup = op -> { throw new PaymentGateway.Uncertain(PaymentGateway.Issue.NOT_FOUND); };
        pg.onConfirm = a -> {
            sleep(1100);
            state(reconcile(GAME,id),202,"UNKNOWN","PENDING");
            throw new PaymentGateway.Uncertain(PaymentGateway.Issue.PG_TIMEOUT);
        };
        state(confirm(GAME,id,body(attempt,"pay-1"),key()),202,"UNKNOWN","PENDING");
        assertThat(history(id)).containsExactly("0 READY CREATED","1 CONFIRMING CLAIMED","2 UNKNOWN NOT_FOUND");
        assertThat(events(id)).isEmpty();
    }

    @Test
    void simultaneousLookupsSettleOnce() throws Exception {
        UUID id = register(GAME,"ORDER-001",10000);
        var attempt = issued(GAME,id);
        pg.onConfirm = a -> { throw new PaymentGateway.Uncertain(PaymentGateway.Issue.RESPONSE_LOST); };
        confirm(GAME,id,body(attempt,"pay-1"),key());
        // A caller that arrives after settlement gets 409 and reads the payment instead.
        var responses = together(8,i -> reconcile(GAME,id));
        assertThat(responses).extracting(r -> r.getStatusCode().value()).contains(200).isSubsetOf(200,409);
        assertThat(events(id)).containsExactly("1 PAYMENT_APPROVED");
        assertThat(history(id)).hasSize(4);
        assertThat(pg.confirms).hasSize(1);
    }

    @Test
    void resultIsKeptWhenAccessEndsDuringTheApproval() {
        UUID id = register(GAME,"ORDER-001",10000);
        var attempt = issued(GAME,id);
        pg.onConfirm = a -> {
            db.sql("UPDATE payment_v1.projects SET enabled=false WHERE project_id='GAME'").update();
            return Pg.paid(a);
        };
        try {
            rejected(confirm(GAME,id,body(attempt,"pay-1"),key()),404,"NOT_FOUND");
        } finally {
            db.sql("UPDATE payment_v1.projects SET enabled=true WHERE project_id='GAME'").update();
        }
        assertThat(history(id)).endsWith("2 PAID APPROVED");
        assertThat(events(id)).containsExactly("1 PAYMENT_APPROVED");
    }

    @Test
    void failedClaimNeverReachesThePgAndFailedSaveIsRecoveredByLookup() {
        UUID id = register(GAME,"ORDER-001",10000);
        var attempt = issued(GAME,id);
        String key = key();
        var before = ledger();
        db.sql("REVOKE INSERT ON payment_v1.payment_history FROM jjs_v1_approver").update();
        try {
            rejected(confirm(GAME,id,body(attempt,"pay-1"),key),503,"UNAVAILABLE");
        } finally {
            db.sql("GRANT INSERT ON payment_v1.payment_history TO jjs_v1_approver").update();
        }
        assertThat(ledger()).isEqualTo(before);

        // The PG approved, but the outcome could not be stored. Nothing is half-saved.
        db.sql("REVOKE INSERT ON payment_v1.result_outbox FROM jjs_v1_approver").update();
        db.sql("REVOKE INSERT (event_id,project_id,payment_id,command_id,event_type,sequence) ON payment_v1.result_outbox FROM jjs_v1_approver").update();
        try {
            rejected(confirm(GAME,id,body(attempt,"pay-1"),key),503,"UNAVAILABLE");
        } finally {
            db.sql("GRANT INSERT (event_id,project_id,payment_id,command_id,event_type,sequence) ON payment_v1.result_outbox TO jjs_v1_approver").update();
        }
        assertThat(history(id)).containsExactly("0 READY CREATED","1 CONFIRMING CLAIMED");
        state(confirm(GAME,id,body(attempt,"pay-1"),key),202,"CONFIRMING","PENDING");
        sleep(1100);
        api = api(Duration.ofMinutes(10),Duration.ofSeconds(1));
        state(reconcile(GAME,id),200,"PAID","APPROVED");
        assertThat(List.of(pg.confirms.size(),pg.lookups.size())).containsExactly(1,1);
        assertThat(events(id)).containsExactly("1 PAYMENT_APPROVED");
    }

    @Test
    void anotherProviderIsNeverSentToTheMock() {
        UUID id = register(GAME,"ORDER-001",10000);
        var attempt = issued(GAME,id);
        var before = ledger();
        db.sql("ALTER TABLE payment_v1.merchant_accounts DISABLE TRIGGER permanent_merchant").update();
        db.sql("UPDATE payment_v1.merchant_accounts SET provider='TOSS' WHERE account_ref='GAME'").update();
        try {
            rejected(issue(GAME,id),503,"UNAVAILABLE");
            rejected(confirm(GAME,id,body(attempt,"pay-1"),key()),503,"UNAVAILABLE");
        } finally {
            db.sql("UPDATE payment_v1.merchant_accounts SET provider='MOCK' WHERE account_ref='GAME'").update();
            db.sql("ALTER TABLE payment_v1.merchant_accounts ENABLE TRIGGER permanent_merchant").update();
        }
        assertThat(ledger()).isEqualTo(before);
    }

    @Test
    void secretsAreNotStoredAndCiphertextIsBoundToItsPayment() {
        UUID id = register(GAME,"ORDER-001",10000);
        var attempt = issued(GAME,id);
        pg.onConfirm = a -> { throw new PaymentGateway.Uncertain(PaymentGateway.Issue.RESPONSE_LOST); };
        String key = key();
        String secret = "pay-secret-"+UUID.randomUUID();
        confirm(GAME,id,body(attempt,secret),key);
        for (String table : List.of("payments","commands","attempts","payment_history","pg_keys","result_outbox")) {
            for (String row : db.sql("SELECT to_jsonb(t)::text||coalesce(encode((to_jsonb(t)->>'sealed')::bytea,'escape'),'') FROM payment_v1."+table+" t")
                    .query(String.class).list()) {
                assertThat(row).as(table).doesNotContain(secret,key,attempt.attemptId().toString());
            }
        }
        UUID other = register(GAME,"ORDER-002",10000);
        assertThatThrownBy(() -> V1Crypto.open(V1Crypto.key(lab.env.getProperty("payments.v1.approval.key-secret"),"AES"),
                db.sql("SELECT sealed FROM payment_v1.pg_keys").query(byte[].class).single(),"GAME|"+other+"|x"))
                .isInstanceOf(IllegalStateException.class).hasMessageNotContaining(secret);
        // A damaged value blocks recovery without a PG call.
        db.sql("UPDATE payment_v1.pg_keys SET sealed=set_byte(sealed,20,get_byte(sealed,20)#1)").update();
        rejected(reconcile(GAME,id),503,"UNAVAILABLE");
        assertThat(pg.lookups).isEmpty();
    }

    @Test
    void sealedKeyMovedToAnotherPaymentCannotBeOpened() {
        pg.onConfirm = a -> { throw new PaymentGateway.Uncertain(PaymentGateway.Issue.RESPONSE_LOST); };
        UUID first = register(GAME,"ORDER-001",10000);
        confirm(GAME,first,body(issued(GAME,first),"pay-1"),key());
        UUID second = register(GAME,"ORDER-002",10000);
        confirm(GAME,second,body(issued(GAME,second),"pay-2"),key());
        db.sql("UPDATE payment_v1.pg_keys SET sealed=(SELECT sealed FROM payment_v1.pg_keys WHERE payment_id=?) WHERE payment_id=?")
                .params(first,second).update();
        rejected(reconcile(GAME,second),503,"UNAVAILABLE");
        assertThat(pg.lookups).isEmpty();
        assertThat(events(second)).isEmpty();
        state(reconcile(GAME,first),200,"PAID","APPROVED");
    }

    @Test
    void approverAccountHasOnlyTheRightsItNeeds() {
        UUID id = register(GAME,"ORDER-001",10000);
        state(confirm(GAME,id,body(issued(GAME,id),"pay-1"),key()),200,"PAID","APPROVED");
        var approver = lab.as("jjs_v1_approver");
        for (String sql : List.of("UPDATE payment_v1.payments SET amount=1","UPDATE payment_v1.payments SET owner_id=gen_random_uuid()",
                "INSERT INTO payment_v1.payments(payment_id) VALUES (gen_random_uuid())","DELETE FROM payment_v1.commands",
                "UPDATE payment_v1.payment_history SET result_code='x'","UPDATE payment_v1.result_outbox SET sequence=2",
                "UPDATE payment_v1.projects SET enabled=true","INSERT INTO payment_v1.client_scopes(scope) VALUES ('payments:confirm')",
                "UPDATE payment_v1.pg_keys SET sealed=sealed","INSERT INTO payment_v1.owners(project_id) VALUES ('GAME')")) {
            assertThatThrownBy(() -> approver.sql(sql).update()).as(sql).isInstanceOf(DataAccessException.class)
                    .rootCause().hasMessageContaining("permission denied");
        }
        // A settled payment cannot be reopened by this account either.
        assertThatThrownBy(() -> approver.sql("UPDATE payment_v1.payments SET status='READY',version=version+1").update())
                .rootCause().hasMessageContaining("invalid transition");
        for (String role : List.of("jjs_v1_reader","jjs_v1_creator")) {
            for (String sql : List.of("SELECT sealed FROM payment_v1.pg_keys","SELECT attempt_digest FROM payment_v1.attempts",
                    "SELECT payment_v1.hold_access('GAME','x','x','x')")) {
                assertThatThrownBy(() -> lab.as(role).sql(sql).query().listOfRows()).as(role+" "+sql)
                        .rootCause().hasMessageContaining("permission denied");
            }
        }
    }

    @Test
    void malformedRequestsStopBeforeAnyLookup() {
        UUID id = register(GAME,"ORDER-001",10000);
        var attempt = issued(GAME,id);
        lab.checks.clear();
        var before = ledger();
        String key = key();
        String good = body(attempt,"pay-1");
        for (String amount : List.of("10000.0","1e4","\"10000\"","0","-1","9007199254740992","null")) {
            rejected(confirm(GAME,id,body(attempt,"pay-1",amount),key),400,"INVALID_REQUEST");
        }
        for (String bad : List.of("","[]","{}",good+"{}",good.replace("}",",\"projectId\":\"SHOP\"}"),good.replace("}",",\"amount\":1}"),
                body(attempt,""),body(attempt,"has space"),body(attempt,"tab\\u0009"),body(attempt,"nul\\u0000"),
                body(attempt,"nbsp\\u00a0"),body(attempt,"k".repeat(201)),good.replace(attempt.pgOrderId(),"PG 1"),
                good.replace(attempt.attemptId().toString(),"1-1-1-1-1"))) {
            rejected(confirm(GAME,id,bad,key),400,"INVALID_REQUEST");
        }
        rejected(confirm(GAME,id,good),400,"INVALID_REQUEST");
        rejected(confirm(GAME,id,good,key,key),400,"INVALID_REQUEST");
        rejected(api.confirm(GAME,"not-an-id",request(good,key),UUID.randomUUID()),400,"INVALID_REQUEST");
        rejected(api.attempt(GAME,id.toString(),request("{}"),UUID.randomUUID()),400,"INVALID_REQUEST");
        rejected(api.reconcile(GAME,id.toString(),request("{}"),UUID.randomUUID()),400,"INVALID_REQUEST");
        assertThat(lab.checks).isEmpty();
        assertThat(ledger()).isEqualTo(before);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
