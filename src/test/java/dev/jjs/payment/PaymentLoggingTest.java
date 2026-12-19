package dev.jjs.payment;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PaymentLoggingTest {
    private static final String API = "/api/payments";
    private EmbeddedPostgres postgres;
    private TestServer app;
    private Path log;
    private JdbcClient db;

    @BeforeAll
    void start(@TempDir Path dir) throws Exception {
        log = dir.resolve("payment.log");
        postgres = Demo.database();
        db = JdbcClient.create(postgres.getPostgresDatabase());
        app = new TestServer(postgres, log, true, true);
    }

    @AfterAll
    void stop() throws Exception {
        try (var cluster = postgres; var server = app) {}
    }

    private String confirm(JsonNode order, String key) {
        return """
                {"orderId":"%s","paymentKey":"%s","amount":10000}
                """.formatted(order.get("orderId").asString(), key);
    }

    private List<String> requestLog(String trace) {
        return await().atMost(4, TimeUnit.SECONDS).until(() ->
                Files.readString(log, StandardCharsets.UTF_8).lines()
                        .filter(line -> line.contains("traceId=" + trace)).toList(),
                lines -> lines.stream().anyMatch(line -> line.contains("event=http_completed")));
    }

    @Test
    void correlatesCommittedEventsGatewayTimingAndReplays() throws Exception {
        var order = app.post(API, 201);
        var path = order.get("lookupUrl").asString();
        var body = confirm(order, UUID.randomUUID().toString());
        var sent = app.send(API + "/confirm", body, null);
        assertThat(sent.statusCode()).isEqualTo(202);
        var trace = sent.headers().firstValue("X-Trace-Id").orElseThrow();
        var repeat = app.send(API + "/confirm", body, null);
        assertThat(repeat.statusCode()).isEqualTo(202);
        var duplicate = requestLog(repeat.headers().firstValue("X-Trace-Id").orElseThrow());
        assertThat(duplicate).anyMatch(line -> line.contains("event=duplicate_request"))
                .noneMatch(line -> line.contains("event=pg_") || line.contains("event=payment_committed"));

        app.post(path + "/reconcile", 200);
        var events = app.get(path).get("events");
        var id = order.get("id").asString();
        var operation = events.get(1).get("operationId").asString();
        assertThat(events.get(1).get("traceId").asString()).isEqualTo(trace);
        for (var event : events.values()) {
            var logs = requestLog(event.get("traceId").asString());
            var code = event.get("resultCode").asString();
            assertThat(logs).filteredOn(line -> line.contains("event=payment_committed") && line.contains("code=" + code))
                    .singleElement().satisfies(line -> {
                        assertThat(line).contains("paymentId=" + id, "to=" + event.get("nextStatus").asString());
                        if (!code.equals("CREATED")) assertThat(line).contains("operationId=" + operation,
                                "from=" + event.get("previousStatus").asString());
                    });
        }
        var lines = requestLog(trace);
        assertThat(lines).anyMatch(line -> line.contains("event=pg_started") && line.contains("action=CONFIRM"))
                .anyMatch(line -> line.matches(".*WARN .*event=pg_finished .*outcome=RESPONSE_LOST .*durationMs=\\d+.*"))
                .anyMatch(line -> line.matches(".*event=http_completed method=POST route=/api/payments/confirm status=202 durationMs=\\d+ .*"));
        assertThat(requestLog(events.get(3).get("traceId").asString()))
                .anyMatch(line -> line.contains("action=LOOKUP") && line.contains("outcome=DONE"));
    }

    @Test
    void excludesSecretsFreeTextAndUntrustedGatewayStatusFromConsole() throws Exception {
        var order = app.post(API, 201);
        var path = order.get("lookupUrl").asString();
        var marker = "private_" + UUID.randomUUID();
        var key = marker + "_key";
        var request = confirm(order, key);
        var invalid = app.send(API + "/confirm", request.replace(":10000}", ":100}"), "Bearer " + marker);
        assertThat(invalid.statusCode()).isEqualTo(400);
        app.request(API + "/confirm", request, 202);
        db.sql("UPDATE mock_pg.approvals SET status = ? WHERE payment_key = ?")
                .params(marker + "\nforged=1", key).update();
        app.post(path + "/reconcile", 202);
        db.sql("UPDATE mock_pg.approvals SET status = 'DONE' WHERE payment_key = ?").param(key).update();
        app.post(path + "/reconcile", 200);
        app.request(path + "/cancel", "{\"cancelReason\":\"한글\\r\\n" + marker + "\"}", 202);
        var read = app.send(path + "?paymentKey=" + marker, null, "Bearer " + marker);
        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(requestLog(read.headers().firstValue("X-Trace-Id").orElseThrow()))
                .anyMatch(line -> line.contains("route=/api/payments/{id}"));
        var output = Files.readString(log, StandardCharsets.UTF_8);
        assertThat(output.contains(marker) || output.contains("forged=1") || output.contains("한글")
                || output.contains("test_gsk_") || output.contains("test_gck_")).isFalse();
        assertThat(output.lines().filter(line -> line.contains("event=")).toList())
                .allMatch(line -> line.matches("[ -~]+"))
                .allMatch(line -> line.matches(".* PaymentLog event=[a-z_]+( [a-zA-Z]+=[^\\s=]+)+"))
                .anyMatch(line -> line.contains("code=AMOUNT_MISMATCH"))
                .anyMatch(line -> line.contains("action=CANCEL") && line.contains("event=pg_started"))
                .anyMatch(line -> line.contains("code=PG_UNRESOLVED"));
    }

    @Test
    void rolledBackRecoveryLogsStorageErrorWithoutPaidTransition() throws Exception {
        var order = app.post(API, 201);
        app.request(API + "/confirm", confirm(order, UUID.randomUUID().toString()), 202);
        // Reject the transaction at commit, after both the row update and event insert succeeded.
        db.sql("""
                CREATE FUNCTION payment_mock.reject_paid() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'simulated commit failure';
                END $$;
                CREATE CONSTRAINT TRIGGER reject_paid AFTER INSERT ON payment_mock.payment_events
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.next_status = 'PAID')
                EXECUTE FUNCTION payment_mock.reject_paid()
                """).update();
        try {
            var error = app.post(order.get("lookupUrl").asString() + "/reconcile", 503);
            var lines = requestLog(error.get("traceId").asString());
            assertThat(lines).anyMatch(line -> line.contains("ERROR") && line.contains("code=STORAGE_UNAVAILABLE"))
                    .anyMatch(line -> line.contains("status=503"))
                    .noneMatch(line -> line.contains("event=payment_committed"));
        } finally {
            db.sql("DROP TRIGGER reject_paid ON payment_mock.payment_events").update();
            db.sql("DROP FUNCTION payment_mock.reject_paid()").update();
        }
    }
}
