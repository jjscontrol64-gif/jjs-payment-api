package dev.jjs.payment.v1;

import dev.jjs.payment.PaymentGateway;
import dev.jjs.payment.PaymentGateway.Verdict;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Settles approvals and cancellations whose customer never came back. It looks results up first.
 * An approval is never sent again. A cancellation may be, if switched on, as the identical request and at most three times.
 * Suspended projects and members do not stop it, because the money may already have moved.
 */
final class LookupRecovery {
    // After the first lookup: about 2, 5, 15 and 40 minutes from the start, then every six hours.
    private static final int[] DELAYS = {30,180,600,1500};
    private static final int LATER = 21600;
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(LookupRecovery.class);
    private final ApprovalStore store;
    private final PaymentGateway gateway;
    private final long staleAfter;
    private final boolean resend;

    LookupRecovery(ApprovalStore store, PaymentGateway gateway, Duration staleAfter, boolean resend) {
        this.store = store;
        this.gateway = gateway;
        this.staleAfter = staleAfter.toSeconds();
        this.resend = resend;
    }

    record Job(UUID command, UUID lease, int attempt) {}
    private record Open(ApprovalStore.Operation operation, boolean unknown) {
        @Override public String toString() { return "Open[redacted]"; }
    }

    @Scheduled(fixedDelay=5000)
    public void poll() {
        try {
            enroll();
            for (int i=0; i<20; i++) {
                var next = claim();
                if (next.isEmpty()) break;
                String code = look(next.get());
                // Further lookups would only extend the limit. The rest stay due for the next round.
                if (code.equals(PaymentGateway.Issue.PG_RATE_LIMITED.name())) return;
            }
            for (int i=0; i<20; i++) {
                var closed = claimClosed();
                if (closed.isEmpty()) break;
                recheck(closed.get());
            }
        } catch (RuntimeException unavailable) {
            LOG.warn("Lookup recovery unavailable; unfinished leases will expire");
        }
    }

    // One gateway is connected at a time. Never look up another provider's payment through it.
    private void enroll() {
        store.db.sql("""
                INSERT INTO payment_v1.lookups(command_id,project_id,payment_id)
                SELECT b.command_id,b.project_id,b.payment_id FROM payment_v1.commands b
                JOIN payment_v1.payments p ON (p.project_id,p.payment_id,p.current_command_id)
                                             =(b.project_id,b.payment_id,b.command_id)
                JOIN payment_v1.merchant_accounts m USING(merchant_id)
                WHERE b.finished_at IS NULL AND b.action IN ('CONFIRM','CANCEL') AND m.provider=?
                  AND b.started_at<=now()-make_interval(secs => ?)
                  AND NOT EXISTS (SELECT 1 FROM payment_v1.lookups l WHERE l.command_id=b.command_id)
                ORDER BY b.started_at LIMIT 100 ON CONFLICT DO NOTHING
                """).params(gateway.provider(),staleAfter).update();
    }

    // The lease outlives the longest gateway call. A crash only delays the next lookup.
    Optional<Job> claim() {
        return store.db.sql("""
                WITH candidate AS (
                    SELECT l.command_id FROM payment_v1.lookups l JOIN payment_v1.commands b USING(command_id)
                    JOIN payment_v1.payments p ON (p.project_id,p.payment_id)=(b.project_id,b.payment_id)
                    JOIN payment_v1.merchant_accounts m USING(merchant_id)
                    WHERE b.finished_at IS NULL AND l.due_at<=now() AND m.provider=?
                    ORDER BY l.due_at,l.command_id LIMIT 1 FOR UPDATE OF l SKIP LOCKED
                )
                UPDATE payment_v1.lookups l SET attempts=attempts+1,lease=gen_random_uuid(),
                    due_at=now()+interval '120 seconds'
                FROM candidate c WHERE c.command_id=l.command_id RETURNING l.command_id,l.lease,l.attempts
                """).param(gateway.provider())
                .query((r,n) -> new Job(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getInt(3))).optional();
    }

