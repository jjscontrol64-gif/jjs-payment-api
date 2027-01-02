package dev.jjs.payment.v1;

import dev.jjs.payment.PaymentGateway;
import java.time.Duration;
import java.util.Arrays;
import org.flywaydb.core.Flyway;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "payments.v1.database.enabled", havingValue = "true")
class V1Database {
    private static final String PREFIX = "payments.v1.database.";

    // Keep both connections private. Publishing a second DataSource or Flyway bean changes Boot defaults.
    @Bean
    V1Store v1Store(Environment env) {
        String[] profiles = env.getActiveProfiles();
        if (profiles.length == 0) profiles = env.getDefaultProfiles();
        String url = env.getRequiredProperty(PREFIX + "url");
        String issuer = env.getRequiredProperty("payments.v1.security.issuer");
        boolean toss = Arrays.equals(profiles, new String[]{"toss-test"});
        if (!toss && !Arrays.equals(profiles, new String[]{"mock"}) || !"127.0.0.1".equals(env.getProperty("server.address"))
                || !url.matches("jdbc:postgresql://127[.]0[.]0[.]1:[0-9]{1,5}/jjs_payment_v1")
                || !env.getProperty("payments.v1.security.enabled", Boolean.class, false)
                || env.getRequiredProperty("payments.v1.security.secret").isBlank()
                || !issuer.matches("(https://[A-Za-z0-9.-]+|http://127[.]0[.]0[.]1)(:[0-9]{1,5})?/realms/[A-Za-z0-9_-]+")
                || Binder.get(env).bind("payments.v1.security.clients", Bindable.mapOf(String.class, Object.class)).isBound()) {
            throw new IllegalStateException("Expected isolated v1 database with DB-backed authentication on local mock or toss-test");
        }
        // Toss payment window keys cannot look up an order ID, and two 60 second calls would outlive a lookup lease.
        if (toss && (env.getProperty("payments.v1.closure.enabled",Boolean.class,false)
                || env.getProperty("payments.v1.recovery.resend-cancellations",Boolean.class,false))) {
            throw new IllegalStateException("Closing and cancel resends are not available with Toss");
        }
        var owner = source(url, "jjs_v1_owner", env.getRequiredProperty(PREFIX + "owner-password"));
        var reader = source(url, "jjs_v1_reader", env.getRequiredProperty(PREFIX + "reader-password"));
        Flyway.configure().dataSource(owner).defaultSchema("payment_v1").schemas("payment_v1")
                .locations("classpath:db/payment-v1").cleanDisabled(true).load().migrate();
        return new V1Store(JdbcClient.create(reader));
    }

    @Bean
    @ConditionalOnProperty(name="payments.v1.creation.enabled", havingValue="true")
    CreationStore creationStore(Environment env, V1Store migrated) {
        var writer = source(env.getRequiredProperty(PREFIX+"url"),"jjs_v1_creator",
                env.getRequiredProperty(PREFIX+"creator-password"));
        return new CreationStore(writer,env.getRequiredProperty("payments.v1.creation.digest-secret"));
    }

    @Bean
    @ConditionalOnProperty(name="payments.v1.approval.enabled", havingValue="true")
    ApprovalStore approvalStore(Environment env, V1Store migrated) {
        var writer = source(env.getRequiredProperty(PREFIX+"url"),"jjs_v1_approver",
                env.getRequiredProperty(PREFIX+"approver-password"));
        return new ApprovalStore(writer,env.getRequiredProperty("payments.v1.approval.digest-secret"),
                env.getRequiredProperty("payments.v1.approval.key-secret"));
    }

    @Bean
    @ConditionalOnProperty(name="payments.v1.cancellation.enabled", havingValue="true")
    CancellationStore cancellationStore(Environment env, V1Store migrated) {
        // Without reconcile an unresolved cancellation could never be settled.
        if (!env.getProperty("payments.v1.approval.enabled",Boolean.class,false))
            throw new IllegalStateException("Cancellation requires approval and lookup recovery");
        var writer = source(env.getRequiredProperty(PREFIX+"url"),"jjs_v1_canceler",
                env.getRequiredProperty(PREFIX+"canceler-password"));
        return new CancellationStore(writer,env.getRequiredProperty("payments.v1.approval.digest-secret"),
                env.getRequiredProperty("payments.v1.approval.key-secret"));
    }

