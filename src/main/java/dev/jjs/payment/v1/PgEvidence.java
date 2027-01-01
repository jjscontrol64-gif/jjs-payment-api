package dev.jjs.payment.v1;

import dev.jjs.payment.PaymentGateway;
import dev.jjs.payment.PaymentGateway.Verdict;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/**
 * Everything the PG says about one payment, read only. "Not found" also comes from a wrong key or environment,
 * so it counts only while a known payment of the same merchant and key can still be found.
 */
record PgEvidence(Verdict key, String order, UUID reference, String known, String list,
                  String status, Long amount, Long balance) {
    static final String ELSEWHERE = "CANCELED_ELSEWHERE";
    // No answer about the payment itself. Asking again later may help.
    private static final List<String> SILENT = List.of("RESPONSE_LOST","UNAVAILABLE","PG_AUTH","PG_TIMEOUT",
            "PG_RATE_LIMITED","PG_INVALID_RESPONSE");

    boolean absent() {
        return key.code().equals("NOT_FOUND") && "NOT_FOUND".equals(order) && "APPROVED".equals(known)
                && "NOT_LISTED".equals(list);
    }

    boolean unanswered() {
        return Stream.of(key.code(),order,known,list).filter(Objects::nonNull).anyMatch(SILENT::contains);
    }

    /** The PG has no trace of the payment, but this account could not find a payment it should know either. */
    boolean unproven() {
        return key.code().equals("NOT_FOUND")
                && (order==null || order.equals("NOT_FOUND") && !absent() && !"LISTED".equals(list));
    }

    /** The answer that decides, for records and alerts. */
    String code() {
        if (unproven()) return "REFERENCE_FAILED";
        if (!key.code().equals("NOT_FOUND") || absent()) return key.code();
        return order.equals("NOT_FOUND") ? list : order;
    }

    private record Known(ApprovalStore.Operation operation, Instant started) {
        @Override public String toString() { return "Known[redacted]"; }
    }

    static PgEvidence gather(ApprovalStore store, PaymentGateway gateway, ApprovalStore.Operation op) {
        var raw = new AtomicReference<PaymentGateway.Result>();
        var key = V1Approval.judge(op,() -> {
            raw.set(gateway.lookup(op.paymentKey(),op.command()));
            return raw.get();
        });
        var seen = raw.get();
        String status = seen==null ? null : seen.status();
        Long amount = seen==null ? null : seen.totalAmount();
        Long balance = seen==null ? null : seen.balanceAmount();
        if (op.action().equals("CANCEL")) {
            return new PgEvidence(elsewhere(op,seen) ? new Verdict("UNKNOWN",ELSEWHERE) : key,null,null,null,null,status,amount,balance);
        }
        if (!key.code().equals("NOT_FOUND")) return new PgEvidence(key,null,null,null,null,status,amount,balance);
        String order = V1Approval.judge(op,() -> gateway.lookupOrder(op.pgOrder(),op.command())).code();
        if (!order.equals("NOT_FOUND")) return new PgEvidence(key,order,null,null,null,null,null,null);
        var known = known(store,op);
        if (known==null) return new PgEvidence(key,order,null,"NO_REFERENCE",null,null,null,null);
        var ref = known.operation;
        String code = V1Approval.judge(ref,() -> gateway.lookup(ref.paymentKey(),ref.command())).code();
        if (code.equals("APPROVED")) code = V1Approval.judge(ref,() -> gateway.lookupOrder(ref.pgOrder(),ref.command())).code();
        String list = code.equals("APPROVED") ? listed(store,gateway,op,known) : null;
        return new PgEvidence(key,order,ref.payment(),code,list,null,null,null);
    }

    // The whole amount went back, but under no operation of ours. Our own late request could not refund it again.
    private static boolean elsewhere(ApprovalStore.Operation op, PaymentGateway.Result seen) {
        return seen!=null && op.pgOrder().equals(seen.orderId()) && op.paymentKey().equals(seen.paymentKey())
                && op.amount()==seen.totalAmount() && "KRW".equals(seen.currency()) && "CANCELED".equals(seen.status())
                && Long.valueOf(0).equals(seen.balanceAmount()) && seen.cancelStatus()==null && seen.cancelAmount()==null;
    }

    /** The period includes the known payment, which must therefore be listed. An incomplete list proves nothing. */
    private static String listed(ApprovalStore store, PaymentGateway gateway, ApprovalStore.Operation op, Known known) {
        var claimed = started(store,op.command());
        var from = (claimed.isBefore(known.started) ? claimed : known.started).minus(Duration.ofHours(1));
        var to = store.db.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single().toInstant();
        try {
            var orders = gateway.orders(from,to,op.command());
            if (orders.contains(op.pgOrder())) return "LISTED";
            return orders.contains(known.operation.pgOrder()) ? "NOT_LISTED" : "INCOMPLETE";
        } catch (PaymentGateway.Uncertain uncertain) {
            return uncertain.issue.name();
        } catch (RuntimeException failure) {
            return "UNAVAILABLE";
        }
    }

    private static Instant started(ApprovalStore store, UUID command) {
        return store.db.sql("SELECT started_at FROM payment_v1.commands WHERE command_id=?").param(command)
                .query(OffsetDateTime.class).single().toInstant();
    }

    /** The latest intact payment approved for the same merchant under the same PG key. */
    private static Known known(ApprovalStore store, ApprovalStore.Operation op) {
        return store.db.sql("""
                SELECT p.project_id,p.payment_id,p.version,p.pg_order_id,p.amount,b.command_id,b.started_at
                FROM payment_v1.commands own
                JOIN payment_v1.payments target ON (target.project_id,target.payment_id)=(own.project_id,own.payment_id)
                JOIN payment_v1.payments p ON p.merchant_id=target.merchant_id AND p.payment_id<>target.payment_id
                JOIN payment_v1.commands b ON b.command_id=p.current_command_id
                WHERE own.command_id=? AND p.status='PAID' AND b.action='CONFIRM' AND b.credential_ref=own.credential_ref
                ORDER BY b.finished_at DESC LIMIT 1
                """).param(op.command()).query((r,n) -> {
                    String project = r.getString("project_id");
                    UUID payment = r.getObject("payment_id",UUID.class);
                    return new Known(new ApprovalStore.Operation(project,payment,r.getObject("command_id",UUID.class),
                            r.getLong("version"),r.getString("pg_order_id"),store.paymentKey(project,payment),
                            r.getLong("amount"),"CONFIRM"),r.getObject("started_at",OffsetDateTime.class).toInstant());
                }).optional().orElse(null);
    }
}
