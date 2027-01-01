package dev.jjs.payment.v1;

import dev.jjs.payment.PaymentGateway.Verdict;
import dev.jjs.payment.security.PaymentCaller;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.LoggerFactory;

/** Closes payments with the operators' account. Every condition is checked again in the statement that stores a closure. */
final class ClosureStore {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(ClosureStore.class);
    static final int GAP = 300;
    // Whatever once showed that the PG knows this approval. Only the PG can explain it.
    private static final String KNOWN = "('APPROVED','LISTED','PG_MISMATCH','PG_UNEXPECTED_CANCEL','PG_UNRESOLVED')";
    private static final String SEEN = """
            SELECT result_code AS code,recorded_at FROM payment_v1.lookup_history WHERE command_id=b.command_id
            UNION ALL SELECT result_code,recorded_at FROM payment_v1.payment_history WHERE command_id=b.command_id
            UNION ALL SELECT key_code,recorded_at FROM payment_v1.closure_checks WHERE command_id=b.command_id
            UNION ALL SELECT order_code,recorded_at FROM payment_v1.closure_checks WHERE command_id=b.command_id
            UNION ALL SELECT list_code,recorded_at FROM payment_v1.closure_checks WHERE command_id=b.command_id
            """;
    // An approval outlives the PG's authentication and payment windows by then. A refund needs no such wait.
    private static final String DUE = """
            b.started_at<=now()-CASE b.action WHEN 'CONFIRM' THEN interval '40 minutes' ELSE interval '15 minutes' END
            """;
    final ApprovalStore base;

    ClosureStore(DataSource source, String digestSecret, String keySecret) {
        base = new ApprovalStore(source,digestSecret,keySecret);
    }

    record Case(ApprovalStore.Operation operation, String status, boolean finished, boolean closed, String provider,
                boolean due, boolean sameKey, boolean known, Integer remaining, OffsetDateTime now) {
        @Override public String toString() { return "Case[redacted]"; }
        V1Closure.Closing answer() {
            return new V1Closure.Closing(operation.payment(),operation.command(),operation.action(),status,closed);
        }
    }

    void hold(PaymentCaller c) {
        if (!base.db.sql("SELECT payment_v1.hold_operator(?,?,?,?)").params(c.project(),c.issuer(),c.client(),c.subject())
                .query(Boolean.class).single()) throw new V1Approval.Refused();
    }

    Case inspect(PaymentCaller c, UUID command) {
        return base.snapshot.execute(status -> {
            hold(c);
            return load(c.project(),command);
        });
    }

    private Case load(String project, UUID command) {
        return base.db.sql("""
                SELECT b.payment_id,b.action,b.status,b.finished_at IS NOT NULL AS finished,p.version,p.pg_order_id,p.amount,
                       m.provider,clock_timestamp() AS now,
                       EXISTS(SELECT 1 FROM payment_v1.closures c WHERE c.command_id=b.command_id) AS closed,
                """+DUE+"""
                       AS due,
                       (b.action='CANCEL' OR b.credential_ref=m.credential_ref) IS TRUE AS same_key,
                       (b.action='CONFIRM' AND EXISTS(SELECT 1 FROM (
                """+SEEN+") s WHERE s.code IN "+KNOWN+"""
                       )) AS known,
                       (SELECT ceil(extract(epoch FROM c.recorded_at-now())+?)::int FROM payment_v1.closure_checks c
                        WHERE c.command_id=b.command_id AND c.passed AND NOT EXISTS (SELECT 1 FROM payment_v1.closure_checks n
                              WHERE n.command_id=c.command_id AND n.number>c.number)) AS remaining
                FROM payment_v1.commands b
                JOIN payment_v1.payments p ON (p.project_id,p.payment_id)=(b.project_id,b.payment_id)
                JOIN payment_v1.merchant_accounts m USING(merchant_id)
                WHERE b.command_id=? AND b.project_id=? AND b.action IN ('CONFIRM','CANCEL')
                """).params(GAP,command,project).query((r,n) -> {
                    UUID payment = r.getObject("payment_id",UUID.class);
                    boolean finished = r.getBoolean("finished");
                    return new Case(new ApprovalStore.Operation(project,payment,command,r.getLong("version"),
                            r.getString("pg_order_id"),finished ? null : base.paymentKey(project,payment),r.getLong("amount"),
                            r.getString("action")),r.getString("status"),finished,r.getBoolean("closed"),r.getString("provider"),
                            r.getBoolean("due"),r.getBoolean("same_key"),r.getBoolean("known"),
                            r.getObject("remaining",Integer.class),r.getObject("now",OffsetDateTime.class));
                }).optional().orElseThrow(ApprovalStore.Missing::new);
    }

