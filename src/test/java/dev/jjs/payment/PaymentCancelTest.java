package dev.jjs.payment;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PaymentCancelTest {
    private static final String API = "/api/payments";
    private static final String CANCEL = "{\"cancelReason\":\"테스트 주문 취소\"}";
    private EmbeddedPostgres postgres;
    private JdbcClient db;
    private TestServer app;
    private TestServer lossy;

    @BeforeAll
    void start(@TempDir Path dir) throws Exception {
        postgres = Demo.database();
        db = JdbcClient.create(postgres.getPostgresDatabase());
        app = new TestServer(postgres, dir.resolve("app.log"), false);
        lossy = new TestServer(postgres, dir.resolve("loss.log"), false, true);
    }

    @AfterAll
    void stop() throws Exception {
        try (var database = postgres; var normal = app; var loss = lossy) {}
    }

    @BeforeEach
    void resetCalls() {
        db.sql("TRUNCATE mock_pg.requests").update();
    }

    private String create() throws Exception {
        return app.post(API, 201).get("lookupUrl").asString();
    }

    private String paid() throws Exception {
        String path = create();
        String body = """
                {"orderId":"%s","paymentKey":"%s","amount":10000}
                """.formatted(app.get(path).get("orderId").asString(), UUID.randomUUID());
        assertThat(app.request(API + "/confirm", body, 200).get("status").asString()).isEqualTo("PAID");
        return path;
    }

    private void requests(String... expected) {
        assertThat(db.sql("SELECT operation FROM mock_pg.requests ORDER BY id").query(String.class).list())
                .containsExactly(expected);
    }

    @Test
    void simultaneousAndRepeatedCancellationCallsGatewayOnlyOnce() throws Exception {
        var path = paid();
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        var replies = new ExecutorCompletionService<JsonNode>(pool);
        try (var lock = postgres.getPostgresDatabase().getConnection()) {
            lock.setAutoCommit(false);
            lock.createStatement().execute("LOCK TABLE mock_pg.approvals IN SHARE MODE");
            for (int i = 0; i < 2; i++) {
                replies.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return app.request(path + "/cancel", CANCEL, 200, 202);
                });
            }
            var duplicate = replies.poll(12, TimeUnit.SECONDS).get();
            assertThat(duplicate.get("status").asString()).isEqualTo("CANCELING");
            assertThat(app.post(path + "/reconcile", 202).get("status").asString()).isEqualTo("CANCELING");
            lock.commit();
            assertThat(replies.poll(12, TimeUnit.SECONDS).get().get("status").asString()).isEqualTo("CANCELED");
        } finally {
            pool.shutdownNow();
        }
        assertThat(app.request(path + "/cancel", CANCEL, 200).get("status").asString()).isEqualTo("CANCELED");
        app.post(path + "/reconcile", 200);
        requests("CONFIRM", "CANCEL");
        var events = app.get(path).get("events");
        assertThat(events.values()).extracting(e -> e.get("nextStatus").asString())
                .containsExactly("READY", "CONFIRMING", "PAID", "CANCELING", "CANCELED");
        assertThat(events.get(3).get("operationId")).isNotEqualTo(events.get(1).get("operationId"));
        assertThat(events.get(4).get("operationId")).isEqualTo(events.get(3).get("operationId"));
    }

    @Test
    void lostCancelSeesOriginalApprovalBeforeFullCancellationWithoutResending() throws Exception {
        var path = paid();
        var lost = lossy.request(path + "/cancel", CANCEL, 202);
        assertThat(lost.get("status").asString()).isEqualTo("UNKNOWN");
        assertThat(lost.get("operation").asString()).isEqualTo("CANCEL");
        assertThat(lost.get("lookupUrl").asString()).isEqualTo(path);
        assertThat(db.sql("""
                SELECT count(*) FROM payment_mock.payments p JOIN mock_pg.approvals a USING (payment_key)
                JOIN mock_pg.cancellations c ON c.operation_id = p.operation_id AND c.payment_key = a.payment_key
                WHERE p.id = ? AND p.status = 'UNKNOWN' AND a.status = 'CANCELED' AND a.balance_amount = 0
                  AND c.status = 'DONE' AND c.amount = 10000
                """).param(UUID.fromString(lost.get("id").asString())).query(Integer.class).single()).isOne();
        app.request(path + "/cancel", CANCEL, 202);
        assertThat(lossy.post(path + "/reconcile", 202).get("status").asString()).isEqualTo("UNKNOWN");
        assertThat(app.request(path + "/cancel", CANCEL, 202).get("status").asString()).isEqualTo("UNKNOWN");
        requests("CONFIRM", "CANCEL", "LOOKUP");
        assertThat(lossy.post(path + "/reconcile", 200).get("status").asString()).isEqualTo("CANCELED");
        var events = app.get(path).get("events");
        assertThat(events.values()).extracting(e -> e.get("resultCode").asString())
                .containsExactly("CREATED", "CLAIMED", "APPROVED", "CLAIMED", "RESPONSE_LOST",
                        "CANCEL_PENDING", "CANCELED");
        assertThat(events.get(6).get("operationId")).isEqualTo(events.get(3).get("operationId"));
        requests("CONFIRM", "CANCEL", "LOOKUP", "LOOKUP");
    }

    @Test
    void onlyFinalRejectionWithIntactApprovalAllowsNewAttempt() throws Exception {
        var path = paid();
        var id = UUID.fromString(path.substring(API.length() + 1));
        db.sql("""
                UPDATE mock_pg.approvals SET reject_cancel = true
                WHERE payment_key = (SELECT payment_key FROM payment_mock.payments WHERE id = ?)
                """).param(id).update();
        lossy.request(path + "/cancel", CANCEL, 202);
        db.sql("UPDATE mock_pg.approvals SET balance_amount = 100 WHERE reject_cancel").update();
        assertThat(app.post(path + "/reconcile", 202).get("status").asString()).isEqualTo("UNKNOWN");
        app.request(path + "/cancel", CANCEL, 202);
        db.sql("UPDATE mock_pg.approvals SET balance_amount = 10000, reject_cancel = false WHERE reject_cancel").update();
        assertThat(app.post(path + "/reconcile", 200).get("status").asString()).isEqualTo("PAID");
        assertThat(app.request(path + "/cancel", CANCEL, 200).get("status").asString()).isEqualTo("CANCELED");
        var events = app.get(path).get("events");
        assertThat(events.get(6).get("resultCode").asString()).isEqualTo("CANCEL_REJECTED");
        assertThat(events.get(7).get("operationId")).isNotEqualTo(events.get(3).get("operationId"));
        requests("CONFIRM", "CANCEL", "LOOKUP", "LOOKUP", "CANCEL");
    }

    @Test
    void incompleteOrConflictingCancelEvidenceStaysUnresolved() throws Exception {
        var path = paid();
        lossy.request(path + "/cancel", CANCEL, 202);
        lossy.post(path + "/reconcile", 202);
        var id = UUID.fromString(app.get(path).get("events").get(3).get("operationId").asString());
        for (String change : new String[]{
                "UPDATE mock_pg.approvals SET balance_amount = 1",
                "UPDATE mock_pg.approvals SET balance_amount = 0, status = 'PARTIAL_CANCELED'",
                "UPDATE mock_pg.approvals SET status = 'CANCELED', currency = 'USD'",
                "UPDATE mock_pg.approvals SET currency = 'KRW', amount = 100"}) {
            db.sql(change + " WHERE payment_key = (SELECT payment_key FROM mock_pg.cancellations WHERE operation_id = ?)")
                    .param(id).update();
            assertThat(app.post(path + "/reconcile", 202).get("status").asString()).isEqualTo("UNKNOWN");
        }
        db.sql("""
                UPDATE mock_pg.approvals SET amount = 10000
                WHERE payment_key = (SELECT payment_key FROM mock_pg.cancellations WHERE operation_id = ?)
                """).param(id).update();
        db.sql("UPDATE mock_pg.cancellations SET amount = 500 WHERE operation_id = ?").param(id).update();
        app.post(path + "/reconcile", 202);
        db.sql("UPDATE mock_pg.cancellations SET amount = 10000, status = 'PENDING' WHERE operation_id = ?")
                .param(id).update();
        app.post(path + "/reconcile", 202);
        db.sql("DELETE FROM mock_pg.cancellations WHERE operation_id = ?").param(id).update();
        app.post(path + "/reconcile", 202);
        app.request(path + "/cancel", CANCEL, 202);
        assertThat(app.get(path).get("events").get(12).get("resultCode").asString()).isEqualTo("PG_INVALID_CANCEL");
    }

    @Test
    void invalidReasonCannotStartAFullCancellation() throws Exception {
        var path = paid();
        app.request(path + "/cancel", "{\"cancelReason\":123}", 400);
        app.request(path + "/cancel", "{\"cancelReason\":\"x\\u0000y\"}", 400);
        assertThat(app.get(path).get("status").asString()).isEqualTo("PAID");
        requests("CONFIRM");
    }

    @Test
    void invalidOrUnpaidCancelDoesNotReachGateway() throws Exception {
        var path = create();
        app.request(path + "/cancel", CANCEL, 409);
        app.request(API + "/" + UUID.randomUUID() + "/cancel", CANCEL, 404);
        app.request(path + "/cancel", "{\"cancelReason\":\"  \"}", 400);
        app.request(path + "/cancel", "{}", 400);
        app.request(path + "/cancel", "{\"cancelReason\":\"x\",\"amount\":500}", 400);
        app.request(path + "/cancel", "{\"cancelReason\":\"" + "x".repeat(201) + "\"}", 400);
        assertThat(app.get(path).get("events").size()).isOne();
        requests();
    }
}
