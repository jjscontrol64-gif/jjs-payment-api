package dev.jjs.payment.v1;

import dev.jjs.payment.security.PaymentCaller;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.util.Collections;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@RestController
@ConditionalOnProperty(name="payments.v1.creation.enabled", havingValue="true")
class V1Creation {
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final CreationStore store;
    private final OrderReadVerifier orders;

    V1Creation(CreationStore store, OrderReadVerifier orders) {
        this.store = store;
        this.orders = orders;
    }

    @PostMapping("/v1/payments")
    ResponseEntity<?> create(@AuthenticationPrincipal PaymentCaller caller, HttpServletRequest request,
                             @RequestAttribute UUID traceId) {
        CreationStore.Order order;
        try {
            order = parse(request);
        } catch (IOException | IllegalArgumentException | tools.jackson.core.JacksonException invalid) {
            return error(400,"INVALID_REQUEST",traceId);
        }
        try {
            for (int attempt=0; attempt<3; attempt++) {
                var candidate = store.inspect(caller,order);
                if (candidate.fresh() && candidate.merchant()==null) break;
                var decision = orders.verify(caller,candidate.row(),candidate.fresh() ? "CREATE" : "REPLAY");
                switch (decision) {
                    case MISSING -> throw new CreationStore.Missing();
                    case INACTIVE -> { return error(403,"FORBIDDEN",traceId); }
                    case UNAVAILABLE -> { return error(503,"UNAVAILABLE",traceId); }
                    case AMOUNT_MISMATCH -> { return error(400,decision.name(),traceId); }
                    case RESERVATION_CONFLICT, STATE_CONFLICT -> {
                        if (candidate.fresh() && !store.inspect(caller,order).fresh()) continue;
                        return error(409,decision.name(),traceId);
                    }
                    case ALLOW -> {
                        if (candidate.conflict()) return error(409,"IDEMPOTENCY_CONFLICT",traceId);
                        try {
                            var snapshot = store.save(caller,order,candidate,traceId);
                            return candidate.fresh()
                                    ? ResponseEntity.created(URI.create("/v1/payments/"+snapshot.paymentId())).body(snapshot)
                                    : ResponseEntity.ok(snapshot);
                        } catch (CreationStore.Changed | DuplicateKeyException | TransientDataAccessException race) {
                            // Restart authorization after rollback. Never retry an external payment operation.
                        }
                    }
                }
            }
        } catch (CreationStore.Missing denied) {
            return error(404,"NOT_FOUND",traceId);
        } catch (DataAccessException | TransactionException unavailable) {
            // Do not expose SQL or credentials.
        }
        return error(503,"UNAVAILABLE",traceId);
    }

    private static ResponseEntity<?> error(int status, String code, UUID trace) {
        return ResponseEntity.status(status).body(new V1Reads.Error(code,"Payment registration failed",trace));
    }

    private static CreationStore.Order parse(HttpServletRequest request) throws IOException {
        UUID key = key(request);
        var body = json(request);
        if (body.size()!=5 || !"KRW".equals(body.path("currency").asString())) throw new IllegalArgumentException();
        return new CreationStore.Order(ref(body.path("externalOrderId")),ref(body.path("memberRef")),
                number(body.path("reservationVersion")),number(body.path("amount")),key);
    }

    static UUID key(HttpServletRequest request) {
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        UUID key = keys.size()==1 ? V1Reads.parse(keys.get(0)) : null;
        if (key==null) throw new IllegalArgumentException();
        return key;
    }

    static JsonNode json(HttpServletRequest request) throws IOException {
        if (request.getContentType()==null
                || !MediaType.APPLICATION_JSON.includes(MediaType.parseMediaType(request.getContentType())))
            throw new IllegalArgumentException();
        byte[] bytes = request.getInputStream().readNBytes(8193);
        if (bytes.length>8192 || bytes.length==0) throw new IllegalArgumentException();
        var body = JSON.readTree(bytes);
        if (!body.isObject()) throw new IllegalArgumentException();
        return body;
    }

    private static String ref(JsonNode node) {
        if (!node.isString() || !node.asString().matches("[A-Za-z0-9._:-]{1,128}")) throw new IllegalArgumentException();
        return node.asString();
    }

    static long number(JsonNode node) {
        if (!node.isIntegralNumber() || !node.canConvertToLong() || node.asLong()<1
                || node.asLong()>9007199254740991L) throw new IllegalArgumentException();
        return node.asLong();
    }
}
