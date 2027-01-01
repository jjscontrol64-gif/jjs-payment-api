package dev.jjs.payment;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

import static dev.jjs.payment.PaymentSecurityTest.error;
import static org.assertj.core.api.Assertions.assertThat;

/** Signed tokens through the real filters to the management path. An unknown command shows who got through. */
class V1ClosureAccessTest {
    private final HttpClient http = HttpClient.newHttpClient();
    private final AtomicReference<String> subject = new AtomicReference<>();
    private final AtomicReference<Boolean> online = new AtomicReference<>(true);
    private String base;
    private String issuer;
    private RSASSASigner signer;

    private String token(String client, String person, String scope, Map<String,Object> changed) throws Exception {
        subject.set(person);
        var now = Instant.now();
        var claims = new JWTClaimsSet.Builder().issuer(issuer).subject(person).audience("payment-api")
                .issueTime(Date.from(now.minusSeconds(5))).expirationTime(Date.from(now.plusSeconds(90)))
                .claim("azp",client).claim("typ","Bearer").claim("scope",scope).claim("acr","mfa")
                .claim("auth_time",now.minusSeconds(5).getEpochSecond());
        changed.forEach(claims::claim);
        if ("absent".equals(changed.get("acr"))) claims.claim("acr",null);
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("one").build(),claims.build());
        jwt.sign(signer);
        return jwt.serialize();
    }

    private HttpResponse<String> send(String method, String path, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base+path)).header("Content-Type","application/json")
                .method(method,HttpRequest.BodyPublishers.ofString("{\"reasonCode\":\"ALERT_REVIEW\"}"));
        if (token!=null) request.header("Authorization","Bearer "+token);
        return http.send(request.build(),HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> close(String token) throws Exception {
        return send("POST","/v1/operations/commands/"+UUID.randomUUID()+"/close",token);
    }

    @Test
    void onlyAnOperatorTokenWithTheMfaLevelReachesThePath() throws Exception {
        var key = new RSAKeyGenerator(2048).keyID("one").generate();
        signer = new RSASSASigner(key);
        var provider = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        issuer = "http://127.0.0.1:" + provider.getAddress().getPort() + "/realms/fixture";
        provider.createContext("/realms/fixture/protocol/openid-connect/", exchange -> {
            try (exchange) {
                if (!online.get()) return; // closes the connection without an answer
                var bytes = (exchange.getRequestURI().getPath().endsWith("/certs") ? new JWKSet(key.toPublicJWK()).toString()
                        : "{\"active\":true,\"sub\":\"" + subject.get() + "\"}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type","application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        provider.start();
        try (var pg = Demo.database()) {
            var admin = JdbcClient.create(pg.getPostgresDatabase());
            for (String role : new String[]{"owner","reader","creator","approver","canceler","deliverer","recoverer","closer","alerter"})
                admin.sql("CREATE ROLE jjs_v1_" + role + " LOGIN").update();
            admin.sql("CREATE DATABASE jjs_payment_v1 OWNER jjs_v1_owner").update();
            String[] options = {"--server.port=0", "--payments.v1.database.enabled=true",
                    "--payments.v1.database.url=" + Demo.url(pg,"jjs_payment_v1"),
                    "--payments.v1.database.owner-password=" + UUID.randomUUID(),
                    "--payments.v1.database.reader-password=" + UUID.randomUUID(),
                    "--payments.v1.database.approver-password=" + UUID.randomUUID(),
                    "--payments.v1.database.recoverer-password=" + UUID.randomUUID(),
                    "--payments.v1.database.closer-password=" + UUID.randomUUID(),
                    "--payments.v1.approval.enabled=true", "--payments.v1.recovery.enabled=true",
                    "--payments.v1.approval.digest-secret=" + "A".repeat(43) + "=",
                    "--payments.v1.approval.key-secret=" + "B".repeat(42) + "A=",
                    "--payments.v1.security.enabled=true", "--payments.v1.security.issuer=" + issuer,
                    "--payments.v1.security.secret=" + UUID.randomUUID(),
                    "--payments.v1.security.operator-acr=mfa", "--payments.v1.closure.enabled=true"};
            var db = pg.getDatabase("jjs_v1_owner","jjs_payment_v1");
            try (var app = Demo.mockApp(pg, options)) {
                try (var conn = db.getConnection(); var stmt = conn.createStatement()) {
                    for (String file : new String[]{"/v1-registry.sql","/v1-operators.sql"})
                        try (var sql = getClass().getResourceAsStream(file)) {
                            stmt.execute(new String(sql.readAllBytes(),StandardCharsets.UTF_8)
                                    .replace("https://id.invalid/realms/test",issuer));
                        }
                }
                base = "http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.server.port");
                String close = "payments:close";
                // The keys are known by now, so only the online check is missing.
                error(close(token("game-operator","game-admin",close,Map.of())),404,"NOT_FOUND");
                online.set(false);
                error(close(token("game-operator","game-admin",close,Map.of())),503,"UNAVAILABLE");
                online.set(true);
                error(close(null),401,"UNAUTHENTICATED");
                for (var acr : new Object[]{"0","1","MFA",1,"","absent",List.of("mfa"),List.of("mfa","1"),Map.of("value","mfa"),true})
                    error(close(token("game-operator","game-admin",close,Map.of("acr",acr))),403,"FORBIDDEN");
                error(close(token("game-operator","game-admin","payments:read",Map.of())),403,"FORBIDDEN");
                error(close(token("game-operator","stranger",close,Map.of())),403,"FORBIDDEN");
                error(close(token("game-operator","shop-admin",close,Map.of())),403,"FORBIDDEN");
                error(close(token("game-operator","game-admin",close,Map.of("auth_time",Instant.now().minusSeconds(400).getEpochSecond()))),
                        403,"REAUTHENTICATION_REQUIRED");
                // A customer or a worker gains nothing by asking for the scope.
                error(close(token("game-web","game-admin",close+" payments:read payments:cancel",Map.of())),403,"FORBIDDEN");
                error(close(token("game-worker","game-machine",close+" payment-events:read",Map.of())),403,"FORBIDDEN");
                // Nor does an operator gain the customers' or workers' paths.
                String all = close+" payments:read payments:confirm payments:cancel payments:reconcile payment-events:read";
                String operator = token("game-operator","game-admin",all,Map.of());
                String payment = "/v1/payments/"+UUID.randomUUID();
                error(http.send(HttpRequest.newBuilder(URI.create(base+payment)).header("Authorization","Bearer "+operator).build(),
                        HttpResponse.BodyHandlers.ofString()),403,"FORBIDDEN");
                error(send("POST",payment+"/confirm",operator),403,"FORBIDDEN");
                error(send("POST",payment+"/reconcile",operator),403,"FORBIDDEN");
                assertThat(JdbcClient.create(db).sql("SELECT count(*) FROM payment_v1.closure_checks").query(Integer.class).single()).isZero();
            }
            // The mock PG answers the two lookups only closing needs.
            try (var app = Demo.mockApp(pg, options)) {
                var gateway = app.getBean(PaymentGateway.class);
                var before = Instant.now().minusSeconds(60);
                var sent = new PaymentGateway.Approval(UUID.randomUUID(),"PG-1","mock-key-1",10000);
                gateway.confirm(sent);
                UUID other = UUID.randomUUID();
                assertThat(gateway.lookupOrder("PG-1",other)).isEqualTo(gateway.lookup("mock-key-1",other));
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> gateway.lookupOrder("PG-2",other)).hasMessage("NOT_FOUND");
                assertThat(gateway.orders(before,Instant.now().plusSeconds(60),other)).containsExactly("PG-1");
                assertThat(gateway.orders(before,before.plusSeconds(1),other)).isEmpty();
            }
            // Switched off, the path does not exist even for an operator.
            options[options.length-1] = "--payments.v1.closure.enabled=false";
            try (var app = Demo.mockApp(pg, options)) {
                base = "http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.server.port");
                error(close(token("game-operator","game-admin","payments:close",Map.of())),404,"NOT_FOUND");
            }
        } finally {
            provider.stop(0);
        }
    }
}
