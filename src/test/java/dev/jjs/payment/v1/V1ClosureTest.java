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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.*;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;

import static dev.jjs.payment.security.PaymentCaller.Purpose.*;
import static org.assertj.core.api.Assertions.*;

/** Closing by one operator on a real PostgreSQL. The system gathers and checks the evidence, never the operator. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class V1ClosureTest {
    private static final Runnable NOTHING = () -> {};

    /** A PG whose ledger a test can edit. Reads and writes are counted apart. */
    private final class Pg implements PaymentGateway {
        @Override public String provider() { return "MOCK"; }
        @Override public String browserKey() { return "mock-only"; }
        final Map<String,Result> book = new ConcurrentHashMap<>();
        final Set<UUID> ownCancellations = ConcurrentHashMap.newKeySet();
        final List<String> reads = Collections.synchronizedList(new ArrayList<>());
        final List<UUID> writes = Collections.synchronizedList(new ArrayList<>());
        volatile Set<String> unlisted = Set.of();
        volatile Issue keyIssue, orderIssue, listIssue;
        volatile boolean wrongAccount;
        volatile Runnable during = NOTHING;

        @Override public Result confirm(Approval a) {
            writes.add(a.operationId());
            var done = new Result(a.orderId(),a.paymentKey(),a.amount(),"KRW","DONE",a.amount(),null,null);
            book.put(a.paymentKey(),done);
            return done;
        }
        @Override public Result cancel(Cancellation c) {
            writes.add(c.operationId());
            throw new Uncertain(Issue.RESPONSE_LOST);
        }
        private void read(String kind) {
            assertThat(db.sql("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE usename IN ('jjs_v1_closer','jjs_v1_recoverer') AND state LIKE 'idle in transaction%'
                    """).query(Integer.class).single()).as("no transaction waits for the PG").isZero();
            reads.add(kind);
            during.run();
        }
        private Result found(Result entry, UUID operation) {
            if (entry==null || wrongAccount) throw new Uncertain(Issue.NOT_FOUND);
            return ownCancellations.contains(operation) ? new Result(entry.orderId(),entry.paymentKey(),entry.totalAmount(),
                    "KRW","CANCELED",0L,"DONE",entry.totalAmount()) : entry;
        }
        @Override public Result lookup(String key, UUID operation) {
            read("KEY");
            if (keyIssue!=null) throw new Uncertain(keyIssue);
            return found(book.get(key),operation);
        }
        @Override public Result lookupOrder(String order, UUID operation) {
            read("ORDER");
            if (orderIssue!=null) throw new Uncertain(orderIssue);
            return found(book.values().stream().filter(r -> r.orderId().equals(order)).findFirst().orElse(null),operation);
        }
        @Override public Set<String> orders(Instant from, Instant to, UUID operation) {
            read("LIST");
            assertThat(from).isBefore(to);
            if (listIssue!=null) throw new Uncertain(listIssue);
            return wrongAccount ? Set.of() : book.values().stream().map(Result::orderId)
                    .filter(order -> !unlisted.contains(order)).collect(Collectors.toSet());
        }
        void put(String order, String status, long amount, long balance) {
            book.put("key-"+order,new Result(pgOrder(order),"key-"+order,amount,"KRW",status,balance,null,null));
        }
    }

    private static final PaymentGateway STOPPED = new PaymentGateway() {
            @Override public String provider() { return "MOCK"; }
            @Override public String browserKey() { return "mock-only"; }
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
    private ClosureStore closures;
    private Pg pg;

    @BeforeAll
    void setup() throws Exception {
        lab = new V1Lab();
        db = lab.db;
        V1AccessTest.apply(lab.pg.getDatabase("jjs_v1_owner","jjs_payment_v1"),"/v1-operators.sql");
        lab.env.setProperty("payments.v1.approval.enabled","true");
        lab.env.setProperty("payments.v1.recovery.enabled","true");
        lab.env.setProperty("payments.v1.security.operator-acr","mfa");
        var config = new V1Database();
        creation = new V1Creation(config.creationStore(lab.env,lab.reads),lab.orders);
        approvals = config.approvalStore(lab.env,lab.reads);
        cancellations = config.cancellationStore(lab.env,lab.reads);
        closures = config.closureStore(lab.env,lab.reads);
        logs.start();
        logger().addAppender(logs);
    }

    private static Logger logger() { return (Logger)LoggerFactory.getLogger("dev.jjs.payment.v1"); }

    @AfterAll
    void close() throws Exception {
        logger().detachAppender(logs);
        if (lab!=null) lab.close();
    }

    @BeforeEach
    void empty() {
        lab.reset();
        db.sql("UPDATE payment_v1.merchant_accounts SET credential_ref='vault-ref'").update();
        db.sql("UPDATE payment_v1.operators SET enabled=true").update();
        pg = new Pg();
        logs.list.clear();
    }

    @AfterEach
    void noSecretInLogs() {
        assertThat(logs.list).noneMatch(e -> e.getFormattedMessage().contains("key-ORDER") || e.getFormattedMessage().contains("synthetic"));
    }

    // Callers

    private static PaymentCaller customer() {
        var c = V1AccessTest.GAME;
        return new PaymentCaller(c.project(),c.issuer(),c.client(),c.subject(),CUSTOMER,Instant.now().minusSeconds(5));
    }

    private static PaymentCaller operator(String project, String subject, Instant login) {
        return new PaymentCaller(project,V1AccessTest.ISSUER,project.toLowerCase()+"-operator",subject,OPERATOR,login);
    }

    private static PaymentCaller admin() { return operator("GAME","game-admin",Instant.now().minusSeconds(5)); }

    private static MockHttpServletRequest request(String body) {
        var request = new MockHttpServletRequest("POST","/v1/payments");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        request.setContentType("application/json");
        request.addHeader("Idempotency-Key",UUID.randomUUID().toString());
        return request;
    }

    private ResponseEntity<?> close(PaymentCaller caller, Object command, String body) {
        return new V1Closure(closures,pg,Duration.ofMinutes(5)).close(caller,command.toString(),request(body),UUID.randomUUID());
    }

    private ResponseEntity<?> close(UUID command) { return close(admin(),command,"{\"reasonCode\":\"ALERT_REVIEW\"}"); }

    private static String told(ResponseEntity<?> reply) {
        return reply.getStatusCode().value()+" "+(reply.getBody() instanceof V1Reads.Error e ? e.code()
                : ((V1Closure.Closing)reply.getBody()).status()+(((V1Closure.Closing)reply.getBody()).closedByOperator() ? " closed" : ""));
    }

    // Payments

    private V1Approval approval(PaymentGateway gateway) {
        return new V1Approval(approvals,lab.orders,gateway,Duration.ofMinutes(10),Duration.ofSeconds(90));
    }

    private LookupRecovery recovery(boolean resend) {
        return new LookupRecovery(new ApprovalStore(lab.pg.getDatabase("jjs_v1_recoverer","jjs_payment_v1"),
                lab.env.getProperty("payments.v1.approval.digest-secret"),lab.env.getProperty("payments.v1.approval.key-secret")),
                pg,Duration.ofSeconds(90),resend);
    }

    private void work() { recovery(false).poll(); }

    private UUID approve(String order, PaymentGateway gateway) {
        UUID id = ((V1Store.Snapshot)creation.create(customer(),request("""
                {"externalOrderId":"%s","memberRef":"member-GAME","reservationVersion":1,"amount":10000,"currency":"KRW"}
                """.formatted(order)),UUID.randomUUID()).getBody()).paymentId();
        var attempt = (ApprovalStore.Attempt)approval(gateway).attempt(customer(),id.toString(),new MockHttpServletRequest(),
                UUID.randomUUID()).getBody();
        var body = "{\"attemptId\":\"%s\",\"pgOrderId\":\"%s\",\"paymentKey\":\"key-%s\",\"amount\":10000}"
                .formatted(attempt.attemptId(),attempt.pgOrderId(),order);
        ended(() -> approval(gateway).confirm(customer(),id.toString(),request(body),UUID.randomUUID()));
        return id;
    }

    /** An approval whose process ended before the PG was called, next to an ordinary one the PG knows. */
    private UUID lost() {
        approve("ORDER-000",pg);
        UUID id = approve("ORDER-001",STOPPED);
        pg.writes.clear();
        assertThat(state(id)).isEqualTo("CONFIRMING");
        return command(id);
    }

    private UUID lostCancellation() {
        UUID id = approve("ORDER-001",pg);
        pg.writes.clear();
        ended(() -> new V1Cancellation(cancellations,lab.orders,STOPPED,Duration.ofMinutes(5))
                .cancel(customer(),id.toString(),request("{\"cancelReason\":\"synthetic\"}"),UUID.randomUUID()));
        assertThat(state(id)).isEqualTo("CANCELING");
        return command(id);
    }

    private static void ended(Runnable call) {
        try {
            call.run();
        } catch (StackOverflowError stopped) {
            assertThat(stopped).hasMessage("process ended");
        }
    }

    /** Moves everything recorded about open work into the past. */
    private void pass(Duration time) {
        db.sql("ALTER TABLE payment_v1.commands DISABLE TRIGGER USER").update();
        db.sql("UPDATE payment_v1.commands SET started_at=started_at-make_interval(secs => ?) WHERE finished_at IS NULL")
                .param(time.toSeconds()).update();
        db.sql("ALTER TABLE payment_v1.commands ENABLE TRIGGER USER").update();
        for (String column : List.of("lookups SET due_at","lookup_history SET recorded_at","closure_rechecks SET due_at",
                "payment_history SET recorded_at"))
            db.sql("UPDATE payment_v1."+column+"="+column.substring(column.lastIndexOf(' '))+"-make_interval(secs => ?)")
                    .param(time.toSeconds()).update();
        db.sql("UPDATE payment_v1.closure_checks SET began_at=began_at-make_interval(secs => ?),recorded_at=recorded_at-make_interval(secs => ?)")
                .params(time.toSeconds(),time.toSeconds()).update();
    }

    private UUID command(UUID payment) {
        return db.sql("SELECT current_command_id FROM payment_v1.payments WHERE payment_id=?").param(payment).query(UUID.class).single();
    }

    private String pgOrder(String order) {
        return db.sql("SELECT pg_order_id FROM payment_v1.payments WHERE external_order_id=?").param(order).query(String.class).single();
    }

    private String state(UUID payment) {
        return db.sql("SELECT status FROM payment_v1.payments WHERE payment_id=?").param(payment).query(String.class).single();
    }

    private String status(UUID command) {
        return db.sql("SELECT p.status FROM payment_v1.payments p JOIN payment_v1.commands b USING(payment_id) WHERE b.command_id=?")
                .param(command).query(String.class).single();
    }

    private List<String> events(UUID command) {
        return db.sql("SELECT event_type FROM payment_v1.result_outbox WHERE command_id=?").param(command).query(String.class).list();
    }

    private void unresolved(UUID command) {
        assertThat(status(command)).isIn("CONFIRMING","CANCELING","UNKNOWN");
        assertThat(events(command)).isEmpty();
        assertThat(lab.count("closures")).isZero();
        assertThat(lab.count("closure_rechecks")).isZero();
        assertThat(pg.writes).isEmpty();
    }

    private long alerts(String text) {
        return logs.list.stream().filter(e -> e.getLevel()==ch.qos.logback.classic.Level.WARN)
                .filter(e -> e.getFormattedMessage().contains(text)).count();
    }

    private static final Duration LONG = Duration.ofMinutes(41);
    private static final Duration GAP = Duration.ofSeconds(301);

    /** Two complete checks, far enough apart. */
    private void closed(UUID command) {
        pass(LONG);
        assertThat(told(close(command))).isEqualTo("202 "+status(command));
        pass(GAP);
        assertThat(told(close(command))).isEqualTo("200 FAILED closed");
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

    // Approvals

    @Test
    void anApprovalThePgNeverSawIsClosedAfterTwoCompleteChecks() {
        UUID command = lost();
        pass(LONG);
        work();
        pg.reads.clear();
        var first = close(command);
        assertThat(told(first)).isEqualTo("202 UNKNOWN");
        assertThat(first.getHeaders().getFirst("Retry-After")).isEqualTo("300");
        assertThat(pg.reads).containsExactly("KEY","ORDER","KEY","ORDER","LIST");
        unresolved(command);

        pass(Duration.ofSeconds(280));
        var early = close(command);
        assertThat(told(early)).isEqualTo("202 UNKNOWN");
        assertThat(Integer.parseInt(early.getHeaders().getFirst("Retry-After"))).isBetween(1,20);
        assertThat(pg.reads).as("asking again too soon costs the PG nothing").hasSize(5);
        unresolved(command);

        pass(Duration.ofSeconds(21));
        assertThat(told(close(command))).isEqualTo("200 FAILED closed");
        assertThat(pg.reads).hasSize(10);
        assertThat(pg.writes).isEmpty();
        assertThat(status(command)).isEqualTo("FAILED");
        assertThat(events(command)).containsExactly("PAYMENT_CONFIRM_REJECTED");
        assertThat(db.sql("SELECT result_code FROM payment_v1.payment_history WHERE command_id=? AND next_status='FAILED'")
                .param(command).query(String.class).single()).isEqualTo("CLOSED_NOT_FOUND");
        assertThat(db.sql("SELECT outcome||' '||reason_code||' '||subject||' '||check_number FROM payment_v1.closures")
                .query(String.class).single()).isEqualTo("FAILED ALERT_REVIEW game-admin 2");
        assertThat(alerts("closed by an operator")).isOne();

        assertThat(told(close(command))).as("asking again returns the stored result").isEqualTo("200 FAILED closed");
        assertThat(pg.reads).hasSize(10);
        assertThat(events(command)).hasSize(1);
        assertThat(alerts("closed by an operator")).isOne();
    }

    @Test
    void nothingIsAskedOrClosedWithinFortyMinutes() {
        UUID command = lost();
        pass(Duration.ofMinutes(39));
        assertThat(told(close(command))).isEqualTo("409 TOO_EARLY");
        assertThat(pg.reads).isEmpty();
        assertThat(lab.count("closure_checks")).isZero();
        unresolved(command);
        pass(Duration.ofMinutes(2));
        assertThat(told(close(command))).isEqualTo("202 CONFIRMING");
    }

    @Test
    void aWrongAccountFindsNothingAndClosesNothing() {
        UUID command = lost();
        pass(LONG);
        pg.wrongAccount = true;
        for (int i=0; i<3; i++) {
            assertThat(told(close(command))).isEqualTo("409 REFERENCE_FAILED");
            pass(GAP);
        }
        unresolved(command);
        pg.wrongAccount = false;
        assertThat(told(close(command))).as("failed checks do not count as the first").isEqualTo("202 CONFIRMING");
        unresolved(command);
    }

    @Test
    void withoutAKnownPaymentOfTheSameMerchantAndKeyNothingIsClosed() {
        approve("ORDER-001",STOPPED);
        UUID command = db.sql("SELECT command_id FROM payment_v1.commands WHERE action='CONFIRM'").query(UUID.class).single();
        pass(LONG);
        assertThat(told(close(command))).isEqualTo("409 REFERENCE_FAILED");
        // A payment approved under another key proves nothing about this one.
        db.sql("UPDATE payment_v1.merchant_accounts SET credential_ref='other-ref'").update();
        approve("ORDER-002",pg);
        pg.writes.clear();
        db.sql("UPDATE payment_v1.merchant_accounts SET credential_ref='vault-ref'").update();
        assertThat(told(close(command))).isEqualTo("409 REFERENCE_FAILED");
        unresolved(command);
    }

    @Test
    void anIncompleteTransactionListProvesNothing() {
        UUID command = lost();
        pass(LONG);
        pg.unlisted = Set.of(pgOrder("ORDER-000"));
        assertThat(told(close(command))).isEqualTo("409 REFERENCE_FAILED");
        pg.unlisted = Set.of();
        pg.listIssue = Issue.UNAVAILABLE;
        assertThat(told(close(command))).isEqualTo("503 UNAVAILABLE");
        pg.listIssue = null;
        pg.orderIssue = Issue.PG_TIMEOUT;
        assertThat(told(close(command))).isEqualTo("503 UNAVAILABLE");
        unresolved(command);
    }

    @Test
    void anOrderThePgKnowsUnderAnotherKeyIsNeverClosed() {
        for (String elsewhere : List.of("ORDER","LIST","KEY")) {
            empty();
            UUID command = lost();
            pass(LONG);
            var other = new PaymentGateway.Result(pgOrder("ORDER-001"),"other-key",10000,"KRW","DONE",10000L,null,null);
            pg.book.put("other-key",other);
            if (elsewhere.equals("KEY")) pg.put("ORDER-001","CANCELED",10000,0);
            if (elsewhere.equals("LIST")) pg.orderIssue = Issue.NOT_FOUND;
            // With LIST even the known payment is not found by order, so that check fails first.
            assertThat(told(close(command))).as(elsewhere).isEqualTo(elsewhere.equals("LIST") ? "409 REFERENCE_FAILED" : "409 NOT_CLOSABLE");
            pg.orderIssue = null;
            assertThat(told(close(command))).as(elsewhere).isEqualTo("409 NOT_CLOSABLE");
            int asked = pg.reads.size();
            pg.book.remove("other-key");
            pg.book.remove("key-ORDER-001");
            pass(GAP);
            assertThat(told(close(command))).as(elsewhere+" was seen once").isEqualTo("409 NOT_CLOSABLE");
            assertThat(pg.reads).hasSize(asked);
            unresolved(command);
        }
    }

    @Test
    void anOrderOnlyInTheTransactionListIsNotClosed() {
        UUID command = lost();
        pass(LONG);
        String order = pgOrder("ORDER-001");
        var listed = new PaymentGateway.Result(order,"other-key",10000,"KRW","DONE",10000L,null,null);
        pg.during = () -> {
            if (pg.reads.get(pg.reads.size()-1).equals("LIST")) pg.book.put("other-key",listed);
        };
        assertThat(told(close(command))).isEqualTo("409 NOT_CLOSABLE");
        unresolved(command);
    }

    @Test
    void aCheckInBetweenThatFailsStartsTheWaitAgain() {
        UUID command = lost();
        pass(LONG);
        assertThat(told(close(command))).isEqualTo("202 CONFIRMING");
        pass(GAP);
        pg.keyIssue = Issue.PG_TIMEOUT;
        assertThat(told(close(command))).isEqualTo("503 UNAVAILABLE");
        pg.keyIssue = null;
        assertThat(told(close(command))).isEqualTo("202 CONFIRMING");
        unresolved(command);
        pass(GAP);
        assertThat(told(close(command))).isEqualTo("200 FAILED closed");
    }

    @Test
    void whatTheAutomaticLookupSawCountsToo() {
        UUID command = lost();
        pass(LONG);
        assertThat(told(close(command))).isEqualTo("202 CONFIRMING");
        pg.put("ORDER-001","IN_PROGRESS",10000,10000);
        work();
        pg.book.remove("key-ORDER-001");
        pass(GAP);
        assertThat(told(close(command))).as("the PG knew it after the first check").isEqualTo("202 UNKNOWN");
        unresolved(command);
        pass(GAP);
        assertThat(told(close(command))).isEqualTo("200 FAILED closed");

        empty();
        command = lost();
        pass(LONG);
        pg.put("ORDER-001","DONE",9999,9999);
        work();
        pg.book.remove("key-ORDER-001");
        pg.reads.clear();
        assertThat(told(close(command))).as("a mismatch is for the PG to explain").isEqualTo("409 NOT_CLOSABLE");
        assertThat(pg.reads).isEmpty();
        unresolved(command);
    }

    @Test
    void anApprovalFoundByTheSecondCheckIsSettledAsPaid() {
        UUID command = lost();
        pass(LONG);
        work();
        assertThat(told(close(command))).isEqualTo("202 UNKNOWN");
        pass(GAP);
        pg.put("ORDER-001","DONE",10000,10000);
        db.sql("UPDATE payment_v1.lookups SET due_at=now()+interval '6 hours'").update();
        work();
        assertThat(told(close(command))).isEqualTo("409 RESULT_AVAILABLE");
        unresolved(command);
        work();
        assertThat(status(command)).as("settled at once, not at the next planned lookup").isEqualTo("PAID");
        assertThat(events(command)).containsExactly("PAYMENT_APPROVED");
        assertThat(told(close(command))).isEqualTo("200 PAID");
        assertThat(lab.count("closures")).isZero();
    }

    @Test
    void anotherOrUnknownPgKeyClosesNothing() {
        UUID command = lost();
        pass(LONG);
        assertThat(told(close(command))).isEqualTo("202 CONFIRMING");
        pass(GAP);
        db.sql("UPDATE payment_v1.merchant_accounts SET credential_ref='rotated-ref'").update();
        int asked = pg.reads.size();
        assertThat(told(close(command))).isEqualTo("409 CREDENTIAL_CHANGED");
        assertThat(pg.reads).hasSize(asked);
        db.sql("UPDATE payment_v1.merchant_accounts SET credential_ref='vault-ref'").update();
        pg.during = () -> db.sql("UPDATE payment_v1.merchant_accounts SET credential_ref='rotated-ref'").update();
        assertThat(told(close(command))).as("rotated while the PG was asked").isEqualTo("409 STATE_CONFLICT");
        pg.during = NOTHING;
        db.sql("UPDATE payment_v1.merchant_accounts SET credential_ref='vault-ref'").update();
        unresolved(command);

        // Claimed before V12, so nobody knows which key it was claimed with.
        db.sql("ALTER TABLE payment_v1.commands DISABLE TRIGGER USER").update();
        db.sql("UPDATE payment_v1.commands SET credential_ref=NULL WHERE command_id=?").param(command).update();
        db.sql("ALTER TABLE payment_v1.commands ENABLE TRIGGER USER").update();
        assertThat(told(close(command))).isEqualTo("409 CREDENTIAL_CHANGED");
        unresolved(command);
    }

    // Who may close

    @Test
    void onlyAnAssignedOperatorWithARecentLoginMayClose() {
        UUID command = lost();
        pass(LONG);
        String body = "{\"reasonCode\":\"ALERT_REVIEW\"}";
        var now = Instant.now();
        db.sql("INSERT INTO payment_v1.operators(project_id,issuer,subject,enabled) VALUES ('GAME',?,'former-admin',false) ON CONFLICT DO NOTHING")
                .param(V1AccessTest.ISSUER).update();
        assertThat(told(close(operator("GAME","stranger",now),command,body))).isEqualTo("403 FORBIDDEN");
        assertThat(told(close(operator("GAME","former-admin",now),command,body))).isEqualTo("403 FORBIDDEN");
        assertThat(told(close(operator("GAME","shop-admin",now),command,body))).isEqualTo("403 FORBIDDEN");
        assertThat(told(close(operator("SHOP","shop-admin",now),command,body))).as("another project's payment").isEqualTo("404 NOT_FOUND");
        assertThat(told(close(operator("SHOP","shop-admin",now),UUID.randomUUID(),body))).isEqualTo("404 NOT_FOUND");
        for (Instant login : new Instant[]{null,now.minusSeconds(301),now.plusSeconds(60)})
            assertThat(told(close(operator("GAME","game-admin",login),command,body))).isEqualTo("403 REAUTHENTICATION_REQUIRED");
        assertThat(told(close(customer(),command,body))).isEqualTo("403 FORBIDDEN");
        var worker = V1AccessTest.JOB;
        assertThat(told(close(new PaymentCaller("GAME",worker.issuer(),worker.client(),worker.subject(),WORKER,now),command,body)))
                .isEqualTo("403 FORBIDDEN");
        // Nor is a token accepted for another purpose, even if the registry would let this person through.
        assertThat(told(close(new PaymentCaller("GAME",worker.issuer(),"game-operator","game-admin",CUSTOMER,now),command,body)))
                .isEqualTo("403 FORBIDDEN");
        // An operator identity presented through the customers' client is not one.
        assertThat(told(close(new PaymentCaller("GAME",worker.issuer(),"game-web","game-admin",OPERATOR,now),command,body)))
                .isEqualTo("403 FORBIDDEN");
        assertThat(pg.reads).isEmpty();
        assertThat(lab.count("closure_checks")).isZero();
        unresolved(command);
    }

    @Test
    void anOperatorRemovedDuringTheCheckClosesNothing() {
        UUID command = lost();
        pass(LONG);
        close(command);
        pass(GAP);
        pg.during = () -> db.sql("UPDATE payment_v1.operators SET enabled=false").update();
        assertThat(told(close(command))).isEqualTo("403 FORBIDDEN");
        unresolved(command);
    }

    @Test
    void malformedOrForeignRequestsAskNothing() {
        UUID command = lost();
        pass(LONG);
        for (String body : List.of("","{}","[]","{\"reasonCode\":1}","{\"reasonCode\":\"BECAUSE\"}",
                "{\"reasonCode\":\"ALERT_REVIEW\",\"status\":\"PAID\"}"))
            assertThat(told(close(admin(),command,body))).as(body).isEqualTo("400 INVALID_REQUEST");
        assertThat(told(close(admin(),"not-a-uuid","{\"reasonCode\":\"ALERT_REVIEW\"}"))).isEqualTo("400 INVALID_REQUEST");
        UUID created = db.sql("SELECT command_id FROM payment_v1.commands WHERE action='CREATE' LIMIT 1").query(UUID.class).single();
        assertThat(told(close(created))).isEqualTo("404 NOT_FOUND");
        db.sql("ALTER TABLE payment_v1.merchant_accounts DISABLE TRIGGER USER").update();
        db.sql("UPDATE payment_v1.merchant_accounts SET provider='TOSS'").update();
        try {
            assertThat(told(close(command))).as("only the mock is connected").isEqualTo("503 UNAVAILABLE");
        } finally {
            db.sql("UPDATE payment_v1.merchant_accounts SET provider='MOCK'").update();
            db.sql("ALTER TABLE payment_v1.merchant_accounts ENABLE TRIGGER USER").update();
        }
        assertThat(pg.reads).isEmpty();
        unresolved(command);
    }

    // Races and failures

    @Test
    void aPaymentThatChangedDuringTheCheckIsNotClosed() {
        UUID command = lost();
        UUID payment = db.sql("SELECT payment_id FROM payment_v1.commands WHERE command_id=?").param(command).query(UUID.class).single();
        pass(LONG);
        assertThat(told(close(command))).isEqualTo("202 CONFIRMING");
        pass(GAP);
        pg.during = () -> {
            pg.during = NOTHING;
            approval(pg).reconcile(customer(),payment.toString(),new MockHttpServletRequest(),UUID.randomUUID());
        };
        assertThat(told(close(command))).isEqualTo("409 STATE_CONFLICT");
        unresolved(command);
        assertThat(status(command)).isEqualTo("UNKNOWN");
    }

    @Test
    void operatorsCustomerAndWorkerTogetherSettleOnce() throws Exception {
        for (int round=0; round<8; round++) {
            empty();
            UUID command = lost();
            UUID payment = db.sql("SELECT payment_id FROM payment_v1.commands WHERE command_id=?").param(command).query(UUID.class).single();
            pass(LONG);
            work();
            assertThat(told(close(command))).isEqualTo("202 UNKNOWN");
            pass(Duration.ofHours(7));
            boolean found = round%2==1;
            if (found) pg.put("ORDER-001","DONE",10000,10000);
            var replies = Collections.synchronizedList(new ArrayList<String>());
            together(() -> replies.add(told(close(command))),() -> replies.add(told(close(command))),this::work,
                    () -> approval(pg).reconcile(customer(),payment.toString(),new MockHttpServletRequest(),UUID.randomUUID()));
            // Whoever lost may be told to look again, but never something else.
            assertThat(replies).allMatch(r -> List.of("200 FAILED closed","200 PAID","409 STATE_CONFLICT","409 RESULT_AVAILABLE").contains(r));
            if (!found && status(command).equals("UNKNOWN")) {
                pass(GAP);
                close(command);
                pass(GAP);
                close(command);
            }
            assertThat(status(command)).isEqualTo(found ? "PAID" : "FAILED");
            assertThat(events(command)).hasSize(1);
            assertThat(lab.count("closures")).isEqualTo(found ? 0 : 1);
            assertThat(lab.count("contradictions")).isZero();
            assertThat(pg.writes).isEmpty();
        }
    }

    @Test
    void aFailedEventRollsTheWholeClosureBack() {
        UUID command = lost();
        pass(LONG);
        close(command);
        pass(GAP);
        int history = lab.count("payment_history");
        db.sql("REVOKE INSERT (event_id) ON payment_v1.result_outbox FROM jjs_v1_closer").update();
        try {
            assertThat(told(close(command))).isEqualTo("503 UNAVAILABLE");
        } finally {
            db.sql("GRANT INSERT (event_id) ON payment_v1.result_outbox TO jjs_v1_closer").update();
        }
        unresolved(command);
        assertThat(lab.count("payment_history")).isEqualTo(history);
        assertThat(alerts("closed by an operator")).isZero();
        pass(GAP);
        assertThat(told(close(command))).isEqualTo("200 FAILED closed");
    }

    // After closing

    @Test
    void aStoppedServerThatWakesUpAndIsRefusedChangesNothing() {
        UUID command = lost();
        var op = operation(command);
        closed(command);
        for (var verdict : List.of(new PaymentGateway.Verdict("UNKNOWN","PG_REJECTED"),new PaymentGateway.Verdict("FAILED","EXPIRED")))
            approvals.finish(op,verdict,UUID.randomUUID());
        assertThat(status(command)).isEqualTo("FAILED");
        assertThat(events(command)).hasSize(1);
        assertThat(lab.count("contradictions")).isZero();
    }

    private ApprovalStore.Operation operation(UUID command) {
        return db.sql("SELECT project_id,payment_id,pg_order_id,version FROM payment_v1.payments WHERE current_command_id=?").param(command)
                .query((r,n) -> new ApprovalStore.Operation(r.getString(1),r.getObject(2,UUID.class),command,r.getLong(4),
                        r.getString(3),"key-ORDER-001",10000,"CONFIRM")).single();
    }

    @Test
    void anApprovalSeenAfterClosingRaisesOneAlertAndChangesNothing() {
        UUID command = lost();
        var op = operation(command);
        closed(command);
        approvals.finish(op,new PaymentGateway.Verdict("PAID","APPROVED"),UUID.randomUUID());
        approvals.finish(op,new PaymentGateway.Verdict("PAID","APPROVED"),UUID.randomUUID());
        assertThat(lab.count("contradictions")).as("known at once, not only after the recheck").isOne();
        assertThat(alerts("contradicts")).isOne();
        pg.put("ORDER-001","DONE",10000,10000);
        pass(Duration.ofHours(25));
        work();
        assertThat(status(command)).isEqualTo("FAILED");
        assertThat(events(command)).containsExactly("PAYMENT_CONFIRM_REJECTED");
        assertThat(db.sql("SELECT stored_status||' '||seen_code FROM payment_v1.contradictions").query(String.class).single())
                .isEqualTo("FAILED APPROVED");
        assertThat(alerts("contradicts")).isOne();
        assertThat(pg.writes).as("whether to refund is for a person to decide").isEmpty();
    }

    @Test
    void theRecheckRunsOnceAfterADay() throws Exception {
        UUID command = lost();
        closed(command);
        pg.reads.clear();
        pass(Duration.ofHours(23));
        work();
        assertThat(pg.reads).isEmpty();
        pass(Duration.ofHours(2));
        together(this::work,this::work,this::work,this::work);
        assertThat(pg.reads).containsExactly("KEY","ORDER","KEY","ORDER","LIST");
        assertThat(db.sql("SELECT attempts||' '||result_code FROM payment_v1.closure_rechecks WHERE finished_at IS NOT NULL")
                .query(String.class).single()).isEqualTo("1 NOT_FOUND");
        pass(Duration.ofDays(3));
        work();
        assertThat(pg.reads).hasSize(5);
        assertThat(lab.count("contradictions")).isZero();
        assertThat(status(command)).isEqualTo("FAILED");
    }

    @Test
    void theRecheckFindsMoneyThatMoved() {
        for (String found : List.of("DONE","CANCELED","PARTIAL_CANCELED","OTHER_KEY")) {
            empty();
            UUID command = lost();
            closed(command);
            if (found.equals("OTHER_KEY")) pg.book.put("other-key",
                    new PaymentGateway.Result(pgOrder("ORDER-001"),"other-key",10000,"KRW","DONE",10000L,null,null));
            else pg.put("ORDER-001",found,10000,found.equals("DONE") ? 10000 : 0);
            pass(Duration.ofHours(25));
            work();
            work();
            assertThat(lab.count("contradictions")).as(found).isOne();
            assertThat(alerts("contradicts")).as(found).isOne();
            assertThat(status(command)).isEqualTo("FAILED");
            assertThat(events(command)).hasSize(1);
        }
    }

    @Test
    void anUnansweredRecheckIsRepeatedAndReported() {
        UUID command = lost();
        closed(command);
        pass(Duration.ofHours(25));
        pg.wrongAccount = true;
        work();
        assertThat(db.sql("SELECT count(*) FROM payment_v1.closure_rechecks WHERE finished_at IS NULL").query(Integer.class).single())
                .as("finding nothing with a wrong key proves nothing").isOne();
        work();
        assertThat(db.sql("SELECT attempts FROM payment_v1.closure_rechecks").query(Integer.class).single()).isOne();
        pg.wrongAccount = false;
        pg.keyIssue = Issue.UNAVAILABLE;
        for (int i=0; i<4; i++) {
            pass(Duration.ofMinutes(61));
            work();
        }
        assertThat(alerts("still unanswered")).isOne();
        pg.keyIssue = null;
        pass(Duration.ofMinutes(61));
        work();
        assertThat(db.sql("SELECT attempts||' '||result_code FROM payment_v1.closure_rechecks WHERE finished_at IS NOT NULL")
                .query(String.class).single()).isEqualTo("6 NOT_FOUND");
        assertThat(lab.count("contradictions")).isZero();
        assertThat(status(command)).isEqualTo("FAILED");
    }

    // Cancellations

    @Test
    void aPaymentCanceledOutsideThisSystemIsClosedAsCanceled() {
        UUID command = lostCancellation();
        pg.put("ORDER-001","CANCELED",10000,0);
        pass(Duration.ofSeconds(91));
        for (int i=0; i<3; i++) {
            recovery(true).poll();
            pass(Duration.ofMinutes(4));
        }
        pg.reads.clear();
        assertThat(told(close(command))).isEqualTo("409 TOO_EARLY");
        assertThat(pg.reads).isEmpty();
        pass(Duration.ofMinutes(3));
        unresolved(command);
        assertThat(told(close(command))).isEqualTo("200 CANCELED closed");
        assertThat(pg.reads).containsExactly("KEY");
        assertThat(pg.writes).as("nothing was ever sent again").isEmpty();
        assertThat(events(command)).containsExactly("PAYMENT_CANCELED");
        assertThat(db.sql("SELECT count(*) FROM payment_v1.cancel_requests WHERE sealed_reason IS NOT NULL").query(Integer.class).single()).isZero();
        assertThat(db.sql("SELECT pg_status||' '||pg_amount||' '||pg_balance FROM payment_v1.closure_checks").query(String.class).single())
                .isEqualTo("CANCELED 10000 0");
        pass(Duration.ofHours(25));
        work();
        assertThat(lab.count("contradictions")).isZero();
        assertThat(db.sql("SELECT count(*) FROM payment_v1.closure_rechecks WHERE finished_at IS NOT NULL").query(Integer.class).single()).isOne();
    }

    @Test
    void aCancellationWithoutAFullRefundIsNeverClosed() {
        UUID command = lostCancellation();
        pass(LONG);
        var intact = pg.book.get("key-ORDER-001");
        String order = intact.orderId();
        var refused = new ArrayList<>(List.of(intact,
                new PaymentGateway.Result(order,"key-ORDER-001",10000,"KRW","PARTIAL_CANCELED",5000L,null,null),
                new PaymentGateway.Result(order,"key-ORDER-001",10000,"KRW","CANCELED",1L,null,null),
                new PaymentGateway.Result(order,"key-ORDER-001",9999,"KRW","CANCELED",0L,null,null),
                new PaymentGateway.Result("OTHER","key-ORDER-001",10000,"KRW","CANCELED",0L,null,null),
                new PaymentGateway.Result(order,"other-key",10000,"KRW","CANCELED",0L,null,null),
                new PaymentGateway.Result(order,"key-ORDER-001",10000,"USD","CANCELED",0L,null,null),
                new PaymentGateway.Result(order,"key-ORDER-001",10000,"KRW","CANCELED",0L,"DONE",9999L)));
        for (var entry : refused) {
            pg.book.put("key-ORDER-001",entry);
            assertThat(told(close(command))).as(entry.toString()).isEqualTo("409 NOT_CLOSABLE");
            pass(GAP);
            assertThat(told(close(command))).as(entry.toString()).isEqualTo("409 NOT_CLOSABLE");
        }
        pg.book.clear();
        assertThat(told(close(command))).isEqualTo("409 NOT_CLOSABLE");
        unresolved(command);
    }

    @Test
    void ownCancellationIsSettledByTheLookupNotByTheOperator() {
        UUID command = lostCancellation();
        pass(LONG);
        pg.ownCancellations.add(command);
        assertThat(told(close(command))).isEqualTo("409 RESULT_AVAILABLE");
        unresolved(command);
        work();
        assertThat(told(close(command))).isEqualTo("200 CANCELED");
        assertThat(events(command)).containsExactly("PAYMENT_CANCELED");
        assertThat(lab.count("closures")).isZero();
    }

    @Test
    void aRefundThatVanishedAfterClosingRaisesAnAlert() {
        UUID command = lostCancellation();
        var intact = pg.book.get("key-ORDER-001");
        pg.put("ORDER-001","CANCELED",10000,0);
        pass(LONG);
        assertThat(told(close(command))).isEqualTo("200 CANCELED closed");
        pg.book.put("key-ORDER-001",intact);
        pass(Duration.ofHours(25));
        work();
        assertThat(alerts("contradicts")).isOne();
        assertThat(status(command)).isEqualTo("CANCELED");
        assertThat(events(command)).hasSize(1);
    }

    // Storage

    @Test
    void theOperatorsAccountCanOnlyCloseWithARecord() {
        UUID command = lost();
        pass(LONG);
        close(command);
        var closer = lab.as("jjs_v1_closer");
        for (String outcome : List.of("FAILED","PAID"))
            assertThatThrownBy(() -> closer.sql("UPDATE payment_v1.commands SET status=?,finished_at=clock_timestamp() WHERE command_id=?")
                    .params(outcome,command).update()).as(outcome).hasStackTraceContaining("missing closure");
        String copy = "command_id,number,key_code,project_id,issuer,subject,trace_id,began_at";
        for (String sql : List.of(
                "UPDATE payment_v1.commands SET credential_ref='x'",
                "UPDATE payment_v1.payments SET amount=1","UPDATE payment_v1.payments SET owner_id=gen_random_uuid()",
                "UPDATE payment_v1.payments SET current_command_id=gen_random_uuid()",
                "INSERT INTO payment_v1.commands DEFAULT VALUES","INSERT INTO payment_v1.operators DEFAULT VALUES",
                "UPDATE payment_v1.operators SET enabled=true",
                "UPDATE payment_v1.closure_checks SET key_code='NOT_FOUND'","DELETE FROM payment_v1.closure_checks",
                "INSERT INTO payment_v1.closure_checks("+copy+",recorded_at) SELECT "+copy.replace("number","9")
                        +",recorded_at FROM payment_v1.closure_checks",
                "UPDATE payment_v1.closures SET reason_code='PG_INQUIRY'","DELETE FROM payment_v1.closures",
                "UPDATE payment_v1.closure_rechecks SET finished_at=now()","DELETE FROM payment_v1.contradictions",
                "DELETE FROM payment_v1.payment_history","SELECT subject FROM payment_v1.owners",
                "SELECT sealed_reason FROM payment_v1.cancel_requests"))
            assertThatThrownBy(() -> closer.sql(sql).update()).as(sql).hasStackTraceContaining("permission denied");
        var recoverer = lab.as("jjs_v1_recoverer");
        for (String sql : List.of("INSERT INTO payment_v1.closures DEFAULT VALUES","UPDATE payment_v1.closures SET reason_code='PG_INQUIRY'",
                "UPDATE payment_v1.contradictions SET seen_code='X'","INSERT INTO payment_v1.closure_checks DEFAULT VALUES"))
            assertThatThrownBy(() -> recoverer.sql(sql).update()).as(sql).hasStackTraceContaining("permission denied");
        unresolved(command);
    }

    @Test
    void evidenceHoldsNoKeyTokenOrCustomer() {
        UUID command = lost();
        closed(command);
        String rows = db.sql("SELECT coalesce(string_agg(c::text,'|'),'') FROM payment_v1.closure_checks c").query(String.class).single()
                + db.sql("SELECT string_agg(c::text,'|') FROM payment_v1.closures c").query(String.class).single();
        assertThat(rows).doesNotContain("key-ORDER").doesNotContain("person").doesNotContain("member-GAME").contains("game-admin");
    }

    @Test
    void closingNeedsRecoveryAndADeclaredMfaLevel() {
        var config = new V1Database();
        for (var change : Map.of("payments.v1.recovery.enabled","false","payments.v1.approval.enabled","false",
                "payments.v1.security.operator-acr","1").entrySet()) {
            String before = lab.env.getProperty(change.getKey());
            for (String bad : change.getKey().endsWith("acr") ? List.of("0","1"," ") : List.of(change.getValue())) {
                lab.env.setProperty(change.getKey(),bad);
                assertThatIllegalStateException().as(change.getKey()+"="+bad).isThrownBy(() -> config.closureStore(lab.env,lab.reads));
            }
            lab.env.setProperty(change.getKey(),before);
        }
    }
}