    /** Statements commit one by one. The lookup itself holds neither a connection nor a lock. */
    String look(Job job) {
        UUID trace = UUID.randomUUID();
        Verdict verdict;
        try {
            var open = open(job);
            var op = open.operation;
            verdict = V1Approval.judge(op,() -> gateway.lookup(op.paymentKey(),op.command()));
            // The approval is intact and shows no cancellation. The first lookup may just be too early.
            if (resend && job.attempt>1 && verdict.code().equals("CANCEL_PENDING")) verdict = resend(job,op,verdict,trace);
            // Repeating an unresolved answer would only grow the payment history. lookup_history keeps it.
            if (!verdict.status().equals("UNKNOWN") || !open.unknown) store.finish(op,verdict,trace);
        } catch (RuntimeException failure) {
            verdict = new Verdict("UNKNOWN","UNAVAILABLE");
        }
        plan(job,verdict.code(),trace);
        return verdict.code();
    }

    /** Records the attempt, sends the original request once more and looks up an unclear reply. */
    private Verdict resend(Job job, ApprovalStore.Operation op, Verdict pending, UUID trace) {
        // Open it before the record, so an unreadable reason uses up no attempt.
        var sealed = store.db.sql("""
                SELECT sealed_reason FROM payment_v1.cancel_requests WHERE command_id=? AND sealed_reason IS NOT NULL
                """).param(op.command()).query(byte[].class).optional();
        if (sealed.isEmpty()) return pending;
        String reason = store.openReason(op.command(),sealed.get());
        // Renewing the lease locks it against a successor and covers the two calls below.
        var number = store.db.sql("""
                WITH held AS (
                    UPDATE payment_v1.lookups SET due_at=now()+interval '120 seconds'
                    WHERE command_id=? AND lease=? RETURNING command_id
                ), sent AS (
                    SELECT count(*)::int AS times FROM payment_v1.cancel_resends WHERE command_id=?
                )
                INSERT INTO payment_v1.cancel_resends(command_id,number,trace_id)
                SELECT b.command_id,sent.times+1,? FROM held CROSS JOIN sent
                JOIN payment_v1.commands b USING(command_id)
                JOIN payment_v1.cancel_requests r USING(command_id)
                JOIN payment_v1.payments p ON (p.project_id,p.payment_id)=(b.project_id,b.payment_id)
                JOIN payment_v1.merchant_accounts m USING(merchant_id)
                WHERE sent.times<3 AND b.finished_at IS NULL AND b.started_at>now()-interval '14 days'
                  AND m.credential_ref=r.credential_ref
                RETURNING number
                """).params(job.command,job.lease,job.command,trace).query(Integer.class).optional();
        if (number.isEmpty()) return pending;
        var reply = V1Approval.judge(op,() -> gateway.cancel(
                new PaymentGateway.Cancellation(op.command(),op.paymentKey(),reason)));
        store.db.sql("UPDATE payment_v1.cancel_resends SET result_code=? WHERE command_id=? AND number=?")
                .params(reply.code(),op.command(),number.get()).update();
        if (!reply.status().equals("UNKNOWN") || reply.code().equals(PaymentGateway.Issue.PG_RATE_LIMITED.name())) return reply;
        return V1Approval.judge(op,() -> gateway.lookup(op.paymentKey(),op.command()));
    }

    private Optional<Job> claimClosed() {
        return store.db.sql("""
                WITH candidate AS (
                    SELECT r.command_id FROM payment_v1.closure_rechecks r JOIN payment_v1.closures c USING(command_id)
                    JOIN payment_v1.payments p ON (p.project_id,p.payment_id)=(c.project_id,c.payment_id)
                    JOIN payment_v1.merchant_accounts m USING(merchant_id)
                    WHERE r.finished_at IS NULL AND r.due_at<=now() AND m.provider=?
                    ORDER BY r.due_at,r.command_id LIMIT 1 FOR UPDATE OF r SKIP LOCKED
                )
                UPDATE payment_v1.closure_rechecks r SET attempts=attempts+1,lease=gen_random_uuid(),
                    due_at=now()+interval '120 seconds'
                FROM candidate c WHERE c.command_id=r.command_id RETURNING r.command_id,r.lease,r.attempts
                """).param(gateway.provider()).query((r,n) -> new Job(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getInt(3))).optional();
    }

