package dev.jjs.payment;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.slf4j.spi.LoggingEventBuilder;

import static org.slf4j.event.Level.*;

// Only server-generated identifiers, controlled codes and measurements belong in these fields.
// Never pass a Payment, gateway payload, user input or exception to the logger.
final class PaymentLog {
    private static final Logger LOG = LoggerFactory.getLogger(PaymentLog.class);

    private PaymentLog() {}

    private static LoggingEventBuilder event(Level level, String name) {
        // Logback renders a missing message as "null" immediately before the first key.
        return LOG.atLevel(level).setMessage("").addKeyValue("event", name);
    }

    private static void write(LoggingEventBuilder line, UUID trace, Payment p) {
        line.addKeyValue("traceId", trace).addKeyValue("paymentId", p.id());
        if (p.operationId() != null) line.addKeyValue("operationId", p.operationId());
        line.log();
    }

    private static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    static void http(UUID trace, String method, String route, int status, long start) {
        Level level = status >= 500 ? ERROR : status >= 400 ? WARN : INFO;
        event(level, "http_completed").addKeyValue("method", method).addKeyValue("route", route)
                .addKeyValue("status", status).addKeyValue("durationMs", elapsed(start))
                .addKeyValue("traceId", trace).log();
    }

    static void error(UUID trace, String code) {
        event("STORAGE_UNAVAILABLE".equals(code) ? ERROR : WARN, "api_error")
                .addKeyValue("code", code).addKeyValue("traceId", trace).log();
    }

    static void committed(UUID trace, Payment p, String action, Payment.Status previous, String code) {
        Level level = switch (p.status()) {
            case UNKNOWN, FAILED -> WARN;
            default -> INFO;
        };
        var line = event(level, "payment_committed").addKeyValue("action", action)
                .addKeyValue("from", previous == null ? "NONE" : previous.name())
                .addKeyValue("to", p.status()).addKeyValue("code", code)
                .addKeyValue("amount", p.amount()).addKeyValue("version", p.version());
        write(line, trace, p);
    }

    static void duplicate(UUID trace, Payment p, String action) {
        write(event(INFO, "duplicate_request").addKeyValue("action", action)
                .addKeyValue("status", p.status()), trace, p);
    }

    static void skipped(UUID trace, Payment p) {
        write(event(DEBUG, "lookup_skipped").addKeyValue("status", p.status()), trace, p);
    }

    static void pgStarted(UUID trace, Payment p, String action) {
        write(event(INFO, "pg_started").addKeyValue("action", action)
                .addKeyValue("operation", p.operation()), trace, p);
    }

    static void pgFinished(UUID trace, Payment p, String action, long start, PaymentGateway.Result result,
                           PaymentGateway.Issue issue) {
        String outcome = issue != null ? issue.name() : safeStatus(result);
        Level level = issue != null || outcome.equals("PG_INVALID_RESPONSE") || outcome.equals("UNRECOGNIZED")
                ? WARN : INFO;
        var line = event(level, "pg_finished")
                .addKeyValue("action", action).addKeyValue("outcome", outcome)
                .addKeyValue("durationMs", elapsed(start));
        write(line, trace, p);
    }

    private static String safeStatus(PaymentGateway.Result result) {
        if (result == null || result.status() == null) return "PG_INVALID_RESPONSE";
        return switch (result.status()) {
            case "DONE", "ABORTED", "EXPIRED", "READY", "IN_PROGRESS", "CANCELED",
                    "PARTIAL_CANCELED" -> result.status();
            default -> "UNRECOGNIZED";
        };
    }
}
