package dev.jjs.payment;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DatabaseIsolationTest {
    @Test
    void packagedAppUsesOnlyItsOwnDatabaseWithBothProfilesConfigured(@TempDir Path dir) throws Exception {
        try (var pg = Demo.database()) {
            for (String profile : new String[]{"mock", "toss-test"}) {
                boolean mock = profile.equals("mock");
                String schema = mock ? "payment_mock" : "payment_toss_test";
                String dbName = mock ? "jjs_payment_mock" : "jjs_payment_toss_test";
                var db = JdbcClient.create(pg.getDatabase("postgres", dbName));
                assertNoMigration(pg, dbName);
                var starting = Instant.now();
                try (var server = new TestServer(pg, dir.resolve(profile + ".log"), false, false, profile)) {
                    var checkout = server.get("/api/checkout");
                    assertThat(checkout.path("mode").asString()).isEqualTo(profile);
                    assertThat(checkout.path("database").asString()).isEqualTo(dbName);
                    assertThat(Instant.parse(checkout.path("startedAt").asString()))
                            .isBetween(starting, Instant.now());
                    assertThat(server.get("/api/checkout").path("startedAt")).isEqualTo(checkout.path("startedAt"));
                    assertThat(checkout.propertyNames()).containsExactlyInAnyOrder(
                            "mode", "clientKey", "reasonLimit", "database", "startedAt");
                    var order = server.post("/api/payments", 201);
                    assertThat(db.sql("SELECT order_id FROM " + schema + ".payments")
                            .query(String.class).single()).isEqualTo(order.get("orderId").asString());
                    assertThat(db.sql("SELECT tableowner FROM pg_tables WHERE schemaname = ? AND tablename = 'payments'")
                            .param(schema).query(String.class).single()).isEqualTo(mock ? "jjs_mock" : "jjs_toss_test");
                }
            }
            assertNoMigration(pg, "postgres");
        }
    }

    @Test
    void rejectsAdministrativeDatabaseBeforeCreatingAnySchema() throws Exception {
        try (var pg = Demo.database()) {
            String url = "jdbc:postgresql://127.0.0.1:" + pg.getPort() + "/postgres";
            reject("mock", Map.of("spring.datasource.url", url, "spring.datasource.username", "postgres",
                    "spring.datasource.password", UUID.randomUUID().toString()), "database");
            assertNoMigration(pg, "postgres");
        }
    }

    @Test
    void rejectsWrongProfileTargetsCredentialsAndSeparateFlywayConnection() throws Exception {
        try (var pg = Demo.database()) {
            for (String profile : new String[]{"mock", "toss-test"}) {
                boolean mock = "mock".equals(profile);
                String prefix = mock ? "JJS_MOCK_DB_" : "JJS_TOSS_TEST_DB_";
                String own = mock ? "jjs_payment_mock" : "jjs_payment_toss_test";
                String other = mock ? "jjs_payment_toss_test" : "jjs_payment_mock";
                var settings = new HashMap<String, Object>();
                settings.put("JJS_TOSS_TEST_CLIENT_KEY", "test_gck_" + UUID.randomUUID());
                settings.put("JJS_TOSS_TEST_SECRET_KEY", "test_gsk_" + UUID.randomUUID());
                settings.put(prefix + "URL", Demo.url(pg, other));
                settings.put(prefix + "PASSWORD", UUID.randomUUID().toString());
                reject(profile, settings, "database");
                settings.put(prefix + "URL", Demo.url(pg, own));
                settings.put(prefix + "USER", mock ? "jjs_toss_test" : "jjs_mock");
                reject(profile, settings, "account");
                settings.remove(prefix + "USER");
                settings.put("spring.flyway.url", Demo.url(pg, other));
                reject(profile, settings, "Flyway");
                settings.remove("spring.flyway.url");
                settings.put("spring.flyway.enabled", "false");
                reject(profile, settings, "Flyway");
                settings.remove("spring.flyway.enabled");
                settings.put("spring.datasource.hikari.jdbc-url", Demo.url(pg, other));
                reject(profile, settings, "database");
                settings.remove("spring.datasource.hikari.jdbc-url");
                if (!mock) {
                    settings.remove("JJS_TOSS_TEST_SECRET_KEY");
                    settings.put("TOSS_SECRET_KEY", "test_gsk_" + UUID.randomUUID());
                    reject(profile, settings, "Matching Toss");
                    settings.put("JJS_TOSS_TEST_SECRET_KEY", "test_gsk_" + UUID.randomUUID());
                }
                settings.remove(prefix + "PASSWORD");
                settings.put("JJS_DB_PASSWORD", UUID.randomUUID().toString());
                reject(profile, settings, "password");
                assertNoMigration(pg, own);
                assertNoMigration(pg, other);
            }
        }
    }

    @Test
    void rejectsUnexpectedEffectiveRoleBeforeMigration() throws Exception {
        try (var pg = Demo.database()) {
            var admin = JdbcClient.create(pg.getPostgresDatabase());
            admin.sql("GRANT jjs_toss_test TO jjs_mock").update();
            admin.sql("ALTER ROLE jjs_mock SET role TO jjs_toss_test").update();
            reject("mock", Map.of("JJS_MOCK_DB_URL", Demo.url(pg, "jjs_payment_mock"),
                    "JJS_MOCK_DB_PASSWORD", UUID.randomUUID().toString()), "connected database");
            assertNoMigration(pg, "jjs_payment_mock");
        }
    }

    private static void reject(String profile, Map<String, Object> properties, String reason) {
        var env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new MapPropertySource("isolatedSettings", properties));
        env.setActiveProfiles(profile);
        var app = new SpringApplication(PaymentApplication.class);
        app.setEnvironment(env);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setRegisterShutdownHook(false);
        assertThatThrownBy(() -> {
            try (var ignored = app.run()) { }
        }).satisfies(ex -> assertThat(NestedExceptionUtils.getMostSpecificCause(ex))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(reason));
    }

    private static void assertNoMigration(EmbeddedPostgres pg, String database) {
        var db = JdbcClient.create(pg.getDatabase("postgres", database));
        assertThat(db.sql("""
                SELECT count(*) FROM pg_namespace
                WHERE nspname IN ('payment_mock', 'mock_pg', 'payment_toss_test')
                """).query(Integer.class).single()).isZero();
    }
}