    /** Looks once more, a day after an operator closed a payment. It only reports, and never changes the payment. */
    private void recheck(Job job) {
        UUID trace = UUID.randomUUID();
        String code = "UNAVAILABLE";
        boolean answered = false;
        try {
            record Closed(ApprovalStore.Operation operation, String outcome) {}
            var closed = store.db.sql("""
                    SELECT p.project_id,p.payment_id,p.version,p.pg_order_id,p.amount,b.action,c.outcome
                    FROM payment_v1.closures c JOIN payment_v1.commands b USING(command_id)
                    JOIN payment_v1.payments p ON (p.project_id,p.payment_id)=(c.project_id,c.payment_id)
                    WHERE c.command_id=?
                    """).param(job.command).query((r,n) -> {
                        String project = r.getString("project_id");
                        UUID payment = r.getObject("payment_id",UUID.class);
                        return new Closed(new ApprovalStore.Operation(project,payment,job.command,r.getLong("version"),
                                r.getString("pg_order_id"),store.paymentKey(project,payment),r.getLong("amount"),
                                r.getString("action")),r.getString("outcome"));
                    }).single();
            var evidence = PgEvidence.gather(store,gateway,closed.operation);
            code = evidence.code();
            boolean agrees = evidence.absent() || code.equals(PgEvidence.ELSEWHERE)
                    || evidence.key().status().equals(closed.outcome);
            answered = agrees || !evidence.unanswered() && !evidence.unproven();
            if (answered && !agrees) store.contradict(closed.operation,closed.outcome,code,trace);
        } catch (RuntimeException failure) {
            answered = false;
        }
        int current = store.db.sql("""
                UPDATE payment_v1.closure_rechecks SET lease=NULL,result_code=?,due_at=now()+interval '1 hour',
                    finished_at=CASE WHEN ? THEN clock_timestamp() END
                WHERE command_id=? AND lease=?
                """).params(code,answered,job.command,job.lease).update();
        if (current==1 && !answered && job.attempt==3)
            LOG.warn("Recheck of a closed payment is still unanswered: command {} last result {}",job.command,code);
    }

    private Open open(Job job) {
        return store.db.sql("""
                SELECT p.project_id,p.payment_id,p.version,p.pg_order_id,p.amount,p.status,b.action
                FROM payment_v1.lookups l
                JOIN payment_v1.commands b ON b.command_id=l.command_id
                JOIN payment_v1.payments p ON (p.project_id,p.payment_id,p.current_command_id)
                                             =(b.project_id,b.payment_id,b.command_id)
                WHERE l.command_id=? AND l.lease=?
                """).params(job.command,job.lease).query((r,n) -> {
                    String project = r.getString("project_id");
                    UUID payment = r.getObject("payment_id",UUID.class);
                    return new Open(new ApprovalStore.Operation(project,payment,job.command,r.getLong("version"),
                            r.getString("pg_order_id"),store.paymentKey(project,payment),r.getLong("amount"),
                            r.getString("action")),"UNKNOWN".equals(r.getString("status")));
                }).single();
    }

    private void plan(Job job, String code, UUID trace) {
        int delay = job.attempt<=DELAYS.length ? DELAYS[job.attempt-1] : LATER;
        delay += ThreadLocalRandom.current().nextInt(delay/10+1);
        int current = store.db.sql("""
                WITH planned AS (
                    UPDATE payment_v1.lookups SET lease=NULL,due_at=now()+make_interval(secs => ?)
                    WHERE command_id=? AND lease=? RETURNING command_id,attempts
                )
                INSERT INTO payment_v1.lookup_history(command_id,attempt,result_code,trace_id)
                SELECT command_id,attempts,?,? FROM planned
                """).params(delay,job.command,job.lease,code,trace).update();
        if (current==0) return;
        // An approval expires at the PG by then. A cancellation never does, so people should hear about it earlier.
        store.db.sql("""
                UPDATE payment_v1.lookups l SET alerted_at=now() FROM payment_v1.commands b
                WHERE l.command_id=? AND l.alerted_at IS NULL AND b.command_id=l.command_id AND b.finished_at IS NULL
                  AND b.started_at<=now()-CASE b.action WHEN 'CONFIRM' THEN interval '40 minutes' ELSE interval '15 minutes' END
                RETURNING b.action
                """).param(job.command).query(String.class).optional()
                .ifPresent(action -> LOG.warn("Unresolved {} needs review: command {} last result {}",action,job.command,code));
    }
}
