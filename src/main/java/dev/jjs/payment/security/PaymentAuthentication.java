package dev.jjs.payment.security;

import dev.jjs.payment.security.PaymentRegistry.Registration;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.MappedJwtClaimSetConverter;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.JsonNode;

final class PaymentAuthentication implements AuthenticationManager {
    record Settings(String issuer, String secret, Map<String, Registration> clients, String operatorAcr) {
        @Override public String toString() { return "Settings[redacted]"; }
    }

    private final JwtDecoder decoder;
    private final RestClient online;
    private final PaymentRegistry registry;
    private final String issuer;
    private final String operatorAcr;

    static AuthenticationManager from(Environment env, PaymentRegistry database) {
        if (!env.getProperty("payments.v1.security.enabled", Boolean.class, false)) {
            return authentication -> { throw unavailable(); };
        }
        var settings = Binder.get(env).bind("payments.v1.security", Settings.class)
                .orElseThrow(() -> new IllegalStateException("Missing v1 security settings"));
        String[] profiles = env.getActiveProfiles();
        if (profiles.length == 0) profiles = env.getDefaultProfiles();
        return new PaymentAuthentication(settings, Arrays.equals(profiles, new String[]{"mock"})
                && "127.0.0.1".equals(env.getProperty("server.address")), database);
    }

    PaymentAuthentication(Settings settings, boolean localMock, PaymentRegistry database) {
        issuer = settings.issuer();
        operatorAcr = settings.operatorAcr();
        boolean configuredClients = settings.clients() != null && !settings.clients().isEmpty();
        if (issuer == null || settings.secret() == null || settings.secret().isBlank()
                || (database != null && configuredClients) || (database == null && !configuredClients)) {
            throw new IllegalStateException("Incomplete v1 security settings");
        }
        URI uri = URI.create(issuer);
        boolean loopback = localMock && "http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost());
        if ((!loopback && !"https".equals(uri.getScheme())) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !uri.getRawPath().matches("/realms/[A-Za-z0-9_-]+")) {
            throw new IllegalStateException("Invalid fixed Keycloak issuer");
        }
        Map<String, Registration> clients = database == null ? Map.copyOf(settings.clients()) : Map.of();
        registry = database == null ? (iss, client) -> clients.get(client) : database;
        clients.forEach((id, registration) -> {
            if (id.isBlank() || registration.project() == null || registration.project().isBlank()
                    || registration.purpose() == null
                    || (registration.purpose() == PaymentCaller.Purpose.WORKER
                        ? registration.workerSubject() == null || registration.workerSubject().isBlank()
                        : registration.workerSubject() != null)) {
                throw new IllegalStateException("Invalid v1 client binding");
            }
        });

        String oidc = issuer + "/protocol/openid-connect";
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(5));
        var jwt = NimbusJwtDecoder.withJwkSetUri(oidc + "/certs")
                .restOperations(new RestTemplate(factory)).jwsAlgorithm(SignatureAlgorithm.RS256).build();
        var claims = MappedJwtClaimSetConverter.withDefaults(Map.of());
        jwt.setClaimSetConverter(raw -> {
            // Spring can synthesize iat from exp. The payment contract requires the signed claim.
            if (raw.get("iat") == null) throw new BadJwtException("Missing issue time");
            return claims.convert(raw);
        });
        var time = new JwtTimestampValidator(Duration.ZERO);
        time.setAllowEmptyExpiryClaim(false);
        jwt.setJwtValidator(new DelegatingOAuth2TokenValidator<>(time, new JwtIssuerValidator(issuer)));
        decoder = jwt;
        online = RestClient.builder().requestFactory(factory).baseUrl(oidc + "/token/introspect")
                .defaultHeaders(h -> h.setBasicAuth("payment-api", settings.secret())).build();
    }

    @Override
    public Authentication authenticate(Authentication authentication) {
        String token = ((BearerTokenAuthenticationToken) authentication).getToken();
        Jwt jwt;
        try {
            jwt = decoder.decode(token);
        } catch (BadJwtException invalid) {
            throw invalid();
        } catch (JwtException dependency) {
            throw unavailable();
        }
        if (!List.of("payment-api").equals(jwt.getAudience()) || !"Bearer".equals(jwt.getClaim("typ"))
                || jwt.getSubject() == null || jwt.getSubject().isBlank() || jwt.getIssuedAt() == null
                || jwt.getIssuedAt().isAfter(Instant.now()) || jwt.getExpiresAt() == null
                || !jwt.getExpiresAt().isAfter(Instant.now())) {
            throw invalid();
        }
        verifyActive(token, jwt.getSubject());

        // A valid but unregistered or underprivileged caller must produce 403, never a usable principal.
        Registration registration;
        try {
            registration = jwt.getClaim("azp") instanceof String client ? registry.resolve(issuer, client) : null;
        } catch (DataAccessException offline) {
            throw unavailable();
        }
        if (registration == null || !(jwt.getClaim("scope") instanceof String scope)) throw forbidden();
        boolean worker = registration.purpose() == PaymentCaller.Purpose.WORKER;
        var scopes = Arrays.asList(scope.split(" "));
        var authorities = new java.util.ArrayList<SimpleGrantedAuthority>();
        var allowed = switch (registration.purpose()) {
            case CUSTOMER -> List.of("payments:read","payments:create","payments:confirm","payments:cancel","payments:reconcile");
            case WORKER -> List.of("payment-events:read");
            // Without the configured MFA level an operator has no authority at all.
            case OPERATOR -> operatorAcr != null && !operatorAcr.isBlank() && operatorAcr.equals(jwt.getClaim("acr"))
                    ? List.of("payments:close") : List.<String>of();
        };
        if (!worker || jwt.getSubject().equals(registration.workerSubject())) {
            for (String item : allowed) {
                if (registration.scopes().contains(item) && scopes.contains(item))
                    authorities.add(new SimpleGrantedAuthority(item));
            }
        }
        if (authorities.isEmpty()) throw forbidden();

        var caller = new PaymentCaller(registration.project(), issuer, jwt.getClaim("azp"),
                jwt.getSubject(), registration.purpose(),
                jwt.getClaim("auth_time") instanceof Long login ? Instant.ofEpochSecond(login) : null);
        return UsernamePasswordAuthenticationToken.authenticated(caller, null,
                authorities);
    }

    private void verifyActive(String token, String subject) {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("token", token);
        JsonNode response;
        try {
            response = online.post().contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form)
                    .exchange((request, result) -> {
                        if (result.getStatusCode().value() != 200) throw unavailable();
                        return result.bodyTo(JsonNode.class);
                    });
        } catch (RuntimeException failure) {
            throw unavailable();
        }
        if (response == null || !response.path("active").isBoolean()) throw unavailable();
        if (!response.path("active").asBoolean()) throw invalid();
        if (!response.path("sub").isString() || !subject.equals(response.path("sub").asString())) throw unavailable();
    }

    private static OAuth2AuthenticationException forbidden() {
        return new OAuth2AuthenticationException(new OAuth2Error("insufficient_scope"));
    }

    private static InvalidBearerTokenException invalid() {
        return new InvalidBearerTokenException("Invalid credentials");
    }

    private static AuthenticationServiceException unavailable() {
        return new AuthenticationServiceException("Authentication unavailable");
    }
}
