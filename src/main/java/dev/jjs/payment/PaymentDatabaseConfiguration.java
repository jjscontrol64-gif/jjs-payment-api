package dev.jjs.payment;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
class PaymentDatabaseConfiguration {
    // Independent of the operator-supplied connection settings.
    record Target(String database, String account) {
        void check(String url, String user, String password) {
            if (url == null || !url.matches("jdbc:postgresql://(127\\.0\\.0\\.1|localhost)(:[0-9]{1,5})?/" + database)) {
                throw new IllegalStateException("Expected local database " + database);
            }
            if (!account.equals(user)) {
                throw new IllegalStateException("Expected database account " + account);
            }
            if (password == null || password.isBlank()) {
                throw new IllegalStateException("A profile-specific database password is required");
            }
        }

        void checkConnection(DataSource source) {
            try (var connection = source.getConnection();
                 var statement = connection.createStatement();
                 var result = statement.executeQuery("SELECT current_database(), session_user, current_user")) {
                if (!result.next() || !database.equals(result.getString(1))
                        || !account.equals(result.getString(2)) || !account.equals(result.getString(3))) {
                    throw new IllegalStateException("Unexpected connected database or account");
                }
            } catch (SQLException e) {
                throw new IllegalStateException("Cannot verify connected database or account", e);
            }
        }
    }

    @Bean
    Target paymentDatabaseTarget(Environment env) {
        return env.matchesProfiles("toss-test")
                ? new Target("jjs_payment_toss_test", "jjs_toss_test")
                : new Target("jjs_payment_mock", "jjs_mock");
    }

    @Bean
    FlywayMigrationStrategy checkedMigration(Target target, DataSourceProperties properties, DataSource source,
            Environment env, CheckoutConfiguration.TossKeys keys) {
        if (env.matchesProfiles("toss-test")) {
            CheckoutConfiguration.requireTestKeys(keys.clientKey(), keys.secretKey());
        }
        target.check(properties.getUrl(), properties.getUsername(), properties.getPassword());
        if (!(source instanceof HikariDataSource pool)) {
            throw new IllegalStateException("Expected the local Hikari database pool");
        }
        // Hikari settings can override Spring's datasource URL and credentials.
        target.check(pool.getJdbcUrl(), pool.getUsername(), pool.getPassword());
        return flyway -> {
            if (flyway.getConfiguration().getDataSource() != source) {
                throw new IllegalStateException("Flyway must use the application data source");
            }
            target.checkConnection(source);
            flyway.migrate();
        };
    }
}
