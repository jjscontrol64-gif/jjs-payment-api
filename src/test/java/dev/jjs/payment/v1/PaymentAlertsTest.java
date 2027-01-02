package dev.jjs.payment.v1;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
import dev.jjs.payment.PaymentGateway;
import dev.jjs.payment.security.PaymentCaller;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.*;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static dev.jjs.payment.security.PaymentCaller.Purpose.CUSTOMER;
import static org.assertj.core.api.Assertions.*;

/** N01 to N27 of payment-alerts.md on a real PostgreSQL and a local fake receiver. Times are moved, never waited for. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PaymentAlertsTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final List<String> WATCHED = List.of("payments","commands","payment_history","result_outbox","deliveries",
            "delivery_history","lookups","lookup_history","cancel_requests","cancel_resends","closures","closure_checks",
            "closure_rechecks","contradictions","pg_keys","attempts");

    private static final class Pg implements PaymentGateway {
        @Override public String provider() { return "MOCK"; }
        @Override public String browserKey() { return "mock-only"; }
        final Map<String,Result> book = new ConcurrentHashMap<>();
        volatile boolean stopped;
        @Override public Result confirm(Approval a) {
            if (stopped) throw new StackOverflowError("process ended");
            var done = new Result(a.orderId(),a.paymentKey(),a.amount(),"KRW","DONE",a.amount(),null,null);
            book.put(a.paymentKey(),done);
            return done;
        }
        @Override public Result cancel(Cancellation c) { throw new StackOverflowError("process ended"); }
        @Override public Result lookup(String key, UUID operation) {
            if (!book.containsKey(key)) throw new Uncertain(Issue.NOT_FOUND);
            return book.get(key);
        }
    }

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final List<JsonNode> told = Collections.synchronizedList(new ArrayList<>());
    private final Deque<String> replies = new ArrayDeque<>();
    private volatile int signals;
    private HttpServer receiver;
    private String base;
    private V1Lab lab;
    private JdbcClient db;
    private V1Creation creation;
    private ApprovalStore approvals;
    private CancellationStore cancellations;
    private Pg pg;
    private PaymentAlerts alerts;

    @BeforeAll
    void setup() throws Exception {
        lab = new V1Lab();
        db = lab.db;
        V1AccessTest.apply(lab.pg.getDatabase("jjs_v1_owner","jjs_payment_v1"),"/v1-operators.sql");
        lab.env.setProperty("payments.v1.approval.enabled","true");
        var config = new V1Database();
        creation = new V1Creation(config.creationStore(lab.env,lab.reads),lab.orders);
        approvals = config.approvalStore(lab.env,lab.reads);
        cancellations = config.cancellationStore(lab.env,lab.reads);
        receiver = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"),0),0);
        receiver.setExecutor(Executors.newCachedThreadPool(task -> {
            var thread = new Thread(task);
            thread.setDaemon(true);
            return thread;
        }));
        receiver.createContext("/alerts/hidden-path",exchange -> {
            var body = JSON.readTree(exchange.getRequestBody().readAllBytes());
            String reply;
            synchronized (replies) { reply = replies.isEmpty() ? "200" : replies.poll(); }
            String[] parts = reply.split(" ");
            if (parts.length>1) exchange.getResponseHeaders().set("Retry-After",parts[1]);
            if (parts[0].equals("200") || parts[0].equals("LOST")) told.add(body);
            if (!parts[0].equals("LOST")) exchange.sendResponseHeaders(Integer.parseInt(parts[0]),-1);
            exchange.close();
        });
        receiver.createContext("/signal/hidden-path",exchange -> {
            signals++;
            exchange.sendResponseHeaders(204,-1);
            exchange.close();
        });
        receiver.start();
        base = "http://127.0.0.1:"+receiver.getAddress().getPort();
        logs.start();
        logger().addAppender(logs);
    }

    private static Logger logger() { return (Logger)LoggerFactory.getLogger("dev.jjs.payment.v1"); }

    @AfterAll
    void close() throws Exception {
        logger().detachAppender(logs);
        receiver.stop(0);
        lab.close();
    }

    @BeforeEach
    void empty() {
        lab.reset();
        db.sql("TRUNCATE payment_v1.alerts CASCADE").update();
        pg = new Pg();
        alerts = server();
        told.clear();
        replies.clear();
        signals = 0;
        logs.list.clear();
    }

    @AfterEach
    void noSecretInLogs() {
        assertThat(logs.list).noneMatch(e -> e.getFormattedMessage().matches("(?s).*(hidden-path|key-|ORDER-|synthetic|127[.]0).*")
                || e.getThrowableProxy()!=null);
    }

    private PaymentAlerts server() {
        return new PaymentAlerts(lab.pg.getDatabase("jjs_v1_alerter","jjs_payment_v1"),OrderReadVerifier.client(),"mock",
                base+"/alerts/hidden-path",base+"/signal/hidden-path");
    }

    private String payments() {
        return db.sql(WATCHED.stream().map(table -> "SELECT '"+table+" '||coalesce(md5(string_agg(t::text,'|' ORDER BY t::text)),'') "
                +"FROM payment_v1."+table+" t").collect(java.util.stream.Collectors.joining(" UNION ALL ")))
                .query(String.class).list().toString();
    }

    /** One round of a server. Whatever it does, nothing about a payment may change. */
    private List<JsonNode> round(PaymentAlerts server) {
        String before = payments();
        told.clear();
        server.round();
        assertThat(payments()).as("alerts never touch payments").isEqualTo(before);
        return List.copyOf(told);
    }

    private List<JsonNode> round() { return round(alerts); }

    private static String line(JsonNode n) {
        return n.path("notice").asString()+" "+n.path("situation").asString()+" "+n.path("level").asString()+" "
                +n.path("project").asString()+" "+n.path("count").asInt();
    }

    private List<String> lines() { return round().stream().map(PaymentAlertsTest::line).sorted().toList(); }

    // Payments

    private static PaymentCaller customer(String project) {
        var c = project.equals("GAME") ? V1AccessTest.GAME : V1AccessTest.SHOP;
        return new PaymentCaller(c.project(),c.issuer(),c.client(),c.subject(),CUSTOMER,Instant.now().minusSeconds(5));
    }

    private static MockHttpServletRequest request(String body) {
        var request = new MockHttpServletRequest("POST","/v1/payments");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        request.setContentType("application/json");
        request.addHeader("Idempotency-Key",UUID.randomUUID().toString());
        return request;
    }

    private static void ended(Runnable call) {
        try {
            call.run();
        } catch (StackOverflowError stopped) {
            assertThat(stopped).hasMessage("process ended");
        }
    }

    private UUID approve(String project, String order, boolean stopped) {
        pg.stopped = stopped;
        var service = new V1Approval(approvals,lab.orders,pg,Duration.ofMinutes(10),Duration.ofSeconds(90));
        UUID id = ((V1Store.Snapshot)creation.create(customer(project),request("""
                {"externalOrderId":"%s","memberRef":"member-%s","reservationVersion":1,"amount":10000,"currency":"KRW"}
                """.formatted(order,project)),UUID.randomUUID()).getBody()).paymentId();
        var attempt = (ApprovalStore.Attempt)service.attempt(customer(project),id.toString(),new MockHttpServletRequest(),
                UUID.randomUUID()).getBody();
        ended(() -> service.confirm(customer(project),id.toString(),request(
                "{\"attemptId\":\"%s\",\"pgOrderId\":\"%s\",\"paymentKey\":\"key-%s\",\"amount\":10000}"
                        .formatted(attempt.attemptId(),attempt.pgOrderId(),order)),UUID.randomUUID()));
        return id;
    }

    /** An approval whose process ended before the PG was called. */
    private UUID lost(String project, String order) { return command(approve(project,order,true)); }

    private UUID lostCancellation(String project, String order) {
        UUID id = approve(project,order,false);
        delivered(event(id));
        ended(() -> new V1Cancellation(cancellations,lab.orders,pg,Duration.ofMinutes(5))
                .cancel(customer(project),id.toString(),request("{\"cancelReason\":\"synthetic\"}"),UUID.randomUUID()));
        return command(id);
    }

    private UUID command(UUID payment) {
        return db.sql("SELECT current_command_id FROM payment_v1.payments WHERE payment_id=?").param(payment).query(UUID.class).single();
    }

    private UUID event(UUID payment) {
        return db.sql("SELECT event_id FROM payment_v1.result_outbox WHERE payment_id=? ORDER BY sequence DESC LIMIT 1")
                .param(payment).query(UUID.class).single();
    }

    private UUID paid(String project, String order) { return event(approve(project,order,false)); }

    private void delivery(UUID event, String state, int attempts) {
        db.sql("""
                INSERT INTO payment_v1.deliveries(event_id,state,attempts) VALUES (?,?,?)
                ON CONFLICT (event_id) DO UPDATE SET state=excluded.state,attempts=excluded.attempts
                """).params(event,state,attempts).update();
    }

    private void delivered(UUID event) { delivery(event,"DELIVERED",1); }

    private void recover() {
        new LookupRecovery(new ApprovalStore(lab.pg.getDatabase("jjs_v1_recoverer","jjs_payment_v1"),
                lab.env.getProperty("payments.v1.approval.digest-secret"),lab.env.getProperty("payments.v1.approval.key-secret")),
                pg,Duration.ofSeconds(90),false).poll();
    }

    /** Moves everything into the past, as if this much time had gone by. */
    private void later(Duration time) {
        db.sql("ALTER TABLE payment_v1.commands DISABLE TRIGGER USER").update();
        db.sql("UPDATE payment_v1.commands SET started_at=started_at-make_interval(secs => ?) WHERE finished_at IS NULL")
                .param(time.toSeconds()).update();
        db.sql("ALTER TABLE payment_v1.commands ENABLE TRIGGER USER").update();
        for (String column : List.of("result_outbox occurred_at","lookups due_at","closures closed_at","closure_rechecks due_at",
                "contradictions recorded_at","alerts opened_at","alerts noticed_at","alerts due_at","alerts sent_at",
                "alert_items acked_at","alert_items since")) {
            String[] c = column.split(" ");
            db.sql("UPDATE payment_v1."+c[0]+" SET "+c[1]+"="+c[1]+"-make_interval(secs => ?)").param(time.toSeconds()).update();
        }
    }

    private void later(int minutes) { later(Duration.ofMinutes(minutes)); }

    /** The script a person runs, unchanged except for psql's own placeholders. */
    private int acknowledge(long number, String reason) {
        try (var connection = lab.pg.getDatabase("jjs_v1_owner","jjs_payment_v1").getConnection();
             var statement = connection.createStatement()) {
            var script = Files.readString(Path.of("verification/acknowledge.sql"));
            int rows = 0;
            try (var result = statement.executeQuery(script.replace(":'number'","'"+number+"'").replace(":'reason'","'"+reason+"'"))) {
                while (result.next()) rows++;
            }
            return rows;
        } catch (java.io.IOException | java.sql.SQLException failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** Rows for a situation that would take days to build. Foreign keys are off for this connection only. */
    private void plant(String... statements) {
        try (var connection = lab.pg.getDatabase("postgres","jjs_payment_v1").getConnection();
             var statement = connection.createStatement()) {
            statement.execute("SET session_replication_role=replica");
            for (String sql : statements) statement.execute(sql);
        } catch (java.sql.SQLException failure) {
            throw new IllegalStateException(failure);
        }
    }

    // Detection

    @Test
    void n01_anApprovalIsReportedAfterFiftyMinutesAndACancellationAfterTwenty() {
        UUID approval = lost("GAME","ORDER-1");
        UUID cancellation = lostCancellation("SHOP","ORDER-2");
        later(19);
        recover();
        assertThat(round()).isEmpty();
        later(1);
        recover();
        var first = round();
        assertThat(first).extracting(PaymentAlertsTest::line).containsExactly("OPENED CANCELLATION_UNRESOLVED TODAY SHOP 1");
        assertThat(first.get(0).path("subjects").get(0).asString()).isEqualTo(cancellation.toString());
        later(29);
        recover();
        assertThat(round()).isEmpty();
        later(1);
        recover();
        var second = round();
        assertThat(second).extracting(PaymentAlertsTest::line).containsExactly("OPENED APPROVAL_UNRESOLVED TODAY GAME 1");
        assertThat(second.get(0).path("subjects").get(0).asString()).isEqualTo(approval.toString());
        assertThat(round()).isEmpty();
    }

    @Test
    void n02_anApprovalSettledByTheFortyMinuteLookupIsNotReported() {
        UUID id = approve("GAME","ORDER-1",true);
        later(41);
        String order = db.sql("SELECT pg_order_id FROM payment_v1.payments").query(String.class).single();
        pg.book.put("key-ORDER-1",new PaymentGateway.Result(order,"key-ORDER-1",10000L,"KRW","DONE",10000L,null,null));
        recover();
        delivered(event(id));
        later(20);
        assertThat(round()).isEmpty();
        assertThat(lab.count("alerts")).isZero();
        assertThat(signals).isOne();
    }

    @Test
    void n03_aDeliveryThatFailsOnceAndThenSucceedsIsNotReported() {
        UUID event = paid("GAME","ORDER-1");
        delivery(event,"READY",1);
        later(29);
        assertThat(round()).isEmpty();
        delivered(event);
        later(60);
        assertThat(round()).isEmpty();
        assertThat(lab.count("alerts")).isZero();
    }

    @Test
    void n04_undeliveredResultsAreGroupedByProject() {
        for (int i=0; i<3; i++) delivery(paid("GAME","ORDER-G"+i),"READY",6);
        for (int i=0; i<2; i++) delivery(paid("SHOP","ORDER-S"+i),"READY",6);
        later(30);
        assertThat(lines()).containsExactly("OPENED RESULT_UNDELIVERED URGENT GAME 3","OPENED RESULT_UNDELIVERED URGENT SHOP 2");
        assertThat(round()).isEmpty();
    }

    @Test
    void n05_aResultOfAProjectWithoutDeliveryIsReportedToo() {
        paid("GAME","ORDER-1");
        later(29);
        assertThat(round()).isEmpty();
        later(1);
        assertThat(lines()).containsExactly("OPENED RESULT_UNDELIVERED URGENT GAME 1");
        assertThat(lab.count("deliveries")).isZero();
    }

    @Test
    void n06_n07_quarantineChangesTheSameAlertAndOnlyDeliveryEndsIt() {
        UUID event = paid("GAME","ORDER-1");
        delivery(event,"READY",6);
        later(30);
        long number = round().get(0).path("number").asLong();
        delivery(event,"QUARANTINED",10);
        var worse = round();
        assertThat(worse).extracting(PaymentAlertsTest::line).containsExactly("CHANGED RESULT_UNDELIVERED URGENT GAME 1");
        assertThat(worse.get(0).path("number").asLong()).isEqualTo(number);
        assertThat(worse.get(0).path("quarantined").asInt()).isOne();
        assertThat(round()).isEmpty();
        delivery(event,"READY",0);
        assertThat(round()).as("sending again ends nothing").isEmpty();
        delivery(event,"QUARANTINED",1);
        assertThat(lines()).containsExactly("CHANGED RESULT_UNDELIVERED URGENT GAME 1");
        delivered(event);
        var over = round();
        assertThat(over).extracting(PaymentAlertsTest::line).containsExactly("RESOLVED RESULT_UNDELIVERED URGENT GAME 1");
        assertThat(over.get(0).path("number").asLong()).isEqualTo(number);
        assertThat(over.get(0).path("quarantined").asInt()).isZero();
        later(Duration.ofDays(8));
        assertThat(round()).isEmpty();
        assertThat(lab.count("alerts")).isOne();
    }

    @Test
    void n07_aYoungQuarantinedResultStaysOpenWhileItIsSentAgain() {
        UUID event = paid("GAME","ORDER-1");
        delivery(event,"QUARANTINED",1);
        assertThat(lines()).containsExactly("OPENED RESULT_UNDELIVERED URGENT GAME 1");
        delivery(event,"READY",0);
        assertThat(round()).isEmpty();
        delivered(event);
        assertThat(lines()).containsExactly("RESOLVED RESULT_UNDELIVERED URGENT GAME 1");
    }

    @Test
    void n08_n20_aContradictionIsRepeatedUntilAPersonHandledIt() {
        UUID command = command(approve("GAME","ORDER-1",false));
        delivered(event(db.sql("SELECT payment_id FROM payment_v1.payments").query(UUID.class).single()));
        String seen = "INSERT INTO payment_v1.contradictions(command_id,stored_status,seen_code,trace_id) "
                +"VALUES (?,'PAID','REJECTED',gen_random_uuid()) ON CONFLICT DO NOTHING";
        db.sql(seen).param(command).update();
        long number = round().get(0).path("number").asLong();
        db.sql(seen).param(command).update();
        assertThat(round()).isEmpty();
        later(240);
        assertThat(lines()).containsExactly("REPEATED RESULT_CONTRADICTED URGENT GAME 1");
        assertThat(acknowledge(number,"INVESTIGATING")).isOne();
        later(Duration.ofDays(6));
        assertThat(round()).isEmpty();
        assertThat(db.sql("SELECT ended_at IS NULL FROM payment_v1.alerts").query(Boolean.class).single()).isTrue();
        assertThat(acknowledge(number,"HANDLED")).isOne();
        assertThat(lines()).containsExactly("RESOLVED RESULT_CONTRADICTED URGENT GAME 1");
        later(Duration.ofDays(30));
        assertThat(round()).isEmpty();
        assertThat(db.sql("SELECT reason_code||' '||actor FROM payment_v1.alert_acknowledgements ORDER BY recorded_at")
                .query(String.class).list()).containsExactly("INVESTIGATING jjs_v1_owner","HANDLED jjs_v1_owner");
    }

    @Test
    void n09_anUnfinishedPaymentNobodyLooksUpIsReported() {
        lost("GAME","ORDER-1");
        later(9);
        assertThat(round()).isEmpty();
        later(1);
        assertThat(lines()).containsExactly("OPENED LOOKUP_STALLED URGENT GAME 1");
        recover();
        assertThat(lines()).containsExactly("RESOLVED LOOKUP_STALLED URGENT GAME 1");
        // The next lookup was planned, but the job has stopped since.
        later(15);
        assertThat(lines()).containsExactly("OPENED LOOKUP_STALLED URGENT GAME 1");
    }

    @Test
    void n09_aPaymentOfAnotherProviderIsNotForgotten() {
        lost("GAME","ORDER-1");
        plant("UPDATE payment_v1.merchant_accounts SET provider='TOSS'");
        try {
            later(10);
            recover();
            assertThat(lab.count("lookups")).isZero();
            assertThat(lines()).containsExactly("OPENED LOOKUP_STALLED URGENT GAME 1");
        } finally {
            plant("UPDATE payment_v1.merchant_accounts SET provider='MOCK'");
        }
    }

    @Test
    void n10_fiveAtOnceRaiseTheLevelOnce() {
        for (int i=0; i<4; i++) lost("GAME","ORDER-"+i);
        later(50);
        recover();
        assertThat(lines()).containsExactly("OPENED APPROVAL_UNRESOLVED TODAY GAME 4");
        UUID fifth = lost("GAME","ORDER-5");
        plant("UPDATE payment_v1.commands SET started_at=now()-interval '50 minutes' WHERE command_id='"+fifth+"'");
        recover();
        assertThat(lines()).as("at once, not after five minutes").containsExactly("CHANGED APPROVAL_UNRESOLVED URGENT GAME 5");
        // Down to four and back to five.
        plant("UPDATE payment_v1.commands SET started_at=now() WHERE command_id='"+fifth+"'");
        assertThat(round()).isEmpty();
        plant("UPDATE payment_v1.commands SET started_at=now()-interval '50 minutes' WHERE command_id='"+fifth+"'");
        assertThat(round()).isEmpty();
        assertThat(db.sql("SELECT level FROM payment_v1.alerts").query(String.class).single()).isEqualTo("URGENT");
    }

    @Test
    void newPaymentsOfAnOpenAlertAreCollectedForFiveMinutes() {
        delivery(paid("GAME","ORDER-1"),"QUARANTINED",1);
        assertThat(round()).hasSize(1);
        for (int i=2; i<5; i++) {
            delivery(paid("GAME","ORDER-"+i),"QUARANTINED",1);
            assertThat(round()).isEmpty();
        }
        later(5);
        assertThat(lines()).containsExactly("CHANGED RESULT_UNDELIVERED URGENT GAME 4");
        later(5);
        assertThat(round()).isEmpty();
    }

    @Test
    void anUnansweredRecheckIsReportedAfterItsThirdFailure() {
        UUID command = closure("now()-interval '26 hours'",2);
        assertThat(round()).isEmpty();
        plant("UPDATE payment_v1.closure_rechecks SET attempts=3,lease=gen_random_uuid()");
        assertThat(round()).as("the third is still running").isEmpty();
        plant("UPDATE payment_v1.closure_rechecks SET lease=NULL");
        var found = round();
        assertThat(found).extracting(PaymentAlertsTest::line).containsExactly("OPENED RECHECK_UNANSWERED TODAY GAME 1");
        assertThat(found.get(0).path("subjects").get(0).asString()).isEqualTo(command.toString());
        plant("UPDATE payment_v1.closure_rechecks SET finished_at=now()");
        assertThat(lines()).containsExactly("RESOLVED RECHECK_UNANSWERED TODAY GAME 1");
    }

    @Test
    void anOverdueRecheckMeansTheJobStopped() {
        closure("now()-interval '25 hours'",0);
        plant("UPDATE payment_v1.closure_rechecks SET due_at=now()-interval '9 minutes'");
        assertThat(round()).isEmpty();
        plant("UPDATE payment_v1.closure_rechecks SET due_at=now()-interval '10 minutes'");
        assertThat(lines()).containsExactly("OPENED LOOKUP_STALLED URGENT GAME 1");
    }

    @Test
    void aClosureIsToldOnceWithoutRepeatOrEnd() {
        closure("now()-interval '25 hours'",0);
        assertThat(round()).as("old closures are not news").isEmpty();
        closure("now()",0);
        assertThat(lines()).containsExactly("OPENED CLOSED_BY_OPERATOR INFO GAME 1");
        for (int minutes : new int[]{1,5,240,1440}) {
            later(minutes);
            plant("UPDATE payment_v1.closure_rechecks SET due_at=now()+interval '1 day'");
            assertThat(round()).as("after "+minutes).isEmpty();
        }
        closure("now()",0);
        assertThat(lines()).containsExactly("OPENED CLOSED_BY_OPERATOR INFO GAME 1");
    }

    /** A closure by an operator, without the payment behind it. */
    private UUID closure(String closed, int attempts) {
        UUID command = UUID.randomUUID();
        plant("""
                INSERT INTO payment_v1.closures(command_id,project_id,payment_id,outcome,reason_code,check_number,issuer,subject,
                    trace_id,closed_at) VALUES ('%s','GAME',gen_random_uuid(),'FAILED','ALERT_REVIEW',1,'i','s',gen_random_uuid(),%s)
                """.formatted(command,closed),"""
                INSERT INTO payment_v1.closure_rechecks(command_id,attempts,due_at) VALUES ('%s',%d,now()+interval '1 hour')
                """.formatted(command,attempts));
        return command;
    }

    // Sending

    @Test
    void n11_aNoticeSurvivesAServerThatStopsBeforeSending() {
        delivery(paid("GAME","ORDER-1"),"QUARANTINED",1);
        alerts.check();
        assertThat(told).isEmpty();
        var sent = round(server());
        assertThat(sent).extracting(PaymentAlertsTest::line).containsExactly("OPENED RESULT_UNDELIVERED URGENT GAME 1");
        assertThat(round(server())).isEmpty();
    }

    @Test
    void n12_aNoticeMayArriveTwiceUnderOneNumberButIsNeverLost() {
        delivery(paid("GAME","ORDER-1"),"QUARANTINED",1);
        replies.add("LOST");
        var first = round();
        assertThat(first).hasSize(1);
        assertThat(round(server())).as("not before its time").isEmpty();
        later(Duration.ofSeconds(10));
        var again = round(server());
        assertThat(again).hasSize(1);
        assertThat(again.get(0).path("number")).isEqualTo(first.get(0).path("number"));
        assertThat(again.get(0).path("sequence")).isEqualTo(first.get(0).path("sequence"));
        assertThat(round()).isEmpty();
        // A server that ended between sending and storing leaves its claim behind.
        later(240);
        alerts.check();
        var claimed = alerts.claim().orElseThrow();
        assertThat(round(server())).as("another server respects the claim").isEmpty();
        later(1);
        var repeated = round(server());
        assertThat(repeated).hasSize(1);
        assertThat(repeated.get(0).path("sequence").asInt()).isEqualTo(claimed.seq());
        assertThat(alerts.finish(claimed,200,0)).as("the old claim is void").isZero();
    }

    @Test
    void n13_twoServersTellOnce() throws Exception {
        for (int run=0; run<8; run++) {
            empty();
            for (int i=0; i<3; i++) delivery(paid("GAME","ORDER-"+i),"QUARANTINED",1);
            var servers = List.of(server(),server());
            var barrier = new CyclicBarrier(2);
            var pool = Executors.newFixedThreadPool(2);
            try {
                for (var future : pool.invokeAll(servers.stream().map(s -> Executors.callable(() -> {
                    try {
                        barrier.await();
                    } catch (Exception broken) {
                        throw new IllegalStateException(broken);
                    }
                    s.round();
                })).toList())) future.get();
            } finally {
                pool.shutdownNow();
            }
            assertThat(told).extracting(PaymentAlertsTest::line).containsExactly("OPENED RESULT_UNDELIVERED URGENT GAME 3");
            assertThat(lab.count("alerts")).isOne();
            assertThat(lab.count("alert_items")).isEqualTo(3);
            assertThat(logs.list).as("neither server runs into the other").isEmpty();
        }
    }

    @Test
    void n13_aServerWaitsForTheComparisonOfAnother() throws Exception {
        delivery(paid("GAME","ORDER-1"),"QUARANTINED",1);
        var pool = Executors.newSingleThreadExecutor();
        try (var other = lab.pg.getDatabase("jjs_v1_alerter","jjs_payment_v1").getConnection(); var statement = other.createStatement()) {
            other.setAutoCommit(false);
            statement.execute("SELECT pg_advisory_xact_lock(hashtext('payment_v1.alerts'))");
            for (Runnable step : List.<Runnable>of(alerts::check,alerts::claim)) {
                var waiting = pool.submit(step);
                assertThatThrownBy(() -> waiting.get(1,java.util.concurrent.TimeUnit.SECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                other.commit();
                waiting.get(10,java.util.concurrent.TimeUnit.SECONDS);
                statement.execute("SELECT pg_advisory_xact_lock(hashtext('payment_v1.alerts'))");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void n14_aBusyReceiverIsAskedAgainLaterAndAsItWishes() {
        delivery(paid("GAME","ORDER-1"),"QUARANTINED",1);
        delivery(paid("SHOP","ORDER-2"),"QUARANTINED",1);
        replies.add("429 120");
        assertThat(round()).isEmpty();
        assertThat(attempts()).as("one receiver, so the second is not tried either").isOne();
        later(Duration.ofSeconds(119));
        assertThat(round()).as("the wait also covers the other alert").isEmpty();
        assertThat(attempts()).isOne();
        later(Duration.ofSeconds(1));
        assertThat(round(server())).hasSize(2);
        assertThat(db.sql("SELECT http_status FROM payment_v1.alert_notices WHERE outcome='FAILED'").query(Integer.class).list())
                .containsExactly(429);
    }

    private int attempts() {
        return db.sql("SELECT count(*) FROM payment_v1.alert_notices WHERE outcome='SENDING'").query(Integer.class).single();
    }

    @Test
    void n15_aBrokenReceiverStopsTheSignalButLosesNothing() {
        delivery(paid("GAME","ORDER-1"),"QUARANTINED",1);
        for (int i=0; i<20; i++) replies.add(i%2==0 ? "403" : "503");
        round();
        assertThat(signals).as("a short failure is not an outage").isOne();
        int[] waits = {10,30,60,300,900,900};
        for (int wait : waits) {
            // Compared as stored, because a round itself takes time.
            assertThat(db.sql("""
                    SELECT extract(epoch FROM a.due_at-max(n.recorded_at)) FROM payment_v1.alerts a
                    JOIN payment_v1.alert_notices n USING(number) WHERE n.outcome='FAILED' GROUP BY a.number
                    """).query(Double.class).single()).as("wait "+wait).isCloseTo(wait,within(1.0));
            int before = attempts();
            round(server());
            assertThat(attempts()).as("before "+wait).isEqualTo(before);
            db.sql("UPDATE payment_v1.alert_notices SET recorded_at=recorded_at-make_interval(secs => ?)").param(wait).update();
            later(Duration.ofSeconds(wait));
            round(server());
            assertThat(attempts()).as("after "+wait).isEqualTo(before+1);
        }
        int silent = signals;
        round(server());
        assertThat(signals).as("ten minutes without telling anyone").isEqualTo(silent);
        replies.clear();
        later(15);
        assertThat(round(server())).extracting(PaymentAlertsTest::line).containsExactly("OPENED RESULT_UNDELIVERED URGENT GAME 1");
        assertThat(signals).isEqualTo(silent+1);
    }

    @Test
    void n16_aThousandPaymentsMakeOneShortMessage() {
        plant("""
                INSERT INTO payment_v1.result_outbox(event_id,project_id,payment_id,command_id,event_type,sequence,occurred_at)
                SELECT gen_random_uuid(),'GAME',gen_random_uuid(),gen_random_uuid(),'PAYMENT_APPROVED',1,now()-interval '1 hour'
                FROM generate_series(1,1000)
                """);
        var sent = round();
        assertThat(sent).extracting(PaymentAlertsTest::line).containsExactly("OPENED RESULT_UNDELIVERED URGENT GAME 1000");
        assertThat(sent.get(0).path("subjects").size()).isEqualTo(5);
        assertThat(sent.get(0).toString().length()).isLessThan(1000);
        assertThat(round()).isEmpty();
    }

    // Repeating and ending

    @Test
    void n17_urgentRepeatsEveryFourHoursAndTodayEveryDayAcrossRestarts() {
        delivery(paid("GAME","ORDER-1"),"QUARANTINED",1);
        lost("SHOP","ORDER-2");
        later(50);
        recover();
        assertThat(round()).hasSize(2);
        for (int i=1; i<=6; i++) {
            later(239);
            recover();
            assertThat(round(server())).isEmpty();
            later(1);
            recover();
            var sent = round(server()).stream().map(PaymentAlertsTest::line).sorted().toList();
            assertThat(sent).as("after "+i*4+" hours").containsExactlyElementsOf(i<6
                    ? List.of("REPEATED RESULT_UNDELIVERED URGENT GAME 1")
                    : List.of("REPEATED APPROVAL_UNRESOLVED TODAY SHOP 1","REPEATED RESULT_UNDELIVERED URGENT GAME 1"));
        }
    }

    @Test
    void n18_whatNobodyCanHaveSeenIsDroppedSilently() {
        UUID event = paid("GAME","ORDER-1");
        delivery(event,"QUARANTINED",1);
        alerts.check();
        delivered(event);
        assertThat(round()).isEmpty();
        assertThat(attempts()).isZero();
        assertThat(db.sql("SELECT ended_at IS NOT NULL AND notice IS NULL FROM payment_v1.alerts").query(Boolean.class).single()).isTrue();
    }

    @Test
    void n18_anUnclearAttemptMayHaveArrivedSoItsEndIsTold() {
        UUID event = paid("GAME","ORDER-1");
        delivery(event,"QUARANTINED",1);
        replies.add("LOST");
        assertThat(round()).hasSize(1);
        delivered(event);
        assertThat(lines()).containsExactly("RESOLVED RESULT_UNDELIVERED URGENT GAME 1");
    }

    @Test
    void n19_anAcknowledgedAlertIsQuietUntilItGetsWorseOrAWeekPasses() {
        UUID event = paid("GAME","ORDER-1");
        later(30);
        long number = round().get(0).path("number").asLong();
        UUID unseen = paid("GAME","ORDER-2");
        delivery(unseen,"QUARANTINED",1);
        alerts.check();
        assertThat(acknowledge(number,"PG_INQUIRY")).isOne();
        assertThat(db.sql("SELECT subject FROM payment_v1.alert_items WHERE acked_at IS NOT NULL").query(UUID.class).list())
                .as("only what was told").containsExactly(event);
        assertThat(acknowledge(number+1,"HANDLED")).as("no such alert").isZero();
        assertThatThrownBy(() -> acknowledge(number,"whatever")).hasStackTraceContaining("violates check constraint");
        assertThat(lines()).as("what nobody was told stays loud").isEmpty();
        later(5);
        assertThat(lines()).containsExactly("CHANGED RESULT_UNDELIVERED URGENT GAME 2");
        assertThat(acknowledge(number,"PG_INQUIRY")).isOne();
        for (int day=1; day<7; day++) {
            later(Duration.ofDays(1));
            assertThat(round()).as("day "+day).isEmpty();
        }
        delivery(event,"QUARANTINED",10);
        assertThat(lines()).as("worse").containsExactly("CHANGED RESULT_UNDELIVERED URGENT GAME 2");
        assertThat(acknowledge(number,"PG_INQUIRY")).isOne();
        later(Duration.ofDays(7).minusMinutes(1));
        assertThat(round()).isEmpty();
        later(1);
        assertThat(lines()).as("a week").containsExactly("REPEATED RESULT_UNDELIVERED URGENT GAME 2");
        assertThat(acknowledge(number,"HANDLED")).isOne();
        assertThat(round()).as("only its delivery ends it").isEmpty();
        assertThat(db.sql("SELECT ended_at IS NULL FROM payment_v1.alerts").query(Boolean.class).single()).isTrue();
    }

    @Test
    void n19_gettingWorseEndsTheSilenceForGood() {
        UUID event = paid("GAME","ORDER-1");
        later(30);
        long number = round().get(0).path("number").asLong();
        assertThat(acknowledge(number,"INVESTIGATING")).isOne();
        delivery(event,"QUARANTINED",10);
        assertThat(lines()).containsExactly("CHANGED RESULT_UNDELIVERED URGENT GAME 1");
        later(240);
        assertThat(lines()).as("the old acknowledgement no longer counts").containsExactly("REPEATED RESULT_UNDELIVERED URGENT GAME 1");
    }

    @Test
    void n19_aNoticeThatNeverArrivedCannotBeAcknowledged() {
        delivery(paid("GAME","ORDER-1"),"QUARANTINED",1);
        replies.add("503");
        round();
        long number = db.sql("SELECT number FROM payment_v1.alerts").query(Long.class).single();
        assertThat(acknowledge(number,"HANDLED")).isZero();
        assertThat(lab.count("alert_acknowledgements")).isZero();
    }

    // Watching the watcher

    @Test
    void n21_withoutADatabaseThereIsNoSignalAndOneLinePerRound() {
        var gone = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:1/jjs_payment_v1","jjs_v1_alerter","x");
        var server = new PaymentAlerts(gone,OrderReadVerifier.client(),"mock",base+"/alerts/hidden-path",base+"/signal/hidden-path");
        server.round();
        server.round();
        assertThat(signals).isZero();
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("Alert check unavailable; no signal is sent","Alert check unavailable; no signal is sent");
    }

    @Test
    void n22_theSignalStopsWithTheJob() throws Exception {
        try (var server = server().start(Duration.ofMillis(50))) {
            for (int i=0; i<200 && signals<3; i++) Thread.sleep(50);
            assertThat(signals).isGreaterThanOrEqualTo(3);
        }
        Thread.sleep(300);
        int last = signals;
        Thread.sleep(300);
        assertThat(signals).isEqualTo(last);
    }

    // Security

    @Test
    void n24_noTextFromAProjectOrCustomerLeavesTheServer() {
        String personal = "hong-gildong.010-1234-5678";
        delivery(paid("GAME",personal),"QUARANTINED",1);
        lostCancellation("SHOP","ORDER-2");
        later(20);
        recover();
        var sent = round();
        assertThat(sent).hasSize(2);
        for (var message : sent) {
            assertThat(message.propertyNames()).containsExactlyInAnyOrder("environment","number","sequence","notice","situation",
                    "level","project","count","quarantined","since","subjects","text");
            assertThat(message.path("text").asString()).startsWith("[mock] ");
            assertThat(message.toString()).doesNotContain(personal,"ORDER","key-","member","synthetic","person","10000","http");
        }
        for (String table : List.of("alerts","alert_items","alert_notices"))
            assertThat(db.sql("SELECT t::text FROM payment_v1."+table+" t").query(String.class).list())
                    .noneMatch(row -> row.contains(personal) || row.contains("ORDER") || row.contains("key-") || row.contains("synthetic"));
    }

    @Test
    void n25_theAlertAccountReadsOneViewAndChangesNoPayment() {
        UUID event = paid("GAME","ORDER-1");
        delivery(event,"QUARANTINED",1);
        round();
        var alerter = lab.as("jjs_v1_alerter");
        for (String table : WATCHED) {
            denied(alerter,"SELECT count(*) FROM payment_v1."+table);
            denied(alerter,"DELETE FROM payment_v1."+table);
        }
        denied(alerter,"UPDATE payment_v1.deliveries SET state='READY'");
        denied(alerter,"UPDATE payment_v1.payments SET status='PAID'");
        denied(alerter,"INSERT INTO payment_v1.alert_acknowledgements(number,reason_code) VALUES (1,'HANDLED')");
        denied(alerter,"DELETE FROM payment_v1.alerts");
        denied(alerter,"DELETE FROM payment_v1.alert_items");
        denied(alerter,"UPDATE payment_v1.alert_notices SET outcome='SENT'");
        denied(alerter,"UPDATE payment_v1.alert_items SET subject=gen_random_uuid()");
        assertThat(db.sql("""
                SELECT column_name FROM information_schema.columns WHERE table_schema='payment_v1' AND table_name='alert_conditions'
                """).query(String.class).list())
                .containsExactlyInAnyOrder("kind","level","project_id","subject","detail","stage","since");
        for (String role : List.of("reader","creator","approver","canceler","deliverer","recoverer","closer"))
            denied(lab.as("jjs_v1_"+role),"SELECT count(*) FROM payment_v1.alerts");
    }

    private static void denied(JdbcClient account, String sql) {
        assertThatThrownBy(() -> {
            if (sql.startsWith("SELECT")) account.sql(sql).query(Integer.class).single();
            else account.sql(sql).update();
        }).as(sql).isInstanceOf(DataAccessException.class).hasStackTraceContaining("permission denied");
    }

    @Test
    void n26_n27_onlyALocalTestReceiverIsAcceptedAndItsAddressStaysHidden() {
        var source = lab.pg.getDatabase("jjs_v1_alerter","jjs_payment_v1");
        for (String address : new String[]{"https://hooks.slack.com/services/T0/B0/hidden-path","http://127.0.0.1.evil.test:80/x",
                "http://user@127.0.0.1:80/x","http://127.0.0.1:80@evil.test/x","http://localhost:80/x","","file:///x",
                "http://127.0.0.1:80/x?token=hidden-path"}) {
            assertThatIllegalStateException().as(address).isThrownBy(() -> new PaymentAlerts(source,OrderReadVerifier.client(),
                    "mock",address,base+"/signal/hidden-path")).withMessage("Expected a local test receiver for alerts");
            assertThatIllegalStateException().as(address).isThrownBy(() -> new PaymentAlerts(source,OrderReadVerifier.client(),
                    "mock",base+"/alerts/hidden-path",address)).withMessage("Expected a local test receiver for alerts");
        }
        assertThatIllegalStateException().isThrownBy(() -> new PaymentAlerts(source,OrderReadVerifier.client(),
                "mock",base+"/x",base+"/x"));
        var env = lab.env;
        env.setConversionService(new org.springframework.boot.convert.ApplicationConversionService());
        env.setProperty("payments.v1.alerts.url",base+"/alerts/hidden-path");
        env.setProperty("payments.v1.alerts.signal-url",base+"/signal/hidden-path");
        for (String every : List.of("0s","500ms","3m")) {
            env.setProperty("payments.v1.alerts.every",every);
            assertThatIllegalStateException().as(every).isThrownBy(() -> new V1Database().paymentAlerts(env,lab.reads));
        }
        env.setProperty("payments.v1.alerts.every","1m");
        new V1Database().paymentAlerts(env,lab.reads).close();
        delivery(paid("GAME","ORDER-1"),"QUARANTINED",1);
        replies.add("404");
        round();
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .anyMatch(line -> line.matches("Alert [0-9]+ notice 1 was not accepted: attempt 1 status 404"));
    }
}