    @Bean
    @ConditionalOnProperty(name="payments.v1.closure.enabled", havingValue="true")
    ClosureStore closureStore(Environment env, V1Store migrated) {
        // The recovery job settles what a check finds and looks again a day after closing.
        if (!env.getProperty("payments.v1.approval.enabled",Boolean.class,false)
                || !env.getProperty("payments.v1.recovery.enabled",Boolean.class,false))
            throw new IllegalStateException("Closing requires approval and lookup recovery");
        // Keycloak reports 0 or 1 for a plain login until a stronger level is configured.
        if (env.getProperty("payments.v1.security.operator-acr","").trim().matches("[01]?"))
            throw new IllegalStateException("Closing requires a declared MFA level");
        var writer = source(env.getRequiredProperty(PREFIX+"url"),"jjs_v1_closer",
                env.getRequiredProperty(PREFIX+"closer-password"));
        return new ClosureStore(writer,env.getRequiredProperty("payments.v1.approval.digest-secret"),
                env.getRequiredProperty("payments.v1.approval.key-secret"));
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name="payments.v1.delivery.enabled", havingValue="true")
    @org.springframework.scheduling.annotation.EnableScheduling
    static class DeliveryConfiguration {
        @Bean
        ResultDelivery resultDelivery(Environment env, V1Store migrated) {
            var writer = source(env.getRequiredProperty(PREFIX+"url"),"jjs_v1_deliverer",
                    env.getRequiredProperty(PREFIX+"deliverer-password"));
            var targets = Binder.get(env).bind("payments.v1.delivery.targets",
                    Bindable.mapOf(String.class,OrderReadVerifier.Target.class)).get();
            return new ResultDelivery(JdbcClient.create(writer),env.getRequiredProperty("payments.v1.security.issuer"),
                    targets,OrderReadVerifier.client());
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name="payments.v1.recovery.enabled", havingValue="true")
    @org.springframework.scheduling.annotation.EnableScheduling
    static class RecoveryConfiguration {
        @Bean
        LookupRecovery lookupRecovery(Environment env, V1Store migrated, PaymentGateway gateway) {
            if (!env.getProperty("payments.v1.approval.enabled",Boolean.class,false))
                throw new IllegalStateException("Lookup recovery requires approval");
            var writer = source(env.getRequiredProperty(PREFIX+"url"),"jjs_v1_recoverer",
                    env.getRequiredProperty(PREFIX+"recoverer-password"));
            var store = new ApprovalStore(writer,env.getRequiredProperty("payments.v1.approval.digest-secret"),
                    env.getRequiredProperty("payments.v1.approval.key-secret"));
            return new LookupRecovery(store,gateway,env.getProperty("payments.stale-after",Duration.class,
                    Duration.ofSeconds(90)),env.getProperty("payments.v1.recovery.resend-cancellations",Boolean.class,false));
        }
    }

    /** Independent of the jobs it watches, so switching one of them off is noticed too. */
    @Bean(destroyMethod="close")
    @ConditionalOnProperty(name="payments.v1.alerts.enabled", havingValue="true")
    PaymentAlerts paymentAlerts(Environment env, V1Store migrated) {
        var every = env.getProperty("payments.v1.alerts.every",Duration.class,Duration.ofMinutes(1));
        if (every.toSeconds()<1 || every.toMinutes()>2) throw new IllegalStateException("Invalid alert check interval");
        var writer = source(env.getRequiredProperty(PREFIX+"url"),"jjs_v1_alerter",
                env.getRequiredProperty(PREFIX+"alerter-password"));
        return new PaymentAlerts(writer,OrderReadVerifier.client(),
                env.matchesProfiles("toss-test") ? "toss-test" : "mock",
                env.getRequiredProperty("payments.v1.alerts.url"),env.getRequiredProperty("payments.v1.alerts.signal-url"))
                .start(every);
    }

    private static DriverManagerDataSource source(String url, String user, String password) {
        if (password.isBlank()) throw new IllegalStateException("Missing v1 database credential");
        var source = new DriverManagerDataSource(url, user, password);
        var props = new java.util.Properties();
        props.setProperty("connectTimeout", "3");
        props.setProperty("socketTimeout", "10");
        source.setConnectionProperties(props);
        boolean matched = JdbcClient.create(source).sql("""
                SELECT current_database()='jjs_payment_v1' AND current_user=? AND session_user=?
                    AND NOT rolsuper AND NOT rolcreaterole AND NOT rolcreatedb
                    AND NOT rolreplication AND NOT rolbypassrls
                    AND pg_get_userbyid((SELECT datdba FROM pg_database WHERE datname=current_database()))='jjs_v1_owner'
                    AND NOT pg_has_role('jjs_v1_reader','jjs_v1_owner','MEMBER')
                    AND NOT pg_has_role('jjs_v1_reader','pg_write_all_data','MEMBER')
                    AND NOT pg_has_role('jjs_v1_reader','pg_read_all_data','MEMBER')
                    AND (current_user IN ('jjs_v1_owner','jjs_v1_reader') OR
                        (NOT pg_has_role(current_user,'jjs_v1_owner','MEMBER')
                         AND NOT pg_has_role(current_user,'pg_write_all_data','MEMBER')
                         AND NOT pg_has_role(current_user,'pg_read_all_data','MEMBER')
                         AND NOT pg_has_role('jjs_v1_reader',current_user,'MEMBER')))
                FROM pg_roles WHERE rolname=current_user
                """).params(user, user).query(Boolean.class).single();
        if (!matched) throw new IllegalStateException("Unexpected v1 database or account");
        return source;
    }
}
