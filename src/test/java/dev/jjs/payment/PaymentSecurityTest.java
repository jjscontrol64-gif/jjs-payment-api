package dev.jjs.payment;

import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class PaymentSecurityTest {
    static final String PAYMENT = "/v1/payments/" + UUID.randomUUID();
    static final String EVENT = "/v1/events/" + UUID.randomUUID();

    static void error(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).isEqualTo(status);
        var headers = response.headers();
        assertThat(headers.firstValue("Cache-Control")).contains("no-store");
        assertThat(headers.firstValue("Location")).isEmpty();
        assertThat(headers.firstValue("Set-Cookie")).isEmpty();
        if (status == 401) assertThat(headers.firstValue("WWW-Authenticate")).contains("Bearer");
        var json = JsonMapper.builder().build().readTree(response.body());
        assertThat(json.propertyNames()).containsExactlyInAnyOrder("code","message","traceId");
        assertThat(json.path("code").asString()).isEqualTo(code);
        assertThat(json.path("message").asString()).isNotBlank();
        var trace = UUID.fromString(json.path("traceId").asString());
        assertThat(headers.firstValue("X-Trace-Id")).contains(trace.toString());
    }

    @Test
    void packagedServerGuardsReadsAndClosesOtherRoutes(@TempDir Path dir) throws Exception {
        try (var pg = Demo.database();
             var app = new TestServer(pg, dir.resolve("app.log"), false)) {
            for (String path : List.of(PAYMENT, EVENT)) {
                error(app.send(path,null,null),401,"UNAUTHENTICATED");
                error(app.send(path,null,"Bearer invalid!"),401,"UNAUTHENTICATED");
                error(app.send(path,null,"Bearer " + UUID.randomUUID()),503,"UNAVAILABLE");
            }
            for (String path : List.of("/v1/payments", PAYMENT, PAYMENT + "/confirm",
                    PAYMENT + "/attempts", PAYMENT + "/reconcile", PAYMENT + "/cancel", EVENT)) {
                error(app.send(path, "{}", null),404,"NOT_FOUND");
            }
            for (String path : List.of("/v1/payments", EVENT + "/more", "/api/private", "/login", "/actuator")) {
                assertThat(app.send(path,null,null).statusCode()).isEqualTo(404);
            }
            var db = JdbcClient.create(Demo.mockSource(pg));
            for (String table : List.of("payment_mock.payments","payment_mock.payment_events","mock_pg.requests")) {
                assertThat(db.sql("SELECT count(*) FROM " + table).query(Integer.class).single()).isZero();
            }
        }
    }
}
