package dev.jjs.payment;

import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

class PaymentRestartTest {
    @Test
    void failedEventWriteRollsBackPaidThenNewJvmRecoversFromExistingLedger(@TempDir Path dir) throws Exception {
        try (var postgres = Demo.database()) {
            var db = JdbcClient.create(postgres.getPostgresDatabase());
            String path;
            String request;
            UUID operation;
            try (var app = new TestServer(postgres, dir.resolve("first.log"), false)) {
                var order = app.post("/api/payments", 201);
                path = order.get("lookupUrl").asString();
                request = """
                        {"orderId":"%s","paymentKey":"%s","amount":10000}
                        """.formatted(order.get("orderId").asString(), UUID.randomUUID());

                // Fail the second write of the final transaction, after the PG committed.
                db.sql("""
                        ALTER TABLE payment_mock.payment_events ADD CONSTRAINT fail_paid
                        CHECK (next_status <> 'PAID')
                        """).update();
                var error = app.request("/api/payments/confirm", request, 503);
                assertThat(error.get("code").asString()).isEqualTo("STORAGE_UNAVAILABLE");
                var detail = app.get(path);
                assertThat(detail.get("status").asString()).isEqualTo("CONFIRMING");
                assertThat(detail.get("events").size()).isEqualTo(2);
                operation = db.sql("SELECT operation_id FROM mock_pg.approvals WHERE status = 'DONE'")
                        .query(UUID.class).single();
                assertThat(detail.get("events").get(1).get("operationId").asString()).isEqualTo(operation.toString());
            }

            db.sql("ALTER TABLE payment_mock.payment_events DROP CONSTRAINT fail_paid").update();
            try (var restarted = new TestServer(postgres, dir.resolve("second.log"), false)) {
                assertThat(restarted.get(path).get("status").asString()).isEqualTo("CONFIRMING");
                restarted.request("/api/payments/confirm", request, 202);
                restarted.post(path + "/reconcile", 202);
                assertThat(db.sql("SELECT count(*) FROM mock_pg.requests").query(Integer.class).single()).isOne();

                // Simulate an elapsed deadline without waiting 90 seconds or changing the ledger.
                db.sql("UPDATE payment_mock.payments SET started_at = now() - interval '2 minutes' WHERE operation_id = ?")
                        .param(operation).update();
                var resolved = restarted.post(path + "/reconcile", 200);
                assertThat(resolved.get("status").asString()).isEqualTo("PAID");
                restarted.request("/api/payments/confirm", request, 200);
                assertThat(restarted.get(path).get("events").values()).extracting(e -> e.get("nextStatus").asString())
                        .containsExactly("READY", "CONFIRMING", "PAID");
                assertThat(db.sql("SELECT operation FROM mock_pg.requests ORDER BY id").query(String.class).list())
                        .containsExactly("CONFIRM", "LOOKUP");

                var next = restarted.post("/api/payments", 201);
                var normal = restarted.request("/api/payments/confirm", """
                        {"orderId":"%s","paymentKey":"%s","amount":10000}
                        """.formatted(next.get("orderId").asString(), UUID.randomUUID()), 200);
                assertThat(normal.get("status").asString()).isEqualTo("PAID");
            }
        }
    }
}
