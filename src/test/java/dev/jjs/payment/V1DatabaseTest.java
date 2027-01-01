package dev.jjs.payment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import static org.assertj.core.api.Assertions.assertThat;

class V1DatabaseTest {
    @Test
    void dedicatedDatabaseMigratesOnceAndLeavesMockAlone() throws Exception {
        try (var pg = Demo.database()) {
            var admin = JdbcClient.create(pg.getPostgresDatabase());
            admin.sql("CREATE ROLE jjs_v1_owner LOGIN").update();
            admin.sql("CREATE ROLE jjs_v1_reader LOGIN").update();
            admin.sql("CREATE ROLE jjs_v1_creator LOGIN").update();
            admin.sql("CREATE ROLE jjs_v1_deliverer LOGIN").update();
            admin.sql("CREATE ROLE jjs_v1_approver LOGIN").update();
            admin.sql("CREATE ROLE jjs_v1_canceler LOGIN").update();
            admin.sql("CREATE ROLE jjs_v1_recoverer LOGIN").update();
            admin.sql("CREATE ROLE jjs_v1_closer LOGIN").update();
            admin.sql("CREATE ROLE jjs_v1_alerter LOGIN").update();
            admin.sql("CREATE DATABASE jjs_payment_v1 OWNER jjs_v1_owner").update();
            var db = JdbcClient.create(pg.getDatabase("jjs_v1_owner","jjs_payment_v1"));
            String[] options = {"--server.port=0", "--payments.v1.database.enabled=true", "--payments.docs.enabled=true",
                    "--payments.v1.database.url=" + Demo.url(pg,"jjs_payment_v1"),
                    "--payments.v1.database.owner-password=" + UUID.randomUUID(),
                    "--payments.v1.database.reader-password=" + UUID.randomUUID(),
                    "--payments.v1.database.approver-password=" + UUID.randomUUID(),
                    "--payments.v1.database.recoverer-password=" + UUID.randomUUID(),
                    "--payments.v1.approval.enabled=true", "--payments.v1.recovery.enabled=true",
                    "--payments.v1.approval.digest-secret=" + "A".repeat(43) + "=",
                    "--payments.v1.approval.key-secret=" + "B".repeat(42) + "A=",
                    "--payments.v1.security.enabled=true",
                    "--payments.v1.security.issuer=https://id.invalid/realms/test",
                    "--payments.v1.security.secret=" + UUID.randomUUID()};
            for (int start = 0; start < 2; start++) {
                try (var app = Demo.mockApp(pg, options)) {
                    assertThat(db.sql("SELECT version FROM payment_v1.flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank")
                            .query(String.class).list()).containsExactly("5","6","7","8","9","10","11","12","13");
                    assertThat(JdbcClient.create(Demo.mockSource(pg)).sql(
                            "SELECT count(*) FROM pg_namespace WHERE nspname='payment_v1'").query(Integer.class).single()).isZero();
                    assertThat(app.getBean(ThreadPoolTaskScheduler.class).getScheduledThreadPoolExecutor()
                            .getCorePoolSize()).isEqualTo(2);
                    if (start==1) {
                        var base = "http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.server.port");
                        var http = HttpClient.newHttpClient();
                        var spec = http.send(HttpRequest.newBuilder(URI.create(base+"/v3/api-docs")).build(),
                                HttpResponse.BodyHandlers.ofString());
                        assertThat(spec.statusCode()).isEqualTo(200);
                        var paths = tools.jackson.databind.json.JsonMapper.builder().build().readTree(spec.body()).path("paths");
                        assertThat(paths.size()).isEqualTo(6);
                        assertThat(paths.propertyNames()).allMatch(path -> path.startsWith("/api/"));
                        PaymentSecurityTest.error(http.send(HttpRequest.newBuilder(URI.create(base+PaymentSecurityTest.PAYMENT))
                                .build(),HttpResponse.BodyHandlers.ofString()),401,"UNAUTHENTICATED");
                    }
                }
            }
        }
    }
}
