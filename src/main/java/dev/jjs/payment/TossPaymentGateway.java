package dev.jjs.payment;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class TossPaymentGateway implements PaymentGateway {
    private static final String PAYMENTS = "/v1/payments/";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final HttpClient client;
    private final URI origin;
    private final String clientKey;
    private final String authorization;
    private final Duration timeout;

    TossPaymentGateway(URI origin, String clientKey, String secret, Duration timeout) {
        if (Boolean.getBoolean("jdk.httpclient.enableAllMethodRetry")) {
            throw new IllegalStateException("POST retries must be disabled");
        }
        this.origin = origin;
        this.clientKey = clientKey;
        this.timeout = timeout;
        authorization = "Basic " + Base64.getEncoder().encodeToString((secret + ":").getBytes(StandardCharsets.UTF_8));
        client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Override
    public String provider() { return "TOSS"; }

    @Override
    public String browserKey() { return clientKey; }

    @Override
    public Result confirm(Approval request) {
        return exchange(PAYMENTS + "confirm", request.operationId(), Map.of(
                "orderId", request.orderId(), "paymentKey", request.paymentKey(), "amount", request.amount()));
    }

    // Normal card payments have no cancelRequestId. Preserve an operation marker on the PG history.
    private static String marker(UUID id) { return "[" + id + "] "; }

    @Override
    public int reasonLimit() { return 200 - 39; } // UUID, brackets and one space

    @Override
    public Result cancel(Cancellation request) {
        return exchange(path(request.paymentKey()) + "/cancel", request.operationId(),
                Map.of("cancelReason", marker(request.operationId()) + request.reason()));
    }

    @Override
    public Result lookup(String key, UUID operationId) {
        return exchange(path(key), operationId, null);
    }

    private static String path(String key) {
        if (key.equals(".") || key.equals("..")) throw new Uncertain(Issue.PG_INVALID_REQUEST);
        return PAYMENTS + URLEncoder.encode(key, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private Result exchange(String path, UUID operation, Map<String, Object> body) {
        var builder = HttpRequest.newBuilder(origin.resolve(path)).timeout(timeout)
                .header("Authorization", authorization).header("Accept", "application/json");
        if (body != null) {
            builder.header("Idempotency-Key", operation.toString()).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
        }
        // Bound the complete exchange, including a stalled body after the headers arrive.
        var pending = client.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        try {
            var response = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            int status = response.statusCode();
            if (status == 429) throw new Uncertain(Issue.PG_RATE_LIMITED);
            if (status >= 500) throw new Uncertain(Issue.UNAVAILABLE);
            JsonNode data = JSON.readTree(response.body());
            if (data == null || !data.isObject()) throw new Uncertain(Issue.PG_INVALID_RESPONSE);
            if (status != 200) throw new Uncertain(error(status, data.path("code").asString("")));
            return payment(data, operation);
        } catch (InterruptedException interrupted) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new Uncertain(Issue.RESPONSE_LOST);
        } catch (TimeoutException timeoutFailure) {
            pending.cancel(true);
            throw new Uncertain(Issue.PG_TIMEOUT);
        } catch (ExecutionException failure) {
            throw new Uncertain(failure.getCause() instanceof HttpTimeoutException
                    ? Issue.PG_TIMEOUT : Issue.RESPONSE_LOST);
        } catch (JacksonException malformed) {
            throw new Uncertain(Issue.PG_INVALID_RESPONSE);
        }
    }

    // Error envelopes lack a verified Payment. Even a rejection requires lookup before a state change.
    private static Issue error(int status, String code) {
        return switch (code) {
            case "NOT_FOUND", "NOT_FOUND_PAYMENT", "NOT_FOUND_PAYMENT_SESSION" -> Issue.NOT_FOUND;
            case "INVALID_API_KEY", "UNAUTHORIZED_KEY", "INCORRECT_BASIC_AUTH_FORMAT",
                    "FORBIDDEN_REQUEST" -> Issue.PG_AUTH;
            case "FORBIDDEN_CONSECUTIVE_REQUEST" -> Issue.PG_RATE_LIMITED;
            case "PROVIDER_ERROR" -> Issue.UNAVAILABLE;
            case "IDEMPOTENT_REQUEST_PROCESSING" -> Issue.PG_PENDING;
            case "ALREADY_PROCESSED_PAYMENT", "ALREADY_CANCELED_PAYMENT", "NOT_CANCELABLE_PAYMENT",
                    "NOT_MATCHES_REFUNDABLE_AMOUNT" -> Issue.PG_CONFLICT;
            case "REJECT_CARD_PAYMENT", "REJECT_CARD_COMPANY", "INVALID_REJECT_CARD",
                    "REFUND_REJECTED" -> Issue.PG_REJECTED;
            default -> status == 400 ? Issue.PG_INVALID_REQUEST : Issue.UNAVAILABLE;
        };
    }

    private static Result payment(JsonNode data, UUID operation) {
        String status = text(data, "status");
        long amount = number(data, "totalAmount");
        long balance = number(data, "balanceAmount");
        var cancels = data.path("cancels");
        if ("DONE".equals(status) && (!"카드".equals(text(data, "method")) || balance != amount
                || (!cancels.isMissingNode() && !cancels.isNull()
                && (!cancels.isArray() || !cancels.isEmpty())) || number(data.path("card"), "installmentPlanMonths") != 0)) {
            throw new Uncertain(Issue.PG_INVALID_RESPONSE);
        }
        String cancelStatus = null;
        Long cancelAmount = null;
        if ("CANCELED".equals(status) && cancels.isArray() && cancels.size() == 1) {
            var entry = cancels.get(0);
            if (text(entry, "cancelReason").startsWith(marker(operation)) && "DONE".equals(text(entry, "cancelStatus"))) {
                cancelStatus = "DONE";
                cancelAmount = number(entry, "cancelAmount");
            }
        }
        return new Result(text(data, "orderId"), text(data, "paymentKey"), amount, text(data, "currency"),
                status, balance, cancelStatus, cancelAmount);
    }

    private static String text(JsonNode data, String field) {
        var node = data.path(field);
        if (!node.isString() || node.asString().isBlank()) throw new Uncertain(Issue.PG_INVALID_RESPONSE);
        return node.asString();
    }

    private static long number(JsonNode data, String field) {
        var node = data.path(field);
        if (!node.isIntegralNumber() || !node.canConvertToLong()) throw new Uncertain(Issue.PG_INVALID_RESPONSE);
        return node.asLong();
    }
}
