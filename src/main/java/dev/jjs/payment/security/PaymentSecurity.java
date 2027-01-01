package dev.jjs.payment.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.cors.CorsUtils;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class PaymentSecurity {
    private static final String DETAIL = "/v1/payments/{id}";
    private static final String EVENT = "/v1/events/{eventId}";

    @Bean
    @Order(1)
    SecurityFilterChain reads(HttpSecurity http, Environment env, JsonMapper json, ObjectProvider<PaymentRegistry> registry) {
        var paths = PathPatternRequestMatcher.withDefaults();
        var payments = paths.matcher(HttpMethod.GET, DETAIL);
        var events = new OrRequestMatcher(paths.matcher(HttpMethod.GET, EVENT),
                paths.matcher(HttpMethod.GET, DETAIL + "/events/{sequence}"));
        RequestMatcher create = env.getProperty("payments.v1.creation.enabled", Boolean.class, false)
                ? paths.matcher(HttpMethod.POST, "/v1/payments") : request -> false;
        boolean approval = env.getProperty("payments.v1.approval.enabled", Boolean.class, false);
        RequestMatcher confirm = approval ? new OrRequestMatcher(paths.matcher(HttpMethod.POST, DETAIL+"/attempts"),
                paths.matcher(HttpMethod.POST, DETAIL+"/confirm")) : request -> false;
        RequestMatcher reconcile = approval ? paths.matcher(HttpMethod.POST, DETAIL+"/reconcile") : request -> false;
        RequestMatcher cancel = env.getProperty("payments.v1.cancellation.enabled", Boolean.class, false)
                ? paths.matcher(HttpMethod.POST, DETAIL+"/cancel") : request -> false;
        RequestMatcher close = env.getProperty("payments.v1.closure.enabled", Boolean.class, false)
                ? paths.matcher(HttpMethod.POST, "/v1/operations/commands/{id}/close") : request -> false;
        var manager = PaymentAuthentication.from(env, registry.getIfAvailable());
        var bearer = new DefaultBearerTokenResolver();
        var converter = new BearerTokenAuthenticationConverter();
        converter.setBearerTokenResolver(request -> {
            if (Collections.list(request.getHeaders("Authorization")).size() > 1) {
                throw new InvalidBearerTokenException("Ambiguous credentials");
            }
            return bearer.resolve(request);
        });
        var filter = new BearerTokenAuthenticationFilter(manager, converter);
        filter.setAuthenticationEntryPoint((req, res, ex) -> unauthenticated(req, res, json));
        filter.setAuthenticationFailureHandler((req, res, ex) -> {
            if (ex instanceof AuthenticationServiceException) {
                error(req, res, json, 503, "UNAVAILABLE", "Authentication unavailable");
            } else if (ex instanceof OAuth2AuthenticationException oauth
                    && "insufficient_scope".equals(oauth.getError().getErrorCode())) {
                error(req, res, json, 403, "FORBIDDEN", "Access denied");
            } else {
                unauthenticated(req, res, json);
            }
        });
        return stateless(http)
                .securityMatcher(new OrRequestMatcher(payments, events, create, confirm, cancel, reconcile, close))
                .csrf(csrf -> csrf.ignoringRequestMatchers(create, confirm, cancel, reconcile, close))
                .authorizeHttpRequests(rules -> rules
                        .requestMatchers(create).hasAuthority("payments:create")
                        .requestMatchers(confirm).hasAuthority("payments:confirm")
                        .requestMatchers(cancel).hasAuthority("payments:cancel")
                        .requestMatchers(reconcile).hasAuthority("payments:reconcile")
                        .requestMatchers(close).hasAuthority("payments:close")
                        .requestMatchers(payments).hasAuthority("payments:read")
                        .requestMatchers(events).hasAuthority("payment-events:read")
                        .anyRequest().denyAll())
                .addFilter(filter)
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((req, res, ex) -> unauthenticated(req, res, json))
                        .accessDeniedHandler((req, res, ex) -> error(req, res, json, 403, "FORBIDDEN", "Access denied")))
                .build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain localAndFallback(HttpSecurity http, Environment env, JsonMapper json) {
        var paths = PathPatternRequestMatcher.withDefaults();
        var writes = new OrRequestMatcher(
                paths.matcher(HttpMethod.POST, "/api/payments"),
                paths.matcher(HttpMethod.POST, "/api/payments/confirm"),
                paths.matcher(HttpMethod.POST, "/api/payments/{id}/cancel"),
                paths.matcher(HttpMethod.POST, "/api/payments/{id}/reconcile"));
        boolean local = env.matchesProfiles("mock", "toss-test")
                && "127.0.0.1".equals(env.getProperty("server.address"));
        // Existing clients send no session credentials. Never exempt a cross-origin browser write.
        RequestMatcher allowedWrite = req -> local && writes.matches(req) && sameOrigin(req);
        return stateless(http)
                .csrf(csrf -> csrf.ignoringRequestMatchers(allowedWrite, paths.matcher("/v1/**")))
                .authorizeHttpRequests(rules -> {
                    if (local) {
                        rules.requestMatchers(HttpMethod.GET, "/", "/index.html", "/checkout.css", "/checkout.js",
                                "/recovery.js", "/toss.js", "/api/checkout", "/api/payments/{id}").permitAll();
                        rules.requestMatchers(allowedWrite).permitAll();
                        // MockDocsInitializer owns the profile and explicit opt-in checks.
                        if (env.getProperty("springdoc.api-docs.enabled", Boolean.class, false)
                                && env.getProperty("springdoc.swagger-ui.enabled", Boolean.class, false)) {
                            rules.requestMatchers(HttpMethod.GET, "/swagger-ui.html", "/swagger-ui/**",
                                    "/v3/api-docs", "/v3/api-docs.yaml", "/v3/api-docs/swagger-config").permitAll();
                        }
                    }
                    rules.anyRequest().denyAll();
                })
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((req, res, ex) -> missing(req, res, json))
                        .accessDeniedHandler((req, res, ex) -> missing(req, res, json)))
                .build();
    }

    private static boolean sameOrigin(HttpServletRequest request) {
        String site = request.getHeader("Sec-Fetch-Site");
        return (site == null || site.equals("same-origin")) && !CorsUtils.isCorsRequest(request);
    }

    private static HttpSecurity stateless(HttpSecurity http) {
        return http.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable);
    }

    private static void unauthenticated(HttpServletRequest req, HttpServletResponse res, JsonMapper json)
            throws IOException {
        res.setHeader("WWW-Authenticate", "Bearer");
        error(req, res, json, 401, "UNAUTHENTICATED", "Authentication required");
    }

    private static void missing(HttpServletRequest req, HttpServletResponse res, JsonMapper json) throws IOException {
        error(req, res, json, 404, "NOT_FOUND", "Resource not found");
    }

    private static void error(HttpServletRequest req, HttpServletResponse res, JsonMapper json,
                              int status, String code, String message) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json");
        json.writeValue(res.getOutputStream(), Map.of("code",code,"message",message,"traceId",req.getAttribute("traceId")));
    }
}
