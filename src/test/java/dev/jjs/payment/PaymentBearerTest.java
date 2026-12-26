package dev.jjs.payment;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import dev.jjs.payment.security.PaymentCaller;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import static dev.jjs.payment.PaymentSecurityTest.*;
import static org.assertj.core.api.Assertions.assertThat;

class PaymentBearerTest {
    private final HttpClient http = HttpClient.newHttpClient();
    private String base;

    // Registered only in this test, to observe what the service would receive.
    @ResponseBody
    public String inspect(Authentication auth) {
        var caller = (PaymentCaller) auth.getPrincipal();
        assertThat(auth.getCredentials()).isNull();
        return caller.project() + "/" + caller.purpose();
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base+path)).headers(headers).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> read(String path, String token) throws Exception {
        return get(path, "Authorization","Bearer " + token, "X-Project-Id","OTHER");
    }

    @Test
    void verifiesSignedTokensAndRechecksActiveStateOnEveryRead() throws Exception {
        var key = new RSAKeyGenerator(2048).keyID("one").generate();
        var signer = new RSASSASigner(key);
        var provider = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        String issuer = "http://127.0.0.1:" + provider.getAddress().getPort() + "/realms/fixture";
        String active = "{\"active\":true,\"sub\":\"person\"}";
        var result = new AtomicReference<>(active);
        provider.createContext("/realms/fixture/protocol/openid-connect/", exchange -> {
            try (exchange) {
                boolean jwks = exchange.getRequestURI().getPath().endsWith("/certs");
                String text = jwks ? new JWKSet(key.toPublicJWK()).toString() : result.get();
                var bytes = text.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type","application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        provider.start();
        try (var pg = Demo.database();
             var app = Demo.mockApp(pg, "--server.port=0", "--server.address=127.0.0.1",
                     "--payments.v1.security.enabled=true", "--payments.v1.security.issuer=" + issuer,
                     "--payments.v1.security.secret=" + UUID.randomUUID(),
                     "--payments.v1.security.clients.web.project=GAME",
                     "--payments.v1.security.clients.web.purpose=CUSTOMER",
                     "--payments.v1.security.clients.job.project=SHOP",
                     "--payments.v1.security.clients.job.purpose=WORKER",
                     "--payments.v1.security.clients.job.worker-subject=machine")) {
            base = "http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.server.port");
            var mvc = app.getBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class);
            mvc.registerMapping(RequestMappingInfo.paths(PAYMENT, EVENT).methods(RequestMethod.GET)
                    .options(mvc.getBuilderConfiguration()).build(), this, getClass().getMethod("inspect",Authentication.class));
            class Tokens {
                String sign(String claim, Object value) throws Exception {
                    var now = Instant.now();
                    var claims = new JWTClaimsSet.Builder().issuer(issuer).subject("person").audience("payment-api")
                            .issueTime(Date.from(now.minusSeconds(5))).expirationTime(Date.from(now.plusSeconds(90)))
                            .claim("azp","web").claim("typ","Bearer").claim("scope","payments:read payment-events:read")
                            .claim(claim,value);
                    if ("machine".equals(value)) claims.claim("azp","job");
                    String kid = claim.equals("kid") ? value.toString() : "one";
                    var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(kid).build(),claims.build());
                    jwt.sign(signer);
                    return jwt.serialize();
                }
            }
            var tokens = new Tokens();
            String user = tokens.sign("azp","web");
            String auth = "Bearer " + user;
            assertThat(read(PAYMENT,user).body()).isEqualTo("GAME/CUSTOMER");
            error(get(PAYMENT,"Cookie","SESSION=" + UUID.randomUUID()),401,"UNAUTHENTICATED");
            error(get(PAYMENT,"Authorization",auth,"Authorization",auth),401,"UNAUTHENTICATED");
            error(read(EVENT,user),403,"FORBIDDEN");
            error(read(PAYMENT,tokens.sign("scope","payments:read-more")),403,"FORBIDDEN");
            error(read(PAYMENT,tokens.sign("azp","unknown")),403,"FORBIDDEN");
            error(read(EVENT,tokens.sign("azp","job")),403,"FORBIDDEN");
            error(read(PAYMENT,tokens.sign("aud",List.of("payment-api","web"))),401,"UNAUTHENTICATED");
            error(read(PAYMENT,tokens.sign("iss",issuer+"-other")),401,"UNAUTHENTICATED");
            error(read(PAYMENT,tokens.sign("typ","ID")),401,"UNAUTHENTICATED");
            error(read(PAYMENT,tokens.sign("iat",null)),401,"UNAUTHENTICATED");
            error(read(PAYMENT,tokens.sign("nbf",Date.from(Instant.now().plusSeconds(60)))),401,"UNAUTHENTICATED");
            error(read(PAYMENT,tokens.sign("iat",Date.from(Instant.now().plusSeconds(10)))),401,"UNAUTHENTICATED");
            error(read(PAYMENT,tokens.sign("exp",Date.from(Instant.now().minusSeconds(2)))),401,"UNAUTHENTICATED");
            error(read(PAYMENT,user.substring(0,user.lastIndexOf('.')+1) + "AAAA"),401,"UNAUTHENTICATED");
            error(read(PAYMENT,tokens.sign("kid","unknown")),401,"UNAUTHENTICATED");
            result.set("{\"active\":false}");
            error(read(PAYMENT,user),401,"UNAUTHENTICATED");
            for (String bad : List.of("{}", "malformed", "{\"active\":true,\"sub\":\"other\"}")) {
                result.set(bad);
                error(read(PAYMENT,user),503,"UNAVAILABLE");
            }
            result.set(active.replace("person","machine"));
            String job = tokens.sign("sub","machine");
            assertThat(read(EVENT,job).body()).isEqualTo("SHOP/WORKER");
            error(read(PAYMENT,job),403,"FORBIDDEN");
            error(read(EVENT + "/extra",job),404,"NOT_FOUND");
            var crossOrigin = HttpRequest.newBuilder(URI.create(base + "/api/payments"))
                    .header("Origin", "https://other.invalid").header("Sec-Fetch-Site","cross-site")
                    .POST(HttpRequest.BodyPublishers.noBody()).build();
            assertThat(http.send(crossOrigin,HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(404);
            provider.stop(0);
            error(read(PAYMENT,tokens.sign("kid","unreachable")),503,"UNAVAILABLE");
        } finally {
            provider.stop(0);
        }
    }
}
