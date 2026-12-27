package dev.jjs.payment.v1;

import dev.jjs.payment.security.PaymentCaller;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

final class CreationStore {
    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final SecretKeySpec secret;

    CreationStore(DataSource source, String encoded) {
        db = JdbcClient.create(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.setIsolationLevel(TransactionTemplate.ISOLATION_REPEATABLE_READ);
        byte[] bytes = Base64.getDecoder().decode(encoded);
        if (bytes.length!=32) throw new IllegalStateException("Invalid digest configuration");
        secret = new SecretKeySpec(bytes,"HmacSHA256");
    }

    private byte[] digest(String value) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(secret);
            return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    record Order(String external, String member, long version, long amount, UUID key) {
        @Override public String toString() { return "Order[redacted]"; }
    }

    record Candidate(UUID client, UUID merchant, UUID owner, V1Store.Owned row, boolean keyed, boolean conflict) {
        boolean fresh() { return row.snapshot().paymentId()==null; }
    }

    Candidate inspect(PaymentCaller caller, Order order) {
        return tx.execute(status -> lookup(caller,order));
    }

    // Prefer the original target of a reused key. Authorize that target before reporting conflicts.
    private Candidate lookup(PaymentCaller c, Order o) {
        var found = db.sql("""
                SELECT a.client_id, m.merchant_id, u.owner_id, u.subject, u.issuer,
                       p.revision,p.verify_url,k.azp,k.audience,k.credential_ref,
                       b.payment_id AS keyed,b.request_digest,t.payment_id AS ordered
                FROM payment_v1.projects p
                JOIN payment_v1.clients a USING(project_id)
                JOIN payment_v1.client_scopes s USING(project_id,client_id,issuer,purpose)
                LEFT JOIN payment_v1.project_merchants m ON m.project_id=p.project_id AND m.for_new_orders
                LEFT JOIN payment_v1.clients k ON k.project_id=p.project_id AND k.enabled
                    AND k.purpose='ORDER_CHECK' AND k.issuer=a.issuer
                    AND EXISTS (SELECT 1 FROM payment_v1.client_scopes v
                                WHERE v.client_id=k.client_id AND v.scope='orders:verify')
                LEFT JOIN payment_v1.owners u ON u.project_id=p.project_id AND u.member_ref=?
                LEFT JOIN payment_v1.commands b ON b.project_id=p.project_id AND b.owner_id=u.owner_id
                    AND b.client_id=a.client_id AND b.action='CREATE' AND b.key_digest=?
                LEFT JOIN payment_v1.payments t ON t.project_id=p.project_id AND t.external_order_id=?
                WHERE p.project_id=? AND p.enabled AND a.enabled AND a.purpose='CUSTOMER'
                    AND a.issuer=? AND a.azp=? AND a.audience='payment-api' AND s.scope='payments:create'
                """).params(o.member,digest("key:"+o.key),o.external,c.project(),c.issuer(),c.client())
                .query((r,n) -> {
                    UUID owner = r.getObject("owner_id",UUID.class);
                    if (owner!=null && (!c.subject().equals(r.getString("subject"))
                            || !c.issuer().equals(r.getString("issuer")))) throw new Missing();
                    UUID id = r.getObject("keyed",UUID.class);
                    boolean keyed = id!=null;
                    if (!keyed) id = r.getObject("ordered",UUID.class);
                    var checker = new V1Store.Checker(r.getString("verify_url"),r.getString("azp"),
                            r.getString("audience"),r.getString("credential_ref"));
                    var snapshot = new V1Store.Snapshot(id,o.external,o.amount,"KRW","READY",null,"CREATED",List.of());
                    return new Candidate(r.getObject("client_id",UUID.class),r.getObject("merchant_id",UUID.class),
                            owner,new V1Store.Owned(snapshot,o.member,o.version,r.getLong("revision"),checker),
                            keyed,keyed && !java.util.Arrays.equals(requestDigest(o),r.getBytes("request_digest")));
                }).optional().orElseThrow(Missing::new);
        if (found.fresh()) return found;
        var row = new V1Store(db).owned(c,found.row.snapshot().paymentId(),"payments:create").orElseThrow(Missing::new);
        if (!row.member().equals(o.member)) throw new Missing();
        return new Candidate(found.client,found.merchant,found.owner,row,found.keyed,
                found.conflict || !row.snapshot().externalOrderId().equals(o.external)
                || row.snapshot().amount()!=o.amount || row.reservation()!=o.version);
    }

    private byte[] requestDigest(Order o) {
        // Reference syntax excludes the separator.
        return digest("CREATE|"+o.external+"|"+o.member+"|"+o.version+"|"+o.amount+"|KRW");
    }

    static class Missing extends RuntimeException {}
    static class Changed extends RuntimeException {}

    V1Store.Snapshot save(PaymentCaller c, Order o, Candidate checked, UUID trace) {
        return tx.execute(status -> {
            if (!checked.equals(lookup(c,o))) throw new Changed();
            if (checked.keyed) return checked.row.snapshot();
            UUID owner = checked.owner;
            UUID id = checked.row.snapshot().paymentId();
            UUID command = UUID.randomUUID();
            if (checked.fresh()) {
                if (owner==null) {
                    owner = UUID.randomUUID();
                    db.sql("INSERT INTO payment_v1.owners(project_id,owner_id,issuer,subject,member_ref) VALUES (?,?,?,?,?)")
                            .params(c.project(),owner,c.issuer(),c.subject(),o.member).update();
                }
                id = UUID.randomUUID();
                db.sql("""
                        INSERT INTO payment_v1.payments(payment_id,project_id,owner_id,merchant_id,external_order_id,
                            pg_order_id,order_name,reservation_version,amount,currency,status,current_command_id)
                        VALUES (?,?,?,?,?,?,?,?,?,'KRW','READY',?)
                        """).params(id,c.project(),owner,checked.merchant,o.external,"PG-"+UUID.randomUUID(),
                                c.project()+" order",o.version,o.amount,command).update();
            }
            db.sql("""
                    INSERT INTO payment_v1.commands(command_id,project_id,payment_id,owner_id,issuer,client_id,
                        action,key_digest,request_digest,digest_version,status,started_at,finished_at)
                    VALUES (?,?,?,?,?,?,'CREATE',?,?,1,'READY',now(),now())
                    """).params(command,c.project(),id,owner,c.issuer(),checked.client,
                            digest("key:"+o.key),requestDigest(o)).update();
            if (!checked.fresh()) return checked.row.snapshot();
            db.sql("""
                    INSERT INTO payment_v1.payment_history
                    VALUES (?,?,0,?,NULL,'READY','CREATED',?,now())
                    """).params(c.project(),id,command,trace).update();
            return new V1Store.Snapshot(id,o.external,o.amount,"KRW","READY",null,"CREATED",List.of());
        });
    }
}
