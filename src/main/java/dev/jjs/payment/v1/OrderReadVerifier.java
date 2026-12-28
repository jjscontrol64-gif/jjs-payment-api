package dev.jjs.payment.v1;

import dev.jjs.payment.security.PaymentCaller;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** The DB selects an approved checker. Only matching, independently configured endpoints get credentials. */
@Component
@ConditionalOnProperty(name="payments.v1.database.enabled", havingValue="true")
class OrderReadVerifier {
    enum Decision { ALLOW, MISSING, INACTIVE, UNAVAILABLE, AMOUNT_MISMATCH, STATE_CONFLICT, RESERVATION_CONFLICT }

    record Target(String url, String client, String audience, String credentialRef, String secret) {
        @Override public String toString() { return "Target[redacted]"; }
    }

    private final Map<String,Target> targets;
    private final RestClient http;
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    @org.springframework.beans.factory.annotation.Autowired
    OrderReadVerifier(Environment env) {
        this(Binder.get(env).bind("payments.v1.orders", Bindable.mapOf(String.class, Target.class))
                .orElse(Map.of()), client());
    }

    OrderReadVerifier(Map<String,Target> targets, RestClient http) {
        this.targets = Map.copyOf(targets);
        this.http = http;
    }

    static RestClient client() {
        var transport = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(transport);
        factory.setReadTimeout(Duration.ofSeconds(5));
        return RestClient.builder().requestFactory(factory).build();
    }

    Decision verify(PaymentCaller caller, V1Store.Owned row) {
        return verify(caller,row,"READ");
    }

    Decision verify(PaymentCaller caller, V1Store.Owned row, String action) {
        return verify(caller,row,action,null);
    }

    /** Only a new cancellation names the project's hold. */
    Decision verify(PaymentCaller caller, V1Store.Owned row, String action, UUID cancelIntent) {
        Target target = targets.get(caller.project());
        if (target == null || target.secret()==null || target.secret().isBlank()
                || !caller.issuer().startsWith("https://") || row.checker().client()==null
                || !new V1Store.Checker(target.url(),target.client(),target.audience(),target.credentialRef())
                        .equals(row.checker())) return Decision.UNAVAILABLE;
        try {
            URI uri = URI.create(target.url());
            if (!"https".equals(uri.getScheme()) || uri.getHost()==null || uri.getUserInfo()!=null
                    || uri.getQuery()!=null || uri.getFragment()!=null
                    || !"/internal/v1/orders/verify".equals(uri.getRawPath())) return Decision.UNAVAILABLE;

            var p = row.snapshot();
            var binding = new HashMap<String,Object>();
            binding.put("verificationId",UUID.randomUUID().toString());
            binding.put("action",action);
            if (!action.equals("CREATE")) binding.put("paymentId",p.paymentId().toString());
            if (cancelIntent!=null) binding.put("cancelIntentId",cancelIntent.toString());
            binding.put("externalOrderId",p.externalOrderId());
            binding.put("reservationVersion",row.reservation());
            binding.put("amount",p.amount());
            binding.put("currency",p.currency());
            var request = new HashMap<>(binding);
            request.put("customerIssuer",caller.issuer());
            request.put("customerSubject",caller.subject());
            request.put("memberRef",row.member());
            binding.put("decision","ALLOW");
            String token = token(caller.issuer(),target);
            return http.post().uri(uri).contentType(MediaType.APPLICATION_JSON)
                    .headers(h -> h.setBearerAuth(token)).body(request).exchange((req,res) -> {
                        var headers = res.getHeaders();
                        String trace = headers.getFirst("X-Trace-Id");
                        if (!"no-store".equals(headers.getCacheControl()) || trace==null
                                || !UUID.fromString(trace).toString().equalsIgnoreCase(trace)
                                || headers.getContentType()==null
                                || !MediaType.APPLICATION_JSON.isCompatibleWith(headers.getContentType())) {
                            return Decision.UNAVAILABLE;
                        }
                        int code = res.getStatusCode().value();
                        var body = JSON.readTree(res.getBody());
                        if (code==200) {
                            if (body.size()!=binding.size()) return Decision.UNAVAILABLE;
                            for (var expected : binding.entrySet()) {
                                var value = body.path(expected.getKey());
                                if (expected.getValue() instanceof Long number) {
                                    if (!value.isIntegralNumber() || !value.canConvertToLong()
                                            || value.asLong()!=number) return Decision.UNAVAILABLE;
                                } else if (!value.isString() || !expected.getValue().equals(value.asString())) {
                                    return Decision.UNAVAILABLE;
                                }
                            }
                            return Decision.ALLOW;
                        }
                        if (body.size()!=2 || !trace.equals(body.path("traceId").asString())) return Decision.UNAVAILABLE;
                        String reason = body.path("code").asString();
                        if (code==404 && "NOT_FOUND".equals(reason)) return Decision.MISSING;
                        if (code==403 && "MEMBER_INACTIVE".equals(reason)) return Decision.INACTIVE;
                        if (code==409 && !action.equals("READ")) return switch (reason) {
                            case "STATE_CONFLICT" -> Decision.STATE_CONFLICT;
                            case "AMOUNT_MISMATCH" -> Decision.AMOUNT_MISMATCH;
                            case "RESERVATION_CONFLICT" -> Decision.RESERVATION_CONFLICT;
                            default -> Decision.UNAVAILABLE;
                        };
                        return Decision.UNAVAILABLE;
                    });
        } catch (RuntimeException failure) {
            // Never propagate response bodies, secrets or endpoint details into MVC or logs.
            return Decision.UNAVAILABLE;
        }
    }

    private String token(String issuer, Target target) {
        return token(http,issuer,target,"orders:verify");
    }

    static String token(RestClient http, String issuer, Target target, String scope) {
        var form = new LinkedMultiValueMap<String,String>();
        form.add("grant_type","client_credentials");
        form.add("scope",scope);
        return http.post().uri(URI.create(issuer + "/protocol/openid-connect/token"))
                .headers(h -> h.setBasicAuth(target.client(),target.secret()))
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form).exchange((req,res) -> {
                    if (res.getStatusCode().value()!=200) throw new IllegalStateException();
                    var reply = JSON.readTree(res.getBody());
                    var token = reply.path("access_token");
                    if (!"Bearer".equalsIgnoreCase(reply.path("token_type").asString())
                            || !token.isString() || token.asString().isBlank()) throw new IllegalStateException();
                    return token.asString();
                });
    }
}
