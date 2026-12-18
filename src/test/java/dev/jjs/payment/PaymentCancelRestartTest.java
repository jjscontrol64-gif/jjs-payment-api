package dev.jjs.payment;

import java.nio.file.Path;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

class PaymentCancelRestartTest {
    @Test
    void upgradedApprovalSurvivesCancelEventFailureAndRestart(@TempDir Path dir) throws Exception {
        try (var postgres = Demo.database()) {
            var source = postgres.getPostgresDatabase();
            Flyway.configure().dataSource(source).defaultSchema("payment_mock").schemas("payment_mock", "mock_pg")
                    .locations("classpath:db/migration", "classpath:db/mock").target("2").load().migrate();
            var db = JdbcClient.create(source);
            var id = UUID.randomUUID();
            var approval = UUID.randomUUID();
            var key = UUID.randomUUID().toString();
            db.sql("""
                    INSERT INTO payment_mock.payments
                      (id, order_id, order_name, amount, payment_key, status, operation, operation_id, started_at)
                    VALUES (?, 'ORDER_V2', 'legacy', 10000, ?, 'PAID', 'CONFIRM', ?, now())
                    """).params(id, key, approval).update();
            db.sql("""
                    INSERT INTO mock_pg.approvals(operation_id, payment_key, order_id, amount, currency, status)
                    VALUES (?, ?, 'ORDER_V2', 10000, 'KRW', 'DONE')
                    """).params(approval, key).update();
            var path = "/api/payments/" + id;
            String cancel = "{\"cancelReason\":\"test\"}";
            UUID operation;
            try (var app = new TestServer(postgres, dir.resolve("upgrade.log"), false)) {
                assertThat(app.get(path).get("status").asString()).isEqualTo("PAID");
                db.sql("""
                        ALTER TABLE payment_mock.payment_events ADD CONSTRAINT fail_cancel
                        CHECK (next_status <> 'CANCELED')
                        """).update();
                app.request(path + "/cancel", cancel, 503);
                var detail = app.get(path);
                assertThat(detail.get("status").asString()).isEqualTo("CANCELING");
                assertThat(detail.get("events").size()).isOne();
                operation = db.sql("""
                        SELECT operation_id FROM mock_pg.cancellations
                        WHERE payment_key = ? AND status = 'DONE' AND amount = 10000
                        """).param(key).query(UUID.class).single();
                assertThat(operation).isNotEqualTo(approval);
            }

            db.sql("ALTER TABLE payment_mock.payment_events DROP CONSTRAINT fail_cancel").update();
            try (var restarted = new TestServer(postgres, dir.resolve("restarted.log"), false)) {
                restarted.request(path + "/cancel", cancel, 202);
                restarted.post(path + "/reconcile", 202);
                assertThat(db.sql("SELECT operation FROM mock_pg.requests").query(String.class).list())
                        .containsExactly("CANCEL");
                db.sql("UPDATE payment_mock.payments SET started_at = now() - interval '2 minutes' WHERE id = ?")
                        .param(id).update();
                var recovered = restarted.post(path + "/reconcile", 200);
                assertThat(recovered.get("status").asString()).isEqualTo("CANCELED");
                assertThat(restarted.get(path).get("events").values()).extracting(e -> e.get("nextStatus").asString())
                        .containsExactly("CANCELING", "CANCELED");
                assertThat(db.sql("SELECT operation FROM mock_pg.requests ORDER BY id").query(String.class).list())
                        .containsExactly("CANCEL", "LOOKUP");
                assertThat(db.sql("SELECT DISTINCT operation_id FROM mock_pg.requests").query(UUID.class).single())
                        .isEqualTo(operation);
            }
        }
    }
}
