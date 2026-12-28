package dev.jjs.payment.v1;

import java.net.URI;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.client.RestClient;

final class ResultDelivery {
    private static final int[] DELAYS = {10,30,60,300,900,1800,3600,10800,21600};
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(ResultDelivery.class);
    private final JdbcClient db;
    private final String issuer;
    private final Map<String,OrderReadVerifier.Target> targets;
    private final RestClient http;

    ResultDelivery(JdbcClient db, String issuer, Map<String,OrderReadVerifier.Target> targets, RestClient http) {
        this.db = db;
        this.issuer = issuer;
        this.targets = Map.copyOf(targets);
        this.http = http;
    }

    record Claim(UUID event, UUID lease, int attempt) {}
    record Message(V1Store.Event body, V1Store.Checker destination) {}

    @Scheduled(fixedDelay=1000)
    public void poll() {
        try {
            enqueue();
            for (int i=0;i<20;i++) {
                var next = claim();
                if (next.isEmpty()) break;
                Claim job = next.get();
                finish(job,send(job));
            }
        } catch (RuntimeException unavailable) {
            LOG.warn("Result delivery unavailable; unfinished leases will expire");
        }
    }

    void enqueue() {
        db.sql("""
            INSERT INTO payment_v1.deliveries(event_id)
            SELECT t.event_id FROM payment_v1.delivery_targets t
            WHERE NOT EXISTS (SELECT FROM payment_v1.deliveries d WHERE d.event_id=t.event_id)
            LIMIT 100 ON CONFLICT DO NOTHING
            """).update();
        int expired = db.sql("""
            WITH expired AS (
                UPDATE payment_v1.deliveries SET state='QUARANTINED',lease=NULL
                WHERE state='SENDING' AND attempts=10 AND due_at<=now() RETURNING event_id,attempts
            )
            INSERT INTO payment_v1.delivery_history(event_id,attempt,outcome)
            SELECT event_id,attempts,'LEASE_EXHAUSTED' FROM expired
            """).update();
        if (expired>0) LOG.warn("Quarantined {} expired result deliveries",expired);
    }

    Optional<Claim> claim() {
        return db.sql("""
            WITH candidate AS (
                SELECT d.event_id FROM payment_v1.deliveries d
                JOIN payment_v1.delivery_targets t USING(event_id)
                WHERE d.state IN ('READY','SENDING') AND d.due_at<=now() AND d.attempts<10
                ORDER BY d.due_at,d.event_id LIMIT 1 FOR UPDATE OF d SKIP LOCKED
            ), claimed AS (
                UPDATE payment_v1.deliveries d SET attempts=attempts+1,state='SENDING',
                    lease=gen_random_uuid(),due_at=now()+interval '60 seconds'
                FROM candidate c WHERE c.event_id=d.event_id RETURNING d.*
            ), logged AS (
                INSERT INTO payment_v1.delivery_history(event_id,attempt,outcome)
                SELECT event_id,attempts,'SENDING' FROM claimed
            )
            SELECT event_id,lease,attempts FROM claimed
            """).query((r,n)->new Claim(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getInt(3))).optional();
    }

    private Optional<Message> message(Claim job) {
        return db.sql("""
            SELECT t.* FROM payment_v1.delivery_targets t JOIN payment_v1.deliveries d USING(event_id)
            WHERE event_id=? AND issuer=? AND d.lease=? AND d.due_at>now()
            """).params(job.event,issuer,job.lease).query((r,n)->new Message(
                new V1Store.Event(job.event,r.getInt("schema_version"),r.getString("project_id"),
                        r.getObject("payment_id",UUID.class),r.getString("external_order_id"),r.getString("event_type"),
                        r.getLong("sequence"),r.getLong("amount"),r.getString("currency"),
                        r.getObject("occurred_at",OffsetDateTime.class).toInstant(),
                        r.getObject("cancel_intent",UUID.class)),
                new V1Store.Checker(r.getString("delivery_url"),r.getString("azp"),
                        r.getString("audience"),r.getString("credential_ref")))).optional();
    }

    // Each DB statement commits independently. Neither remote call holds a connection.
    int send(Claim job) {
        var current = message(job);
        if (current.isEmpty() || !issuer.startsWith("https://")) return 0;
        var msg = current.get();
        var target = targets.get(msg.body.projectId());
        if (target==null || target.secret()==null || target.secret().isBlank() ||
                !new V1Store.Checker(target.url(),target.client(),target.audience(),target.credentialRef())
                        .equals(msg.destination)) return 0;
        try {
            var uri = URI.create(target.url());
            if (!"https".equals(uri.getScheme()) || uri.getHost()==null || uri.getUserInfo()!=null ||
                    uri.getQuery()!=null || uri.getFragment()!=null ||
                    !"/internal/v1/payment-events".equals(uri.getRawPath())) return 0;
            var token = OrderReadVerifier.token(http,issuer,target,"payment-events:deliver");
            if (!current.equals(message(job))) return 0;
            return http.post().uri(uri).headers(h->h.setBearerAuth(token))
                    .contentType(MediaType.APPLICATION_JSON).body(msg.body)
                    .exchange((req,res)->res.getStatusCode().value());
        } catch (RuntimeException failure) {
            return 0;
        }
    }

    static String outcome(int status,int attempt) {
        if (status==204 || status==202) return "DELIVERED";
        boolean transientFailure = status==0 || status==401 || status==429 || status>=500;
        return transientFailure && attempt<10 ? "READY" : "QUARANTINED";
    }

    int finish(Claim job,int status) {
        String state = outcome(status,job.attempt);
        int delay = state.equals("READY") ? DELAYS[job.attempt-1] : 0;
        delay += ThreadLocalRandom.current().nextInt(delay/10+1);
        int updated = db.sql("""
            WITH finished AS (
                UPDATE payment_v1.deliveries SET state=?,lease=NULL,due_at=now()+? * interval '1 second'
                WHERE event_id=? AND lease=? AND due_at>now() RETURNING event_id,attempts,state
            )
            INSERT INTO payment_v1.delivery_history(event_id,attempt,outcome,http_status)
            SELECT event_id,attempts,state,NULLIF(?,0) FROM finished
            """).params(state,delay,job.event,job.lease,status).update();
        if (updated>0 && state.equals("QUARANTINED")) LOG.warn("Result delivery quarantined {}",job.event);
        return updated;
    }
}
