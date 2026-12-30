package dev.jjs.payment.v1;

import dev.jjs.payment.security.PaymentCaller;
import java.util.UUID;
import javax.sql.DataSource;

/** Claims full cancellations with its own account. Results are stored like approvals, by command. */
final class CancellationStore {
    private static final String SCOPE = "payments:cancel";
    final ApprovalStore base;

    CancellationStore(DataSource source, String digestSecret, String keySecret) {
        base = new ApprovalStore(source,digestSecret,keySecret);
    }

    /** The intent is the project's hold and also the idempotency key. */
    record Cancel(UUID intent, String reason) {
        @Override public String toString() { return "Cancel[redacted]"; }
    }

    ApprovalStore.Candidate inspect(PaymentCaller caller, UUID id, Cancel request) {
        return base.snapshot.execute(status -> {
            var target = base.load(caller,id,SCOPE);
            return new ApprovalStore.Candidate(target,keyed(target,caller,request));
        });
    }

    private ApprovalStore.Keyed keyed(ApprovalStore.Target t, PaymentCaller c, Cancel request) {
        return base.keyed(t,c,"CANCEL",request.intent,requestDigest(t,request));
    }

    private byte[] requestDigest(ApprovalStore.Target t, Cancel request) {
        return base.digest("CANCEL|"+ApprovalStore.paymentId(t)+"|"+request.reason);
    }

    ApprovalStore.Operation claim(PaymentCaller c, ApprovalStore.Candidate checked, Cancel request, UUID trace) {
        var t = checked.target();
        UUID id = ApprovalStore.paymentId(t);
        return base.tx.execute(status -> {
            base.hold(c,SCOPE,t);
            if (keyed(t,c,request)!=null) throw new ApprovalStore.Changed();
            byte[] intent = base.digest("key:"+request.intent);
            // A hold is used once per payment, even through another registered client.
            if (base.db.sql("""
                    SELECT EXISTS(SELECT 1 FROM payment_v1.commands
                                  WHERE project_id=? AND payment_id=? AND action='CANCEL' AND key_digest=?)
                    """).params(c.project(),id,intent).query(Boolean.class).single())
                throw new ApprovalStore.Conflict("IDEMPOTENCY_CONFLICT");
            // Fail before claiming if the original PG key cannot be opened.
            String paymentKey = base.paymentKey(c.project(),id);
            UUID command = UUID.randomUUID();
            base.db.sql("""
                    INSERT INTO payment_v1.commands(command_id,project_id,payment_id,owner_id,issuer,client_id,
                        action,key_digest,request_digest,digest_version,status,cancel_intent)
                    VALUES (?,?,?,?,?,?,'CANCEL',?,?,1,'CANCELING',?)
                    """).params(command,c.project(),id,t.owner(),c.issuer(),t.client(),intent,
                            requestDigest(t,request),request.intent).update();
            // Only an identical request to the same PG key may ever be sent again.
            base.db.sql("""
                    INSERT INTO payment_v1.cancel_requests(command_id,project_id,payment_id,credential_ref,sealed_reason)
                    SELECT ?,p.project_id,p.payment_id,m.credential_ref,?
                    FROM payment_v1.payments p JOIN payment_v1.merchant_accounts m USING(merchant_id)
                    WHERE p.project_id=? AND p.payment_id=?
                    """).params(command,base.sealReason(command,request.reason),c.project(),id).update();
            base.db.sql("""
                    UPDATE payment_v1.payments SET status='CANCELING',current_command_id=?,
                        version=version+1,updated_at=clock_timestamp() WHERE project_id=? AND payment_id=?
                    """).params(command,c.project(),id).update();
            var op = new ApprovalStore.Operation(c.project(),id,command,t.version()+1,t.pgOrder(),paymentKey,
                    t.row().snapshot().amount(),"CANCEL");
            base.history(op,op.version(),"PAID","CANCELING","CLAIMED",trace);
            return op;
        });
    }
}
