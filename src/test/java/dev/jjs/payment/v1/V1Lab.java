package dev.jjs.payment.v1;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Disposable PostgreSQL with the real migrations and accounts, plus a double for the projects' order check. */
final class V1Lab implements AutoCloseable {
    static final Runnable NOTHING = () -> {};
    private static final JsonMapper JSON = JsonMapper.builder().build();

    final EmbeddedPostgres pg;
    final JdbcClient admin;
    final JdbcClient db;
    final MockEnvironment env;
    final V1Store reads;
    final OrderReadVerifier orders = orders();
    final List<JsonNode> checks = Collections.synchronizedList(new ArrayList<>());
    volatile String rejection;
    volatile Runnable duringCheck = NOTHING;

    V1Lab() throws Exception {
        pg = EmbeddedPostgres.builder().setServerConfig("listen_addresses","127.0.0.1")
                .setServerConfig("log_error_verbosity","terse").setLocaleConfig("locale","C")
                .setLocaleConfig("encoding","UTF8").start();
        admin = JdbcClient.create(pg.getPostgresDatabase());
        for (String role : List.of("owner","reader","creator","approver","canceler","deliverer","recoverer","closer","alerter")) {
            admin.sql("CREATE ROLE jjs_v1_"+role+" LOGIN").update();
        }
        admin.sql("CREATE DATABASE jjs_payment_v1 OWNER jjs_v1_owner").update();
        var source = pg.getDatabase("jjs_v1_owner","jjs_payment_v1");
        db = JdbcClient.create(source);
        env = new MockEnvironment().withProperty("server.address","127.0.0.1")
                .withProperty("payments.v1.security.enabled","true")
                .withProperty("payments.v1.security.issuer",V1AccessTest.ISSUER)
                .withProperty("payments.v1.security.secret",UUID.randomUUID().toString())
                .withProperty("payments.v1.database.url","jdbc:postgresql://127.0.0.1:"+pg.getPort()+"/jjs_payment_v1")
                .withProperty("payments.v1.creation.digest-secret",secret(1))
                .withProperty("payments.v1.approval.digest-secret",secret(2))
                .withProperty("payments.v1.approval.key-secret",secret(3));
        for (String role : List.of("owner","reader","creator","approver","canceler","deliverer","recoverer","closer","alerter")) {
            env.setProperty("payments.v1.database."+role+"-password",UUID.randomUUID().toString());
        }
        env.setActiveProfiles("mock");
        reads = new V1Database().v1Store(env);
        V1AccessTest.apply(source,"/v1-registry.sql");
    }

    private static String secret(int fill) {
        byte[] bytes = new byte[32];
        java.util.Arrays.fill(bytes,(byte)fill);
        return Base64.getEncoder().encodeToString(bytes);
    }

    JdbcClient as(String role) { return JdbcClient.create(pg.getDatabase(role,"jjs_payment_v1")); }

    int count(String table) {
        return db.sql("SELECT count(*) FROM payment_v1."+table).query(Integer.class).single();
    }

    void reset() {
        db.sql("TRUNCATE payment_v1.owners, payment_v1.payments, payment_v1.commands, payment_v1.payment_history CASCADE").update();
        checks.clear();
        rejection = null;
        duringCheck = NOTHING;
    }

    @Override public void close() throws Exception { pg.close(); }

    // Echoes a valid confirmation unless a test asks for a specific "status CODE" rejection.
    private OrderReadVerifier orders() {
        var http = RestClient.builder().requestInterceptor((request,body,execution) -> {
            String trace = UUID.randomUUID().toString();
            String reply;
            int status = 200;
            if (request.getURI().getPath().endsWith("/token")) {
                reply = JSON.writeValueAsString(Map.of("access_token",UUID.randomUUID().toString(),"token_type","Bearer"));
            } else {
                var sent = JSON.readTree(body);
                checks.add(sent);
                duringCheck.run();
                String[] refused = rejection==null ? null : rejection.split(" ");
                if (refused==null) {
                    var echo = sent.deepCopy().asObject();
                    echo.remove(List.of("memberRef","customerIssuer","customerSubject"));
                    reply = echo.put("decision","ALLOW").toString();
                } else {
                    status = Integer.parseInt(refused[0]);
                    reply = JSON.writeValueAsString(Map.of("code",refused[1],"traceId",trace));
                }
            }
            var response = new MockClientHttpResponse(reply.getBytes(StandardCharsets.UTF_8),status);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            response.getHeaders().set("Cache-Control","no-store");
            response.getHeaders().set("X-Trace-Id",trace);
            return response;
        }).build();
        var targets = new HashMap<String,OrderReadVerifier.Target>();
        for (String name : List.of("game","shop")) {
            targets.put(name.toUpperCase(),new OrderReadVerifier.Target("https://"+name+".invalid/internal/v1/orders/verify",
                    name+"-check",name+"-orders",name+"-ref",UUID.randomUUID().toString()));
        }
        return new OrderReadVerifier(targets,http);
    }
}
