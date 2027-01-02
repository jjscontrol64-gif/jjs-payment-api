package dev.jjs.payment.v1;

import dev.jjs.payment.PaymentGateway.Verdict;
import dev.jjs.payment.security.PaymentCaller;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Every method is one short transaction. None of them waits for a project or the PG. */
final class ApprovalStore {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(ApprovalStore.class);
    final JdbcClient db;
    private final V1Store owned;
    final TransactionTemplate snapshot;
    final TransactionTemplate tx;
    private final SecretKeySpec digests;
    private final SecretKeySpec vault;

    ApprovalStore(DataSource source, String digestSecret, String keySecret) {
        if (digestSecret.equals(keySecret)) throw new IllegalStateException("Separate approval secrets required");
        db = JdbcClient.create(source);
        owned = new V1Store(db);
        var manager = new DataSourceTransactionManager(source);
        snapshot = new TransactionTemplate(manager);
        snapshot.setIsolationLevel(TransactionTemplate.ISOLATION_REPEATABLE_READ);
        tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionTemplate.ISOLATION_READ_COMMITTED);
        tx.setTimeout(8);
        digests = V1Crypto.key(digestSecret,"HmacSHA256");
        vault = V1Crypto.key(keySecret,"AES");
    }

    record Confirm(UUID attempt, String pgOrder, String paymentKey, long amount, UUID key) {
        @Override public String toString() { return "Confirm[redacted]"; }
    }

    record Target(V1Store.Owned row, UUID owner, UUID client, String pgOrder, String orderName, String provider,
                  long version, UUID command) {
        String status() { return row.snapshot().status(); }
    }

    /** The command an idempotency key already names, if any. */
    record Keyed(UUID command, boolean sameRequest) {}

    record Candidate(Target target, Keyed keyed) {}

    record Attempt(UUID paymentId, UUID attemptId, Instant expiresAt, String pgOrderId, String orderName,
                   long amount, String currency, String publicClientKey) {
        @Override public String toString() { return "Attempt[redacted]"; }
    }

    /** A committed claim. It keeps its own identity so the result can be stored without the customer's access. */
    record Operation(String project, UUID payment, UUID command, long version, String pgOrder, String paymentKey,
                     long amount, String action) {
        @Override public String toString() { return "Operation[redacted]"; }
    }

    static class Missing extends RuntimeException {}
    static class Changed extends RuntimeException {}
    static class Conflict extends RuntimeException {
        final String code;
        Conflict(String code) { super(code); this.code = code; }
    }

    Candidate inspect(PaymentCaller caller, UUID id, String scope, Confirm request) {
        return snapshot.execute(status -> {
            var target = load(caller,id,scope);
            return new Candidate(target,request==null ? null : keyed(target,caller,request));
        });
    }

    Target load(PaymentCaller c, UUID id, String scope) {
        var row = owned.owned(c,id,scope).orElseThrow(Missing::new);
        return db.sql("""
                SELECT p.owner_id,p.pg_order_id,p.order_name,p.version,p.current_command_id,m.provider,a.client_id
                FROM payment_v1.payments p JOIN payment_v1.merchant_accounts m USING(merchant_id)
                JOIN payment_v1.clients a ON a.project_id=p.project_id AND a.issuer=? AND a.azp=?
                WHERE p.project_id=? AND p.payment_id=?
                """).params(c.issuer(),c.client(),c.project(),id).query((r,n) -> new Target(row,
                        r.getObject("owner_id",UUID.class),r.getObject("client_id",UUID.class),
                        r.getString("pg_order_id"),r.getString("order_name"),r.getString("provider"),
                        r.getLong("version"),r.getObject("current_command_id",UUID.class))).single();
    }

    private Keyed keyed(Target t, PaymentCaller c, Confirm request) {
        return keyed(t,c,"CONFIRM",request.key,requestDigest(t,request));
    }

    Keyed keyed(Target t, PaymentCaller c, String action, UUID key, byte[] request) {
        return db.sql("""
                SELECT command_id,payment_id,request_digest FROM payment_v1.commands
                WHERE project_id=? AND client_id=? AND owner_id=? AND action=? AND key_digest=?
                """).params(c.project(),t.client,t.owner,action,digest("key:"+key)).query((r,n) -> new Keyed(
                        r.getObject("command_id",UUID.class),
                        paymentId(t).equals(r.getObject("payment_id",UUID.class))
                            && Arrays.equals(request,r.getBytes("request_digest")))).optional().orElse(null);
    }

    byte[] digest(String value) { return V1Crypto.digest(digests,value); }

    private byte[] requestDigest(Target t, Confirm r) {
        // Only the last field can contain the separator.
        return digest("CONFIRM|"+paymentId(t)+"|"+r.attempt+"|"+r.pgOrder+"|"+r.amount+"|"+r.paymentKey);
    }

    static UUID paymentId(Target t) { return t.row.snapshot().paymentId(); }

    // Registration, then payment. Every writer takes locks in this order and compares what the project confirmed.
    void hold(PaymentCaller c, String scope, Target checked) {
        if (!db.sql("SELECT payment_v1.hold_access(?,?,?,?)").params(c.project(),c.issuer(),c.client(),scope)
                .query(Boolean.class).single()) throw new Missing();
        db.sql("SELECT 1 FROM payment_v1.payments WHERE project_id=? AND payment_id=? FOR UPDATE")
                .params(c.project(),paymentId(checked)).query(Integer.class).single();
        if (!checked.equals(load(c,paymentId(checked),scope))) throw new Changed();
    }

    Attempt issue(PaymentCaller c, Target checked, Duration ttl, String browserKey) {
        return tx.execute(status -> {
            hold(c,"payments:confirm",checked);
            db.sql("""
                    UPDATE payment_v1.attempts SET closed_at=statement_timestamp(),
                        state=CASE WHEN expires_at<=statement_timestamp() THEN 'EXPIRED' ELSE 'REPLACED' END
                    WHERE project_id=? AND payment_id=? AND state='ISSUED'
                    """).params(c.project(),paymentId(checked)).update();
            UUID id = UUID.randomUUID();
            var expires = db.sql("""
                    INSERT INTO payment_v1.attempts(attempt_digest,project_id,payment_id,owner_id,issued_at,expires_at)
                    VALUES (?,?,?,?,statement_timestamp(),statement_timestamp()+make_interval(secs => ?)) RETURNING expires_at
                    """).params(digest("attempt:"+id),c.project(),paymentId(checked),checked.owner,ttl.toSeconds())
                    .query(OffsetDateTime.class).single();
            var p = checked.row.snapshot();
            return new Attempt(p.paymentId(),id,expires.toInstant(),checked.pgOrder,checked.orderName,p.amount(),
                    p.currency(),browserKey);
        });
    }

    Operation claim(PaymentCaller c, Candidate checked, Confirm request, UUID trace) {
        var t = checked.target;
        UUID id = paymentId(t);
        return tx.execute(status -> {
            hold(c,"payments:confirm",t);
            if (keyed(t,c,request)!=null) throw new Changed();
            byte[] keyDigest = digest("pg-key:"+request.paymentKey);
            if (db.sql("SELECT EXISTS(SELECT 1 FROM payment_v1.payments WHERE pg_key_digest=?)").param(keyDigest)
                    .query(Boolean.class).single()) throw new Conflict("STATE_CONFLICT");
            UUID command = UUID.randomUUID();
            byte[] attempt = digest("attempt:"+request.attempt);
            // An expired attempt is unusable even when nothing has marked it EXPIRED yet.
            if (db.sql("""
                    UPDATE payment_v1.attempts SET state='CONSUMED',closed_at=statement_timestamp(),consumed_by=?
                    WHERE attempt_digest=? AND project_id=? AND payment_id=? AND owner_id=? AND state='ISSUED'
                      AND statement_timestamp()>=issued_at AND statement_timestamp()<expires_at
                    """).params(command,attempt,c.project(),id,t.owner).update()!=1) throw new Conflict("ATTEMPT_CONFLICT");
            db.sql("""
                    INSERT INTO payment_v1.commands(command_id,project_id,payment_id,owner_id,issuer,client_id,
                        action,key_digest,request_digest,digest_version,attempt_digest,status,credential_ref)
                    SELECT ?,p.project_id,p.payment_id,?,?,?,'CONFIRM',?,?,1,?,'CONFIRMING',m.credential_ref
                    FROM payment_v1.payments p JOIN payment_v1.merchant_accounts m USING(merchant_id)
                    WHERE p.project_id=? AND p.payment_id=?
                    """).params(command,t.owner,c.issuer(),t.client,digest("key:"+request.key),
                            requestDigest(t,request),attempt,c.project(),id).update();
            String ref = "db:"+UUID.randomUUID();
            db.sql("INSERT INTO payment_v1.pg_keys(key_ref,project_id,payment_id,sealed) VALUES (?,?,?,?)")
                    .params(ref,c.project(),id,V1Crypto.seal(vault,request.paymentKey,binding(c.project(),id,ref))).update();
            db.sql("""
                    UPDATE payment_v1.payments SET status='CONFIRMING',current_command_id=?,pg_key_ref=?,pg_key_digest=?,
                        version=version+1,updated_at=clock_timestamp() WHERE project_id=? AND payment_id=?
                    """).params(command,ref,keyDigest,c.project(),id).update();
            var op = new Operation(c.project(),id,command,t.version+1,t.pgOrder,request.paymentKey,
                    t.row.snapshot().amount(),"CONFIRM");
            history(op,op.version,"READY","CONFIRMING","CLAIMED",trace);
            return op;
        });
    }

    private static String binding(String project, UUID payment, String ref) { return project+"|"+payment+"|"+ref; }

    String paymentKey(String project, UUID payment) {
        return db.sql("""
                SELECT k.key_ref,k.sealed FROM payment_v1.pg_keys k JOIN payment_v1.payments p
                    ON p.pg_key_ref=k.key_ref AND p.project_id=k.project_id AND p.payment_id=k.payment_id
                WHERE p.project_id=? AND p.payment_id=?
                """).params(project,payment).query((r,n) ->
                        V1Crypto.open(vault,r.getBytes("sealed"),binding(project,payment,r.getString("key_ref")))).single();
    }

    byte[] sealReason(UUID command, String reason) { return V1Crypto.seal(vault,reason,"cancel-reason|"+command); }
    String openReason(UUID command, byte[] sealed) { return V1Crypto.open(vault,sealed,"cancel-reason|"+command); }

    /** Selects an unresolved approval or cancellation for a read-only PG lookup. It never makes a payment claimable again. */
    Operation recover(PaymentCaller c, Target checked, Duration staleAfter) {
        return tx.execute(status -> {
            hold(c,"payments:reconcile",checked);
            return db.sql("""
                    SELECT p.status='UNKNOWN' OR b.started_at<=clock_timestamp()-make_interval(secs => ?) AS due,b.action
                    FROM payment_v1.payments p
                    JOIN payment_v1.commands b ON b.command_id=p.current_command_id AND b.action IN ('CONFIRM','CANCEL')
                    WHERE p.project_id=? AND p.payment_id=? AND p.status IN ('CONFIRMING','CANCELING','UNKNOWN')
                    """).params(staleAfter.toSeconds(),c.project(),paymentId(checked)).query((r,n) -> {
                        if (!r.getBoolean("due")) throw new Conflict("STATE_CONFLICT");
                        return new Operation(c.project(),paymentId(checked),checked.command,checked.version,
                                checked.pgOrder,paymentKey(c.project(),paymentId(checked)),
                                checked.row.snapshot().amount(),r.getString("action"));
                    }).optional().orElseThrow(() -> new Conflict("STATE_CONFLICT"));
        });
    }

    /** Stores a PG reply for the same command only. Customer or project suspension does not discard it. */
    void finish(Operation op, Verdict verdict, UUID trace) {
        record Row(String status, long version, long sequence) {}
        // Stays null unless the command already had a final result.
        String stored = tx.execute(status -> {
            var row = db.sql("""
                    SELECT status,version,last_sequence AS sequence FROM payment_v1.payments
                    WHERE project_id=? AND payment_id=? AND current_command_id=? FOR UPDATE
                    """).params(op.project,op.payment,op.command).query(Row.class).optional().orElse(null);
            if (row==null || !List.of("CONFIRMING","CANCELING","UNKNOWN").contains(row.status))
                return db.sql("SELECT status FROM payment_v1.commands WHERE command_id=? AND finished_at IS NOT NULL")
                        .param(op.command).query(String.class).optional().orElse(null);
            boolean settled = !verdict.status().equals("UNKNOWN");
            // A late final reply may settle a newer UNKNOWN. A late unresolved reply adds nothing.
            if (!settled && row.version!=op.version) return null;
            db.sql("""
                    UPDATE payment_v1.commands SET status=?,finished_at=CASE WHEN ? THEN clock_timestamp() END
                    WHERE command_id=?
                    """).params(verdict.status(),settled,op.command).update();
            long sequence = row.sequence+(settled ? 1 : 0);
            db.sql("""
                    UPDATE payment_v1.payments SET status=?,version=version+1,last_sequence=?,updated_at=clock_timestamp()
                    WHERE project_id=? AND payment_id=?
                    """).params(verdict.status(),sequence,op.project,op.payment).update();
            history(op,row.version+1,row.status,verdict.status(),verdict.code(),trace);
            if (settled) {
                db.sql("""
                        INSERT INTO payment_v1.result_outbox(event_id,project_id,payment_id,command_id,event_type,sequence)
                        SELECT ?,project_id,payment_id,command_id,event_type,? FROM payment_v1.commands WHERE command_id=?
                        """).params(UUID.randomUUID(),sequence,op.command).update();
            }
            return null;
        });
        if (stored==null) return;
        boolean differs = !verdict.status().equals("UNKNOWN") ? !verdict.status().equals(stored)
                : stored.equals("FAILED") && verdict.code().equals("PG_UNEXPECTED_CANCEL");
        if (differs) contradict(op,stored,verdict.code(),trace);
    }

    /** A final result is never changed afterwards. The disagreement is kept and reported once for a person to judge. */
    void contradict(Operation op, String stored, String seen, UUID trace) {
        if (db.sql("""
                INSERT INTO payment_v1.contradictions(command_id,stored_status,seen_code,trace_id) VALUES (?,?,?,?)
                ON CONFLICT DO NOTHING
                """).params(op.command,stored,seen,trace).update()==1)
            LOG.warn("Final {} contradicts the PG: command {} stored {} seen {}",op.action,op.command,stored,seen);
    }

    void history(Operation op, long version, String before, String after, String code, UUID trace) {
        db.sql("INSERT INTO payment_v1.payment_history VALUES (?,?,?,?,?,?,?,?,clock_timestamp())")
                .params(op.project,op.payment,version,op.command,before,after,code,trace).update();
    }

    /** The result of one command as currently visible to its owner, not whatever the payment did later. */
    V1Store.Snapshot result(PaymentCaller c, UUID id, String scope, UUID command) {
        return snapshot.execute(status -> {
            var p = load(c,id,scope).row.snapshot();
            return db.sql("SELECT status,action FROM payment_v1.commands WHERE project_id=? AND payment_id=? AND command_id=?")
                    .params(c.project(),id,command).query((r,n) -> V1Store.snapshot(id,p.externalOrderId(),p.amount(),
                            r.getString("status"),r.getString("action"))).single();
        });
    }
}
