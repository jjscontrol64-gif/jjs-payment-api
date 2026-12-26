package dev.jjs.payment;

import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

class ProfileIsolationTest {
    @Test
    void mixedProfilesAndCrossSchemaOverridesFailBeforeMigration() {
        var env = new MockEnvironment()
                .withProperty("spring.datasource.hikari.schema", "payment_toss_test")
                .withProperty("spring.flyway.default-schema", "payment_toss_test")
                .withProperty("spring.flyway.schemas", "payment_toss_test")
                .withProperty("spring.flyway.locations", "classpath:db/migration");
        env.setActiveProfiles("mock", "toss-test");
        assertThatIllegalStateException().isThrownBy(() ->
                CheckoutConfiguration.paymentIsolation(env).postProcessBeanFactory(null))
                .withMessageContaining("profile");
        env.setActiveProfiles("toss-test");
        env.setProperty("spring.datasource.hikari.schema", "payment_mock");
        assertThatIllegalStateException().isThrownBy(() ->
                CheckoutConfiguration.paymentIsolation(env).postProcessBeanFactory(null))
                .withMessageContaining("schemas");
    }

    @Test
    void sameDatabaseDoesNotExposeOrdersOrOperationsAcrossProfiles(@TempDir Path dir) throws Exception {
        try (var pg = Demo.database();
             var mock = TestServer.sharedDatabase(pg, dir.resolve("mock.log"), "mock");
             var toss = TestServer.sharedDatabase(pg, dir.resolve("toss.log"), "toss-test")) {
            var db = JdbcClient.create(pg.getPostgresDatabase());
            assertThat(mock.get("/api/checkout").get("mode").asString()).isEqualTo("mock");
            var config = toss.get("/api/checkout");
            assertThat(config.get("mode").asString()).isEqualTo("toss-test");
            assertThat(config.get("clientKey").asString()).startsWith("test_gck_");
            assertThat(config.toString()).doesNotContain("test_gsk_");
            assertHidden(mock, toss);
            assertHidden(toss, mock);
            assertThat(db.sql("SELECT count(*) FROM mock_pg.requests").query(Integer.class).single()).isZero();
            assertThat(db.sql("""
                    SELECT version FROM payment_toss_test.flyway_schema_history
                    WHERE type = 'SQL' ORDER BY installed_rank
                    """).query(String.class).list()).containsExactly("1", "3");
        }
    }

    private void assertHidden(TestServer owner, TestServer other) throws Exception {
        var order = owner.post("/api/payments", 201);
        String path = order.get("lookupUrl").asString();
        other.request(path, null, 404);
        other.post(path + "/reconcile", 404);
        other.request(path + "/cancel", "{\"cancelReason\":\"test\"}", 404);
        other.request("/api/payments/confirm", """
                {"orderId":"%s","amount":10000,"paymentKey":"%s"}
                """.formatted(order.get("orderId").asString(), UUID.randomUUID()), 404);
        assertThat(owner.get(path).get("events").size()).isOne();
    }
}
