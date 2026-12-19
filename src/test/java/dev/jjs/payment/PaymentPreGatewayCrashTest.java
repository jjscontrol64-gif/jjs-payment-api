package dev.jjs.payment;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class PaymentPreGatewayCrashTest {
    private static final String API = "/api/payments";
    private static final String CANCEL = "{\"cancelReason\":\"test\"}";

    private record Order(String path, String confirmation) {
        static Order create(TestServer app) throws Exception {
            var order = app.post(API, 201);
            return new Order(order.get("lookupUrl").asString(), """
                    {"orderId":"%s","paymentKey":"%s","amount":10000}
                    """.formatted(order.get("orderId").asString(), UUID.randomUUID()));
        }
    }

    @Test
    void restartAfterBothClaimCommitsCannotReplayEitherWrite(@TempDir Path dir) throws Exception {
        try (var pg = Demo.database()) {
            var db = JdbcClient.create(pg.getPostgresDatabase());
            Order approval;
            Order cancel;
            try (var app = new TestServer(pg, dir.resolve("prepare.log"), false)) {
                approval = Order.create(app);
                cancel = Order.create(app);
                app.request(API + "/confirm", cancel.confirmation(), 200);
            }

            var log = dir.resolve("paused.log");
            var workers = Executors.newFixedThreadPool(2);
            UUID approvalId;
            UUID cancelId;
            try {
                try (var child = TestServer.pauseAfterClaim(pg, log)) {
                    var a = workers.submit(() -> child.request(API + "/confirm", approval.confirmation(), 200));
                    var b = workers.submit(() -> child.request(cancel.path() + "/cancel", CANCEL, 200));
                    await().atMost(10, TimeUnit.SECONDS).until(() -> {
                        var output = Files.readString(log, StandardCharsets.ISO_8859_1);
                        return output.lines().filter(line -> line.startsWith("PAUSED_AFTER_COMMIT ")).count() == 2;
                    });
                    assertThat(a.isDone() || b.isDone()).isFalse();
                    approvalId = claimed(child.get(approval.path()), "CONFIRMING");
                    cancelId = claimed(child.get(cancel.path()), "CANCELING");
                    assertThat(db.sql("SELECT operation FROM mock_pg.requests").query(String.class).list())
                            .containsExactly("CONFIRM"); // Only the approved fixture, before the crash.
                } // TestServer.close forcibly stops this JVM while both afterCommit callbacks are waiting.
            } finally {
                workers.shutdownNow();
            }

            try (var app = new TestServer(pg, dir.resolve("restarted.log"), false)) {
                assertThat(claimed(app.get(approval.path()), "CONFIRMING")).isEqualTo(approvalId);
                assertThat(claimed(app.get(cancel.path()), "CANCELING")).isEqualTo(cancelId);
                replay(app, approval, cancel, "CONFIRMING", "CANCELING");
                app.post(approval.path() + "/reconcile", 202);
                app.post(cancel.path() + "/reconcile", 202);
                assertThat(db.sql("SELECT count(*) FROM mock_pg.requests").query(Integer.class).single()).isOne();

                assertThat(db.sql("""
                        UPDATE payment_mock.payments SET started_at = now() - interval '2 minutes'
                        WHERE operation_id IN (?, ?)
                        """).params(approvalId, cancelId).update()).isEqualTo(2);
                for (int i = 0; i < 2; i++) {
                    for (var order : new Order[]{approval, cancel}) {
                        var result = app.post(order.path() + "/reconcile", 202);
                        assertThat(result.get("status").asString()).isEqualTo("UNKNOWN");
                        assertThat(result.get("reviewRequired").asBoolean()).isTrue();
                    }
                    replay(app, approval, cancel, "UNKNOWN", "UNKNOWN");
                }
                assertPending(app, db, approval, approvalId, "NOT_FOUND");
                assertPending(app, db, cancel, cancelId, "CANCEL_PENDING");
                assertThat(db.sql("SELECT operation FROM mock_pg.requests ORDER BY id").query(String.class).list())
                        .containsExactly("CONFIRM", "LOOKUP", "LOOKUP", "LOOKUP", "LOOKUP");
                assertThat(db.sql("SELECT status FROM mock_pg.approvals").query(String.class).list())
                        .containsExactly("DONE");
                assertThat(db.sql("SELECT count(*) FROM mock_pg.cancellations").query(Integer.class).single()).isZero();
            }
        }
    }

    private UUID claimed(JsonNode detail, String expected) {
        assertThat(detail.get("status").asString()).isEqualTo(expected);
        var events = detail.get("events");
        var last = events.get(events.size() - 1);
        assertThat(last.get("resultCode").asString()).isEqualTo("CLAIMED");
        return UUID.fromString(last.get("operationId").asString());
    }

    private void replay(TestServer app, Order approval, Order cancel, String a, String b) throws Exception {
        assertThat(app.request(API + "/confirm", approval.confirmation(), 202).get("status").asString()).isEqualTo(a);
        assertThat(app.request(cancel.path() + "/cancel", CANCEL, 202).get("status").asString()).isEqualTo(b);
    }

    private void assertPending(TestServer app, JdbcClient db, Order order, UUID id, String code) throws Exception {
        assertThat(app.get(order.path()).get("events").values())
                .filteredOn(e -> id.toString().equals(e.get("operationId").asString()))
                .extracting(e -> e.get("resultCode").asString()).containsExactly("CLAIMED", code, code);
        assertThat(db.sql("SELECT operation FROM mock_pg.requests WHERE operation_id = ?")
                .param(id).query(String.class).list()).containsExactly("LOOKUP", "LOOKUP");
    }
}
