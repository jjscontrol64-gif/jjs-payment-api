package dev.jjs.payment;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;

public class Demo {
    public static void main(String[] args) throws IOException, SQLException {
        if (args.length > 1 || (args.length == 1 && !"normal".equals(args[0]))) {
            throw new IllegalArgumentException("Use demo for lost replies or demo --args=normal for immediate replies");
        }
        boolean loseReplies = args.length == 0;
        try (var postgres = database();
             var app = mockApp(postgres, "--server.address=127.0.0.1",
                     "--payments.mock.lose-confirm-response=" + loseReplies,
                     "--payments.mock.lose-cancel-response=" + loseReplies)) {
            System.out.println("Press Enter to stop the API and temporary database.");
            System.in.read();
        }
    }

    static EmbeddedPostgres database() throws IOException, SQLException {
        var pg = EmbeddedPostgres.builder()
                .setServerConfig("listen_addresses", "127.0.0.1")
                .setServerConfig("log_error_verbosity", "terse")
                .setLocaleConfig("locale", "C")
                .setLocaleConfig("encoding", "UTF8")
                .start();
        try (var connection = pg.getPostgresDatabase().getConnection();
             var sql = connection.createStatement()) {
            sql.execute("CREATE ROLE jjs_mock LOGIN");
            sql.execute("CREATE ROLE jjs_toss_test LOGIN");
            sql.execute("CREATE DATABASE jjs_payment_mock OWNER jjs_mock");
            sql.execute("CREATE DATABASE jjs_payment_toss_test OWNER jjs_toss_test");
            return pg;
        } catch (SQLException e) {
            pg.close();
            throw e;
        }
    }

    static DataSource mockSource(EmbeddedPostgres pg) {
        return pg.getDatabase("jjs_mock", "jjs_payment_mock");
    }

    static String url(EmbeddedPostgres pg, String name) {
        return "jdbc:postgresql://127.0.0.1:" + pg.getPort() + "/" + name;
    }

    static ConfigurableApplicationContext mockApp(EmbeddedPostgres pg, String... args) {
        var app = new SpringApplication(PaymentApplication.class);
        // Embedded PostgreSQL trusts loopback. Never inherit a developer's credentials.
        app.addInitializers(context -> context.getEnvironment().getPropertySources().addFirst(
                new MapPropertySource("embeddedMock", Map.of(
                        "spring.datasource.url", url(pg, "jjs_payment_mock"),
                        "spring.datasource.username", "jjs_mock",
                        "spring.datasource.password", UUID.randomUUID().toString()))));
        var options = new java.util.ArrayList<>(java.util.List.of(args));
        options.add("--spring.profiles.active=mock");
        return app.run(options.toArray(String[]::new));
    }
}
