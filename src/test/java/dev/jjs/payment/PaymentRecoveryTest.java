package dev.jjs.payment;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PaymentRecoveryTest {
    private static final String API = "/api/payments";
    private EmbeddedPostgres postgres;
    private TestServer app;
    private JdbcClient db;

    @BeforeAll
    void start(@TempDir Path dir) throws Exception {
        postgres = Demo.database();
        db = JdbcClient.create(postgres.getPostgresDatabase());
        app = new TestServer(postgres, dir.resolve("app.log"), true);
    }

    @AfterAll
    void stop() throws Exception {
        try (var database = postgres) {
            if (app != null) app.close();
        }
    }

    @BeforeEach
    void isolateLedger() {
        db.sql("TRUNCATE mock_pg.cancellations, mock_pg.approvals, mock_pg.requests").update();
    }

    record Order(String path, String orderId, String key) {
        String body(long amount) {
            return """
                    {"orderId":"%s","paymentKey":"%s","amount":%d}
                    """.formatted(orderId, key, amount);
        }

        String reconcile() { return path + "/reconcile"; }
    }

    private Order create() throws Exception {
        var order = app.post(API, 201);
        assertThat(order.get("amount").asLong()).isEqualTo(10000);
        assertThat(order.get("status").asString()).isEqualTo("READY");
        assertThat(order.get("lookupUrl").asString()).isEqualTo(API + "/" + order.get("id").asString());
        return new Order(order.get("lookupUrl").asString(), order.get("orderId").asString(), UUID.randomUUID().toString());
    }

    private JsonNode confirm(Order order, int status) throws Exception {
        return app.request(API + "/confirm", order.body(10000), status);
    }

    private int calls(String operation) {
        return db.sql("SELECT count(*) FROM mock_pg.requests WHERE operation = ?")
                .param(operation).query(Integer.class).single();
    }

    private void assertOneApproval() {
        assertThat(calls("CONFIRM")).isOne();
        assertThat(db.sql("SELECT count(*) FROM mock_pg.approvals").query(Integer.class).single()).isOne();
    }

    @Test
    void staleUnknownRequiresReviewWithoutWritingOrAutomaticallyCallingTheGateway() throws Exception {
        var order = create();
        var lost = confirm(order, 202);
        assertThat(lost.has("reviewRequired")).isTrue();
        assertThat(lost.get("reviewRequired").asBoolean()).isFalse();
        db.sql("UPDATE payment_mock.payments SET started_at = now() - interval '2 minutes' WHERE order_id = ?")
                .param(order.orderId()).update();
        var detail = app.get(order.path());
        assertThat(detail.get("reviewRequired").asBoolean()).isTrue();
        assertThat(detail.get("events").size()).isEqualTo(3);
        assertThat(confirm(order, 202).get("reviewRequired").asBoolean()).isTrue();
        assertThat(calls("LOOKUP")).isZero();
        var resolved = app.post(order.reconcile(), 200);
        assertThat(resolved.get("status").asString()).isEqualTo("PAID");
        assertThat(resolved.get("reviewRequired").asBoolean()).isFalse();
        assertOneApproval();
        assertThat(calls("LOOKUP")).isOne();
    }

    @Test
    void lostReplyRecoveredByLookupOnly() throws Exception {
        var order = create();
        var first = confirm(order, 202);
        assertThat(first.get("status").asString()).isEqualTo("UNKNOWN");
        assertThat(first.get("lookupUrl").asString()).isEqualTo(order.path());
        assertOneApproval();
        assertThat(db.sql("""
                SELECT count(*) FROM mock_pg.approvals a JOIN payment_mock.payments p USING (operation_id)
                WHERE a.status = 'DONE' AND p.status = 'UNKNOWN' AND p.order_id = a.order_id
                  AND a.payment_key = p.payment_key AND a.amount = p.amount AND p.order_id = ?
                """).param(order.orderId()).query(Integer.class).single()).isOne();

        assertThat(confirm(order, 202).get("status").asString()).isEqualTo("UNKNOWN");
        app.request(order.path() + "/cancel", "{\"cancelReason\":\"test\"}", 409);
        assertThat(calls("CANCEL")).isZero();
        assertThat(app.get(order.path()).get("status").asString()).isEqualTo("UNKNOWN");
        assertThat(calls("LOOKUP")).isZero();
        assertThat(app.post(order.reconcile(), 200).get("status").asString()).isEqualTo("PAID");
        assertThat(confirm(order, 200).get("status").asString()).isEqualTo("PAID");
        app.post(order.reconcile(), 200);
        var events = app.get(order.path()).get("events");
        assertThat(events.values()).extracting(e -> e.get("nextStatus").asString())
                .containsExactly("READY", "CONFIRMING", "UNKNOWN", "PAID");
        assertThat(events.get(2).get("resultCode").asString()).isEqualTo("RESPONSE_LOST");
        assertThat(events.get(3).get("operationId")).isEqualTo(events.get(1).get("operationId"));
        assertThat(events.get(3).get("traceId")).isNotEqualTo(events.get(1).get("traceId"));
        assertOneApproval();
        assertThat(calls("LOOKUP")).isOne();
    }

    @Test
    void connectionLossDuringEventInsertRollsBackAndLookupRecovers() throws Exception {
        var order = create();
        confirm(order, 202);
        var worker = Executors.newSingleThreadExecutor();
        try (var lock = postgres.getPostgresDatabase().getConnection()) {
            lock.setAutoCommit(false);
            lock.createStatement().execute("LOCK TABLE payment_mock.payment_events IN SHARE MODE");
            var failed = worker.submit(() -> app.post(order.reconcile(), 503));
            var blocked = """
                    SELECT pid FROM pg_stat_activity WHERE datname = current_database()
                    AND wait_event_type = 'Lock' AND query LIKE '%INSERT INTO payment_events%'
                    """;
            await().atMost(5, TimeUnit.SECONDS).until(() -> db.sql(blocked).query(Integer.class).optional().isPresent());
            assertThat(db.sql("SELECT pg_terminate_backend(pid) FROM (" + blocked + ") waiting")
                    .query(Boolean.class).single()).isTrue();
            assertThat(failed.get(5, TimeUnit.SECONDS).get("code").asString()).isEqualTo("STORAGE_UNAVAILABLE");
            lock.commit();
        } finally {
            worker.shutdownNow();
        }
        var detail = app.get(order.path());
        assertThat(detail.get("status").asString()).isEqualTo("UNKNOWN");
        assertThat(detail.get("events").size()).isEqualTo(3);
        confirm(order, 202);
        assertThat(app.post(order.reconcile(), 200).get("status").asString()).isEqualTo("PAID");
        assertThat(app.get(order.path()).get("events").values()).extracting(e -> e.get("resultCode").asString())
                .containsExactly("CREATED", "CLAIMED", "RESPONSE_LOST", "APPROVED");
        assertOneApproval();
        assertThat(calls("LOOKUP")).isEqualTo(2);
    }

    @Test
    void inconsistentApprovalBalanceCannotBecomePaid() throws Exception {
        var order = create();
        confirm(order, 202);
        db.sql("UPDATE mock_pg.approvals SET balance_amount = 0").update();
        assertThat(app.post(order.reconcile(), 202).get("status").asString()).isEqualTo("UNKNOWN");
        assertOneApproval();
    }

    @Test
    void invalidIdentifiersCannotClaimOrdersOrCauseStorageErrors() throws Exception {
        var order = create();
        for (var key : new String[]{"123", "\"x\\u0000y\""}) {
            app.request(API + "/confirm", order.body(10000).replace("\"" + order.key() + "\"", key), 400);
        }
        app.request(API + "/confirm", order.body(10000).replace(order.orderId(), "x\\u0000y"), 400);
        assertThat(app.get(order.path()).get("events").size()).isOne();
        assertThat(calls("CONFIRM")).isZero();
    }

    @Test
    void invalidRequestsNeverReachGateway() throws Exception {
        var order = create();
        app.request(API + "/confirm", order.body(100), 400);
        app.request(API + "/confirm", order.body(10000).replace("10000}", "10000.9}"), 400);
        app.request(API + "/confirm", order.body(10000).replace(order.key(), " "), 400);
        confirm(new Order("", "MISSING_ORDER", order.key()), 404);
        app.post(order.reconcile(), 409);
        assertThat(app.get(order.path()).get("status").asString()).isEqualTo("READY");
        assertThat(calls("CONFIRM")).isZero();
        assertThat(calls("LOOKUP")).isZero();
    }

    @Test
    void keyCannotMoveBetweenOrdersOrReplaceAnExistingApproval() throws Exception {
        var order = create();
        var other = create();
        confirm(order, 202);
        confirm(new Order("", other.orderId(), order.key()), 409);
        assertThat(app.get(other.path()).get("status").asString()).isEqualTo("READY");
        app.post(order.reconcile(), 200);
        confirm(new Order("", order.orderId(), other.key()), 409);
        app.request(API + "/confirm", order.body(100), 400);
        assertThat(app.get(order.path()).get("status").asString()).isEqualTo("PAID");
        assertOneApproval();
    }

    @Test
    void tenSimultaneousRequestsHaveOnlyOneOwner() throws Exception {
        var order = create();
        var barrier = new CyclicBarrier(10);
        var pool = Executors.newFixedThreadPool(10);
        var results = new ArrayList<Future<JsonNode>>();
        try (var lock = postgres.getPostgresDatabase().getConnection()) {
            lock.setAutoCommit(false);
            // Hold only the PG write. Nine duplicates must return while the owner is blocked.
            lock.createStatement().execute("LOCK TABLE mock_pg.approvals IN ACCESS EXCLUSIVE MODE");
            for (int i = 0; i < 10; i++) {
                results.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return confirm(order, 202);
                }));
            }
            await().until(() -> calls("CONFIRM") == 1 && results.stream().filter(Future::isDone).count() == 9);
            assertThat(app.get(order.path()).get("status").asString()).isEqualTo("CONFIRMING");
            assertThat(app.post(order.reconcile(), 202).get("status").asString()).isEqualTo("CONFIRMING");
            assertThat(calls("LOOKUP")).isZero();
            lock.commit();
            var statuses = new ArrayList<String>();
            for (var result : results) statuses.add(result.get(10, TimeUnit.SECONDS).get("status").asString());
            assertThat(statuses.stream().filter("CONFIRMING"::equals).count()).isEqualTo(9);
            assertThat(statuses).containsOnlyOnce("UNKNOWN");
            app.post(order.reconcile(), 200);
            assertOneApproval();
            assertThat(app.get(order.path()).get("events").values()).extracting(e -> e.get("nextStatus").asString())
                    .containsExactly("READY", "CONFIRMING", "UNKNOWN", "PAID");
        } finally {
            pool.shutdownNow();
        }
    }

    @ParameterizedTest
    @CsvSource({"DONE,100,KRW,UNKNOWN,PG_MISMATCH", "DONE,10000,USD,UNKNOWN,PG_MISMATCH",
            "IN_PROGRESS,10000,KRW,UNKNOWN,PG_PENDING", "PARTIAL_CANCELED,10000,KRW,UNKNOWN,PG_UNEXPECTED_CANCEL",
            "EXPIRED,10000,KRW,FAILED,EXPIRED", "ABORTED,10000,KRW,FAILED,ABORTED"})
    void reconcileValidatesGatewayEvidence(String status, long amount, String currency,
                                          String expected, String code) throws Exception {
        var order = create();
        confirm(order, 202);
        db.sql("UPDATE mock_pg.approvals SET status = ?, amount = ?, currency = ?")
                .params(status, amount, currency).update();
        int httpStatus = expected.equals("UNKNOWN") ? 202 : 200;
        assertThat(app.post(order.reconcile(), httpStatus).get("status").asString()).isEqualTo(expected);
        assertThat(app.get(order.path()).get("events").get(3).get("resultCode").asString()).isEqualTo(code);
        assertThat(confirm(order, httpStatus).get("status").asString()).isEqualTo(expected);
        assertOneApproval();
    }

    @Test
    void lookupBeforePgWriteAndLateLostReplyCannotOverwriteNewerState() throws Exception {
        var order = create();
        var worker = Executors.newSingleThreadExecutor();
        try (var lock = postgres.getPostgresDatabase().getConnection()) {
            lock.setAutoCommit(false);
            // Block INSERT but allow the faster lookup to observe a missing PG record.
            lock.createStatement().execute("LOCK TABLE mock_pg.approvals IN SHARE MODE");
            var late = worker.submit(() -> confirm(order, 202));
            await().until(() -> calls("CONFIRM") == 1);
            db.sql("""
                    UPDATE payment_mock.payments SET started_at = now() - interval '2 minutes'
                    WHERE order_id = ?
                    """).param(order.orderId()).update();
            assertThat(app.post(order.reconcile(), 202).get("status").asString()).isEqualTo("UNKNOWN");
            lock.commit();
            assertThat(late.get(10, TimeUnit.SECONDS).get("status").asString()).isEqualTo("UNKNOWN");
            assertThat(confirm(order, 202).get("status").asString()).isEqualTo("UNKNOWN");
            assertThat(app.post(order.reconcile(), 200).get("status").asString()).isEqualTo("PAID");
            assertThat(app.get(order.path()).get("events").values()).extracting(e -> e.get("resultCode").asString())
                    .containsExactly("CREATED", "CLAIMED", "NOT_FOUND", "APPROVED");
            assertOneApproval();
            assertThat(calls("LOOKUP")).isEqualTo(2);
        } finally {
            worker.shutdownNow();
        }
    }
}