    /** Kept whatever the answer was. Simultaneous checks of one command get the same number, and only one is stored. */
    int record(PaymentCaller c, Case open, PgEvidence e, UUID trace) {
        return base.db.sql("""
                INSERT INTO payment_v1.closure_checks(command_id,number,key_code,order_code,reference_payment,reference_code,
                    list_code,pg_status,pg_amount,pg_balance,project_id,issuer,subject,trace_id,began_at)
                SELECT ?,coalesce(max(number),0)+1,?,?,?,?,?,?,?,?,?,?,?,?,? FROM payment_v1.closure_checks WHERE command_id=?
                RETURNING number
                """).params(open.operation.command(),e.key().code(),e.order(),e.reference(),e.known(),e.list(),e.status(),
                        e.amount(),e.balance(),c.project(),c.issuer(),c.subject(),trace,open.now,open.operation.command())
                .query(Integer.class).single();
    }

    /** Lets the lookup that already may settle this payment do so now. */
    void hurry(UUID command) {
        base.db.sql("UPDATE payment_v1.lookups SET due_at=now() WHERE command_id=? AND lease IS NULL").param(command).update();
    }

    /** Empty while one more check is needed. Someone else's final result is returned as it is. */
    Optional<V1Closure.Closing> close(PaymentCaller c, Case checked, int number, String reason, UUID trace) {
        var op = checked.operation;
        String outcome = op.action().equals("CONFIRM") ? "FAILED" : "CANCELED";
        var result = base.tx.execute(status -> {
            hold(c);
            base.db.sql("SELECT 1 FROM payment_v1.payments WHERE project_id=? AND payment_id=? FOR UPDATE")
                    .params(op.project(),op.payment()).query(Integer.class).single();
            var current = load(op.project(),op.command());
            if (current.finished) return Optional.of(current.answer());
            if (current.operation.version()!=op.version() || !current.sameKey) throw new ApprovalStore.Conflict("STATE_CONFLICT");
            int stored = base.db.sql("""
                    INSERT INTO payment_v1.closures(command_id,project_id,payment_id,outcome,reason_code,check_number,
                        issuer,subject,trace_id)
                    SELECT b.command_id,b.project_id,b.payment_id,?,?,c.number,?,?,?
                    FROM payment_v1.commands b JOIN payment_v1.closure_checks c USING(command_id)
                    LEFT JOIN payment_v1.closure_checks f ON f.command_id=c.command_id AND f.number=c.number-1
                    WHERE b.command_id=? AND c.number=? AND c.passed AND b.finished_at IS NULL AND
                    """+DUE+"""
                      AND (b.action='CANCEL' OR (f.passed AND f.recorded_at<=c.began_at-make_interval(secs => ?)
                        AND NOT EXISTS (SELECT 1 FROM (
                    """+SEEN+") s WHERE s.code IN "+KNOWN+"""
                          OR (s.code IN ('PG_PENDING','PG_INVALID_RESPONSE') AND s.recorded_at>=f.recorded_at))))
                    """).params(outcome,reason,c.issuer(),c.subject(),trace,op.command(),number,GAP).update();
            if (stored==0) return Optional.<V1Closure.Closing>empty();
            base.db.sql("INSERT INTO payment_v1.closure_rechecks(command_id) VALUES (?)").param(op.command()).update();
            base.finish(op,new Verdict(outcome,outcome.equals("FAILED") ? "CLOSED_NOT_FOUND" : "CLOSED_CANCELED"),trace);
            return Optional.of(new V1Closure.Closing(op.payment(),op.command(),op.action(),outcome,true));
        });
        if (result.isPresent() && result.get().closedByOperator())
            LOG.warn("Unresolved {} closed by an operator as {}: command {}",op.action(),outcome,op.command());
        return result;
    }
}
