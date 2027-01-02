package dev.jjs.payment;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import tools.jackson.databind.json.JsonMapper;

/** A local HTTP double of the Toss core API. It keeps its decision even when the reply is lost. Toss is never called. */
public final class FakeToss implements AutoCloseable {
    public static final String CLIENT_KEY = "test_gck_synthetic";
    private static final String SECRET = "test_gsk_synthetic";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private record Saved(String order, long amount, String status, String cancelReason) {}

    /** POST confirm, POST cancel or GET, in order of arrival. */
    public final List<String> calls = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, Saved> payments = Collections.synchronizedMap(new HashMap<>());
    private final Map<String, String> replies = Collections.synchronizedMap(new HashMap<>());
    private final HttpServer server;
    private final java.util.concurrent.ExecutorService workers = Executors.newCachedThreadPool();

    /** The next reply is dropped after the decision was stored. */
    public volatile boolean loseReply;
    /** The next request fails with this "status CODE" before anything is stored. */
    public volatile String refuse;
    /** Lookups fail with this "status CODE" until it is cleared. */
    public volatile String lookupError;
    /** Changes fields of each reply, as "field=json;field=json". */
    public volatile String tamper;

    public FakeToss() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(workers);
        server.createContext("/v1/payments/", exchange -> {
            try (exchange) {
                String auth = "Basic " + Base64.getEncoder().encodeToString((SECRET + ":").getBytes(StandardCharsets.UTF_8));
                String path = exchange.getRequestURI().getRawPath().substring("/v1/payments/".length());
                boolean post = exchange.getRequestMethod().equals("POST");
                calls.add(!post ? "GET" : path.equals("confirm") ? "POST confirm" : "POST cancel");
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String reply;
                if (!auth.equals(exchange.getRequestHeaders().getFirst("Authorization"))) reply = "401 UNAUTHORIZED_KEY";
                else if (!post) reply = lookupError != null ? lookupError : show(decode(path));
                else reply = replies.computeIfAbsent(exchange.getRequestHeaders().getFirst("Idempotency-Key") + " " + path,
                        first -> write(path, body));
                if (post && loseReply) {
                    loseReply = false;
                    return;
                }
                int status = reply.startsWith("{") ? 200 : Integer.parseInt(reply.substring(0, 3));
                byte[] bytes = (status == 200 ? reply : "{\"code\":\"" + reply.substring(4) + "\",\"message\":\"private\"}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
    }

    /** The real gateway, pointed at this server. */
    public PaymentGateway gateway() { return gateway(SECRET); }

    public PaymentGateway gateway(String secret) {
        return new TossPaymentGateway(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                CLIENT_KEY, secret, Duration.ofSeconds(3));
    }

    public void status(String paymentKey, String order, long amount, String status) {
        payments.put(paymentKey, new Saved(order, amount, status, null));
    }

    public long count(String call) { return List.copyOf(calls).stream().filter(call::equals).count(); }

    private static String decode(String part) { return URLDecoder.decode(part, StandardCharsets.UTF_8); }

    private String write(String path, String body) {
        if (refuse != null) {
            String refused = refuse;
            refuse = null;
            return refused;
        }
        var sent = JSON.readTree(body);
        if (path.equals("confirm")) {
            String key = sent.get("paymentKey").asString();
            if (payments.containsKey(key)) return "400 ALREADY_PROCESSED_PAYMENT";
            payments.put(key, new Saved(sent.get("orderId").asString(), sent.get("amount").asLong(), "DONE", null));
            return show(key);
        }
        String key = decode(path.substring(0, path.length() - "/cancel".length()));
        var found = payments.get(key);
        if (found == null) return "404 NOT_FOUND_PAYMENT";
        if (!found.status().equals("DONE")) return "400 ALREADY_CANCELED_PAYMENT";
        payments.put(key, new Saved(found.order(), found.amount(), "CANCELED", sent.get("cancelReason").asString()));
        return show(key);
    }

    private String show(String key) {
        var p = payments.get(key);
        if (p == null) return "404 NOT_FOUND_PAYMENT";
        var reply = JSON.createObjectNode().put("orderId", p.order()).put("paymentKey", key).put("currency", "KRW")
                .put("totalAmount", p.amount()).put("balanceAmount", p.status().equals("CANCELED") ? 0 : p.amount())
                .put("status", p.status()).put("method", "카드");
        reply.putObject("card").put("installmentPlanMonths", 0);
        if (p.cancelReason() == null) reply.putNull("cancels");
        else reply.putArray("cancels").addObject().put("cancelStatus", "DONE").put("cancelAmount", p.amount())
                .put("cancelReason", p.cancelReason());
        if (tamper != null) {
            for (String part : tamper.split(";")) {
                String[] change = part.split("=");
                reply.set(change[0], JSON.readTree(change[1]));
            }
        }
        return reply.toString();
    }

    @Override
    public void close() {
        server.stop(0);
        workers.shutdownNow();
    }
}
