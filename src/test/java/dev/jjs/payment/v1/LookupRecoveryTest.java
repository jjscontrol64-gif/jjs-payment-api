package dev.jjs.payment.v1;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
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
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.junit.jupiter.api.*;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.*;

/** Unattended recovery on a real PostgreSQL. No customer request takes part after the first one. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LookupRecoveryTest {
    private final class Pg implements PaymentGateway {
        final Map<String,Approval> approvals = new ConcurrentHashMap<>();
        final List<UUID> writes = Collections.synchronizedList(new ArrayList<>());
        final List<UUID> lookups = Collections.synchronizedList(new ArrayList<>());
        volatile boolean lose = true;
        volatile Function<Approval,Result> onLookup = this::done;

        Result answer(Approval a, String status, long balance, String cancelStatus, Long cancelAmount) {
            return new Result(a.orderId(),a.paymentKey(),a.amount(),"KRW",status,balance,cancelStatus,cancelAmount);
        }
        Result done(Approval a) { return answer(a,"DONE",a.amount(),null,null); }
        Result canceled(Approval a) { return answer(a,"CANCELED",0,"DONE",a.amount()); }

        private Result write(UUID operation, Result result) {
            writes.add(operation);
            if (lose) throw new Uncertain(Issue.RESPONSE_LOST);
            return result;
        }
        @Override public Result confirm(Approval request) {
            approvals.put(request.paymentKey(),request);
            return write(request.operationId(),done(request));
        }
        @Override public Result cancel(Cancellation request) {
            return write(request.operationId(),canceled(approvals.get(request.paymentKey())));
        }
        @Override public Result lookup(String paymentKey, UUID operationId) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(db.sql("SELECT count(*) FROM pg_stat_activity WHERE usename='jjs_v1_recoverer' AND xact_start IS NOT NULL")
                    .query(Integer.class).single()).isZero();
            lookups.add(operationId);
            return onLookup.apply(approvals.get(paymentKey));
        }
    }

    private static final PaymentGateway STOPPED = new PaymentGateway() {
        @Override public Result confirm(Approval approval) { throw new StackOverflowError("process ended"); }
        @Override public Result cancel(Cancellation cancellation) { throw new StackOverflowError("process ended"); }
        @Override public Result lookup(String paymentKey, UUID operationId) { throw new AssertionError(); }
    };

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private V1Lab lab;
    private JdbcClient db;
    private V1Creation creation;
    private ApprovalStore approvals;
    private CancellationStore cancellations;
    private LookupRecovery recovery;
    private Pg pg;

    @BeforeAll
    void setup() throws Exception {
        lab = new V1Lab();
        db = lab.db;
        lab.env.setProperty("payments.v1.approval.enabled","true");
        var config = new V1Database();
        creation = new V1Creation(config.creationStore(lab.env,lab.reads),lab.orders);
        approvals = config.approvalStore(lab.env,lab.reads);
        cancellations = config.cancellationStore(lab.env,lab.reads);
        logs.start();
        ((Logger)LoggerFactory.getLogger(LookupRecovery.class)).addAppender(logs);
    }

    @AfterAll
    void close() throws Exception {
        ((Logger)LoggerFactory.getLogger(LookupRecovery.class)).detachAppender(logs);
        if (lab!=null) lab.close();
    }

    @BeforeEach
    void empty() {
        lab.reset();
        logs.list.clear();
        pg = new Pg();
        recovery = recovery("payments.v1.approval.key-secret");
    }

    private LookupRecovery recovery(String keySecret) {
        return new LookupRecovery(new ApprovalStore(lab.pg.getDatabase("jjs_v1_recoverer","jjs_payment_v1"),
                lab.env.getProperty("payments.v1.approval.digest-secret"),lab.env.getProperty(keySecret)),pg,
                Duration.ofSeconds(90));
    }

    private static PaymentCaller game() {
        var c = V1AccessTest.GAME;
        return new PaymentCaller(c.project(),c.issuer(),c.client(),c.subject(),c.purpose(),Instant.now().minusSeconds(5));
    }

    private static MockHttpServletRequest request(String body) {
        var request = new MockHttpServletRequest("POST","/v1/payments");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        request.setContentType("application/json");
        request.addHeader("Idempotency-Key",UUID.randomUUID().toString());
        return request;
    }

    private V1Approval approval(PaymentGateway gateway) {
        return new V1Approval(approvals,lab.orders,gateway,Duration.ofMinutes(10),Duration.ofSeconds(90));
    }

    /** Registers an order and approves it through the given gateway. */
    private UUID approve(String order, PaymentGateway gateway) {
        UUID id = ((V1Store.Snapshot)creation.create(game(),request("""
                {"externalOrderId":"%s","memberRef":"member-GAME","reservationVersion":1,"amount":10000,"currency":"KRW"}
                """.formatted(order)),UUID.randomUUID()).getBody()).paymentId();
        var attempt = (ApprovalStore.Attempt)approval(gateway).attempt(game(),id.toString(),new MockHttpServletRequest(),
                UUID.randomUUID()).getBody();
        var body = "{\"attemptId\":\"%s\",\"pgOrderId\":\"%s\",\"paymentKey\":\"key-%s\",\"amount\":10000}"
                .formatted(attempt.attemptId(),attempt.pgOrderId(),order);
        ended(() -> approval(gateway).confirm(game(),id.toString(),request(body),UUID.randomUUID()));
        if (gateway==STOPPED) pg.approvals.put("key-"+order,
                new PaymentGateway.Approval(UUID.randomUUID(),attempt.pgOrderId(),"key-"+order,10000));
        return id;
    }

    private UUID cancel(String order, PaymentGateway gateway) {
        pg.lose = false;
        UUID id = approve(order,pg);
        pg.lose = true;
        pg.writes.clear();
        ended(() -> new V1Cancellation(cancellations,lab.orders,gateway,Duration.ofMinutes(5))
                .cancel(game(),id.toString(),request("{\"cancelReason\":\"synthetic\"}"),UUID.randomUUID()));
        return id;
    }

    // An Error escapes the controller exactly where a killed process would stop.
    private static void ended(Runnable call) {
        try {
            call.run();
        } catch (StackOverflowError stopped) {
            assertThat(stopped).hasMessage("process ended");
        }
    }

    /** Moves the start of every open command and every planned lookup into the past. */
    private void pass(Duration time) {
        db.sql("ALTER TABLE payment_v1.commands DISABLE TRIGGER USER").update();
        db.sql("UPDATE payment_v1.commands SET started_at=started_at-make_interval(secs => ?) WHERE finished_at IS NULL")
                .param(time.toSeconds()).update();
        db.sql("ALTER TABLE payment_v1.commands ENABLE TRIGGER USER").update();
        db.sql("UPDATE payment_v1.lookups SET due_at=due_at-make_interval(secs => ?)").param(time.toSeconds()).update();
    }

    private String state(UUID id) {
        return db.sql("SELECT status FROM payment_v1.payments WHERE payment_id=?").param(id).query(String.class).single();
    }

    private List<String> events() {
        return db.sql("SELECT event_type FROM payment_v1.result_outbox ORDER BY payment_id,sequence").query(String.class).list();
    }

    private List<String> seen() {
        return db.sql("SELECT attempt||' '||result_code FROM payment_v1.lookup_history ORDER BY command_id,attempt")
                .query(String.class).list();
    }

    private void together(Runnable... calls) throws Exception {
        var barrier = new CyclicBarrier(calls.length);
        var pool = Executors.newFixedThreadPool(calls.length);
        try {
            var tasks = IntStream.range(0,calls.length).mapToObj(i -> Executors.callable(() -> {
                try {
                    barrier.await();
                } catch (Exception broken) {
                    throw new IllegalStateException(broken);
                }
                calls[i].run();
            })).toList();
            for (var future : pool.invokeAll(tasks)) future.get();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void lostApprovalIsSettledWithoutTheCustomer() {
        UUID id = approve("ORDER-001",pg);
        int asked = lab.checks.size();
        recovery.poll();
        assertThat(pg.lookups).as("not before the 90 second limit").isEmpty();
        pass(Duration.ofSeconds(91));
        recovery.poll();
        assertThat(state(id)).isEqualTo("PAID");
        assertThat(events()).containsExactly("PAYMENT_APPROVED");
        assertThat(seen()).containsExactly("1 APPROVED");
        assertThat(pg.lookups).containsExactlyElementsOf(pg.writes).hasSize(1);
        assertThat(lab.checks).as("no project call").hasSize(asked);
        assertThat(db.sql("SELECT count(*) FROM payment_v1.payment_history JOIN payment_v1.lookup_history USING(trace_id)")
                .query(Integer.class).single()).as("the result names its lookup").isOne();
        pass(Duration.ofHours(7));
        recovery.poll();
        assertThat(pg.lookups).as("nothing after the final result").hasSize(1);
    }

    @Test
    void lostCancellationIsSettledAfterAStaleLookup() {
        UUID id = cancel("ORDER-001",pg);
        pass(Duration.ofSeconds(91));
        recovery.poll();
        assertThat(state(id)).as("the original approval proves nothing").isEqualTo("UNKNOWN");
        assertThat(events()).containsExactly("PAYMENT_APPROVED");
        pg.onLookup = pg::canceled;
        recovery.poll();
        assertThat(pg.lookups).as("waits for the next interval").hasSize(1);
        pass(Duration.ofSeconds(34));
        recovery.poll();
        assertThat(state(id)).isEqualTo("CANCELED");
        assertThat(events()).containsExactly("PAYMENT_APPROVED","PAYMENT_CANCELED");
        assertThat(seen()).containsExactly("1 CANCEL_PENDING","2 CANCELED");
        assertThat(pg.writes).hasSize(1);
    }

    @Test
    void approvalStoppedBeforeThePgIsNeverSentAndEndsWhenThePgExpiresIt() {
        UUID id = approve("ORDER-001",STOPPED);
        assertThat(state(id)).isEqualTo("CONFIRMING");
        pg.onLookup = a -> { throw new Uncertain(Issue.NOT_FOUND); };
        pass(Duration.ofSeconds(91));
        // 90 seconds, 2, 5, 15 and 40 minutes after the start, then every six hours. Up to ten percent later.
        for (long gap : new long[]{30,180,600,1500,21600,21600}) {
            recovery.poll();
            long wait = db.sql("SELECT round(extract(epoch FROM due_at-now())) FROM payment_v1.lookups")
                    .query(Long.class).single();
            assertThat(wait).isBetween(gap-2,gap+gap/10);
            pass(Duration.ofSeconds(gap+gap/10+1));
        }
        assertThat(state(id)).isEqualTo("UNKNOWN");
        assertThat(events()).isEmpty();
        assertThat(seen()).hasSize(6).allMatch(row -> row.endsWith(" NOT_FOUND"));
        assertThat(db.sql("SELECT count(*) FROM payment_v1.payment_history WHERE next_status='UNKNOWN'")
                .query(Integer.class).single()).as("repeated answers do not grow the payment history").isOne();
        assertThat(logs.list).as("one alert, at 40 minutes").hasSize(1);
        assertThat(logs.list.get(0).getFormattedMessage()).contains("CONFIRM").doesNotContain("key-ORDER");

        pg.onLookup = a -> pg.answer(a,"EXPIRED",0,null,null);
        recovery.poll();
        assertThat(state(id)).isEqualTo("FAILED");
        assertThat(events()).containsExactly("PAYMENT_CONFIRM_REJECTED");
        assertThat(pg.writes).isEmpty();
    }

    @Test
    void cancellationStoppedBeforeThePgStaysHeldAndAlertsOnce() {
        UUID id = cancel("ORDER-001",STOPPED);
        pass(Duration.ofSeconds(91));
        for (int i=0; i<3; i++) {
            recovery.poll();
            pass(Duration.ofMinutes(4));
        }
        assertThat(logs.list).as("before 15 minutes").isEmpty();
        for (int i=0; i<3; i++) {
            pass(Duration.ofHours(7));
            recovery.poll();
        }
        assertThat(state(id)).isEqualTo("UNKNOWN");
        assertThat(events()).containsExactly("PAYMENT_APPROVED");
        assertThat(logs.list).hasSize(1);
        assertThat(pg.writes).isEmpty();
    }

    @Test
    void simultaneousWorkersAskThePgOnce() throws Exception {
        UUID id = approve("ORDER-001",pg);
        pass(Duration.ofSeconds(91));
        var other = recovery("payments.v1.approval.key-secret");
        together(recovery::poll,other::poll,recovery::poll,other::poll,recovery::poll,other::poll);
        assertThat(pg.lookups).hasSize(1);
        assertThat(state(id)).isEqualTo("PAID");
        assertThat(events()).hasSize(1);
    }

    @Test
    void customerAndWorkerTogetherSettleOnce() throws Exception {
        for (int round=0; round<6; round++) {
            empty();
            UUID id = approve("ORDER-001",pg);
            pass(Duration.ofSeconds(91));
            var replies = Collections.synchronizedList(new ArrayList<ResponseEntity<?>>());
            together(recovery::poll,() -> replies.add(approval(pg).reconcile(game(),id.toString(),
                    new MockHttpServletRequest(),UUID.randomUUID())));
            assertThat(replies.get(0).getStatusCode().value()).isIn(200,409);
            assertThat(state(id)).isEqualTo("PAID");
            assertThat(events()).hasSize(1);
            assertThat(pg.writes).hasSize(1);
        }
    }

    @Test
    void interruptedLookupResumesAfterItsLease() {
        UUID id = approve("ORDER-001",pg);
        pass(Duration.ofSeconds(91));
        recovery.poll();   // Settles nothing else; the order below is the one under test.
        assertThat(state(id)).isEqualTo("PAID");
        UUID next = approve("ORDER-002",pg);
        pass(Duration.ofSeconds(91));
        pg.onLookup = a -> { throw new StackOverflowError("process ended"); };
        ended(recovery::poll);
        pg.onLookup = pg::done;
        recovery.poll();
        assertThat(state(next)).as("leased").isEqualTo("UNKNOWN");
        pass(Duration.ofSeconds(121));
        recovery.poll();
        assertThat(state(next)).isEqualTo("PAID");
        assertThat(seen()).contains("2 APPROVED");
    }

    @Test
    void anOldLeaseCannotChangeTheScheduleButItsEvidenceStillCounts() {
        UUID id = approve("ORDER-001",pg);
        pass(Duration.ofSeconds(91));
        recovery.poll();
        assertThat(events()).hasSize(1);
        UUID other = approve("ORDER-002",pg);
        pass(Duration.ofSeconds(91));
        // Enrol without completing: the first holder stalls inside its lookup.
        pg.onLookup = a -> {
            pass(Duration.ofSeconds(121));
            pg.onLookup = b -> { throw new Uncertain(Issue.NOT_FOUND); };
            recovery.poll();
            return pg.done(a);
        };
        recovery.poll();
        assertThat(state(id)).isEqualTo("PAID");
        assertThat(state(other)).isEqualTo("PAID");
        assertThat(events()).containsExactly("PAYMENT_APPROVED","PAYMENT_APPROVED");
        assertThat(db.sql("SELECT count(*) FROM payment_v1.lookup_history WHERE attempt=1 AND command_id=?")
                .param(pg.writes.get(1)).query(Integer.class).single()).as("the replaced lease records nothing").isZero();
    }

    @Test
    void aReplacedLeaseCannotTouchTheScheduleOfItsSuccessor() {
        UUID id = approve("ORDER-001",pg);
        pass(Duration.ofSeconds(91));
        var successor = new ArrayList<LookupRecovery.Job>();
        pg.onLookup = a -> {
            pass(Duration.ofSeconds(121));
            successor.add(recovery.claim().orElseThrow());
            throw new Uncertain(Issue.NOT_FOUND);
        };
        recovery.poll();
        assertThat(db.sql("SELECT lease FROM payment_v1.lookups").query(UUID.class).single())
                .isEqualTo(successor.get(0).lease());
        assertThat(seen()).isEmpty();
        pg.onLookup = pg::done;
        recovery.look(successor.get(0));
        assertThat(state(id)).isEqualTo("PAID");
        assertThat(seen()).containsExactly("2 APPROVED");
    }

    @Test
    void aRowBeingClaimedElsewhereIsSkipped() throws Exception {
        approve("ORDER-001",pg);
        pass(Duration.ofSeconds(91));
        pg.onLookup = a -> { throw new Uncertain(Issue.NOT_FOUND); };
        recovery.poll();
        pass(Duration.ofSeconds(34));
        var pool = Executors.newSingleThreadExecutor();
        try (var other = lab.pg.getDatabase("jjs_v1_recoverer","jjs_payment_v1").getConnection()) {
            other.setAutoCommit(false);
            try (var claim = other.createStatement()) {
                claim.executeUpdate("""
                        UPDATE payment_v1.lookups SET lease=gen_random_uuid(),attempts=attempts+1,
                            due_at=now()+interval '120 seconds'
                        """);
            }
            var mine = pool.submit(recovery::claim);
            // A claim that waits for the lock instead would take the row again after this commit.
            for (int i=0; i<50 && !mine.isDone(); i++) Thread.sleep(100);
            other.commit();
            assertThat(mine.get()).isEmpty();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void suspensionDoesNotStopAnOpenPayment() {
        UUID id = approve("ORDER-001",pg);
        pass(Duration.ofSeconds(91));
        db.sql("UPDATE payment_v1.projects SET enabled=false").update();
        try {
            recovery.poll();
        } finally {
            db.sql("UPDATE payment_v1.projects SET enabled=true").update();
        }
        assertThat(state(id)).isEqualTo("PAID");
    }

    @Test
    void oneUnreadableKeyDoesNotBlockTheOthers() {
        UUID broken = approve("ORDER-001",pg), healthy = approve("ORDER-002",pg);
        db.sql("UPDATE payment_v1.pg_keys SET sealed=set_byte(sealed,20,get_byte(sealed,20)#1) WHERE payment_id=?")
                .param(broken).update();
        pass(Duration.ofSeconds(91));
        recovery.poll();
        assertThat(state(broken)).isEqualTo("UNKNOWN");
        assertThat(state(healthy)).isEqualTo("PAID");
        assertThat(pg.lookups).hasSize(1);
        assertThat(seen()).containsExactlyInAnyOrder("1 UNAVAILABLE","1 APPROVED");
    }

    @Test
    void aRateLimitEndsTheRound() {
        approve("ORDER-001",pg);
        approve("ORDER-002",pg);
        pg.onLookup = a -> { throw new Uncertain(Issue.PG_RATE_LIMITED); };
        pass(Duration.ofSeconds(91));
        recovery.poll();
        assertThat(pg.lookups).hasSize(1);
        recovery.poll();
        assertThat(pg.lookups).hasSize(2).doesNotHaveDuplicates();
    }

    @Test
    void failedResultStorageRollsBackAndIsTriedAgain() {
        UUID id = approve("ORDER-001",pg);
        pass(Duration.ofSeconds(91));
        db.sql("REVOKE INSERT (event_id) ON payment_v1.result_outbox FROM jjs_v1_recoverer").update();
        try {
            recovery.poll();
        } finally {
            db.sql("GRANT INSERT (event_id) ON payment_v1.result_outbox TO jjs_v1_recoverer").update();
        }
        assertThat(state(id)).isEqualTo("UNKNOWN");
        assertThat(events()).isEmpty();
        assertThat(seen()).containsExactly("1 UNAVAILABLE");
        pass(Duration.ofSeconds(34));
        recovery.poll();
        assertThat(state(id)).isEqualTo("PAID");
        assertThat(events()).hasSize(1);
        assertThat(pg.writes).hasSize(1);
    }

    @Test
    void anotherProvidersPaymentIsNeverLookedUp() {
        approve("ORDER-001",pg);
        pass(Duration.ofSeconds(91));
        db.sql("ALTER TABLE payment_v1.merchant_accounts DISABLE TRIGGER USER").update();
        db.sql("UPDATE payment_v1.merchant_accounts SET provider='TOSS'").update();
        try {
            recovery.poll();
        } finally {
            db.sql("UPDATE payment_v1.merchant_accounts SET provider='MOCK'").update();
            db.sql("ALTER TABLE payment_v1.merchant_accounts ENABLE TRIGGER USER").update();
        }
        assertThat(pg.lookups).isEmpty();
        assertThat(lab.count("lookups")).isZero();
    }

    @Test
    void theAccountCannotOpenAClaimOrChangeTheOrder() {
        pg.lose = false;
        approve("ORDER-001",pg);
        var account = lab.as("jjs_v1_recoverer");
        for (String sql : List.of("UPDATE payment_v1.payments SET amount=1",
                "UPDATE payment_v1.payments SET current_command_id=gen_random_uuid()",
                "UPDATE payment_v1.payments SET status='CANCELING',version=version+1",
                "INSERT INTO payment_v1.commands(command_id) VALUES (gen_random_uuid())",
                "SELECT count(*) FROM payment_v1.owners","SELECT key_digest FROM payment_v1.commands",
                "UPDATE payment_v1.pg_keys SET sealed=sealed","DELETE FROM payment_v1.lookup_history",
                "UPDATE payment_v1.lookup_history SET result_code='X'"))
            assertThatThrownBy(() -> account.sql(sql).update()).as(sql).isInstanceOf(DataAccessException.class);
    }

    @Test
    void recoveryNeedsTheApprovalSecrets() {
        lab.env.setProperty("payments.v1.approval.enabled","false");
        try {
            assertThatIllegalStateException().isThrownBy(() ->
                    new V1Database.RecoveryConfiguration().lookupRecovery(lab.env,lab.reads,pg));
        } finally {
            lab.env.setProperty("payments.v1.approval.enabled","true");
        }
        assertThat(new V1Database.RecoveryConfiguration().lookupRecovery(lab.env,lab.reads,pg)).isNotNull();
    }
}
