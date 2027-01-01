package dev.jjs.payment.v1;

import java.net.URI;
import java.sql.Array;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

/**
 * Tells a person about payments that no longer settle by themselves. Every round compares what the database says now
 * with what was already told, so nothing depends on a log line that is written once.
 * It never calls the PG and cannot change a payment, a lookup or a delivery.
 */
class PaymentAlerts implements AutoCloseable {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(PaymentAlerts.class);
    private static final int[] DELAYS = {10,30,60,300,900};
    private static final int LISTED = 5;
    private static final Map<String,String> NAMES = Map.of(
            "APPROVAL_UNRESOLVED","승인 미확정",
            "CANCELLATION_UNRESOLVED","취소 미확정",
            "RESULT_UNDELIVERED","결과 미전달",
            "RESULT_CONTRADICTED","확정 결과와 PG 불일치",
            "LOOKUP_STALLED","자동 조회 멈춤",
            "RECHECK_UNANSWERED","종결 뒤 재확인 실패",
            "CLOSED_BY_OPERATOR","담당자 종결");
    private static final Map<String,String> LEVELS = Map.of("URGENT","긴급","TODAY","당일","INFO","정보");
    private static final Map<String,String> NOTICES = Map.of("OPENED","발생","CHANGED","변경","REPEATED","계속","RESOLVED","해소");

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final RestClient http;
    private final String environment;
    private final URI channel;
    private final URI signal;
    private ScheduledExecutorService worker;
    private Instant quietUntil = Instant.MIN;

    PaymentAlerts(DataSource source, RestClient http, String environment, String channel, String signal) {
        this.db = JdbcClient.create(source);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        this.http = http;
        this.environment = environment;
        this.channel = local(channel);
        this.signal = local(signal);
        if (this.channel.equals(this.signal)) throw new IllegalStateException("Alerts and the signal need separate receivers");
    }

    // No real messenger is connected. An address is a credential of its own, so it is never logged or repeated.
    private static URI local(String address) {
        if (address==null || !address.matches("https?://127[.]0[.]0[.]1:[0-9]{1,5}/[A-Za-z0-9/_-]*"))
            throw new IllegalStateException("Expected a local test receiver for alerts");
        return URI.create(address);
    }

    /** A thread of its own. A slow receiver must not hold back lookups or result delivery. */
    PaymentAlerts start(Duration every) {
        worker = Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = new Thread(task,"payment-alerts");
            thread.setDaemon(true);
            return thread;
        });
        // Lookups and deliveries that waited for this start go first.
        worker.scheduleWithFixedDelay(this::round,every.toMillis(),every.toMillis(),TimeUnit.MILLISECONDS);
        return this;
    }

    @Override public void close() {
        if (worker!=null) worker.shutdownNow();
    }

    record Notice(long number, int seq, int attempt, UUID lease, String type, String kind, String level, String project,
                  int count, int quarantined, OffsetDateTime since, List<UUID> subjects, OffsetDateTime now) {}
    private record Reply(int status, int retryAfter) {}

    /** The signal says that the check ran and that nothing waits to be told. Its absence is noticed outside this server. */
    void round() {
        try {
            check();
            deliver();
            if (!stuck()) signal();
        } catch (RuntimeException unavailable) {
            LOG.warn("Alert check unavailable; no signal is sent");
        }
    }

    // One server at a time. Otherwise a payment could change between two halves of a comparison.
    private void alone() {
        db.sql("SELECT pg_advisory_xact_lock(hashtext('payment_v1.alerts'))").query((r,n) -> 0).single();
    }

    void check() {
        tx.executeWithoutResult(status -> {
            alone();
            // A closure is told once. It stays open a little so that several closures share a message.
            db.sql("""
                    WITH done AS (
                        UPDATE payment_v1.alerts a SET ended_at=now()
                        WHERE level='INFO' AND ended_at IS NULL AND notice IS NULL AND sent_at<=now()-interval '5 minutes'
                          AND NOT EXISTS (SELECT 1 FROM payment_v1.alert_items i WHERE i.number=a.number AND i.told_seq IS NULL)
                        RETURNING number
                    )
                    UPDATE payment_v1.alert_items i SET ended_at=now() FROM done d WHERE i.number=d.number
                    """).update();
            db.sql("""
                    UPDATE payment_v1.alert_items i SET ended_at=now() WHERE ended_at IS NULL AND NOT EXISTS (
                        SELECT 1 FROM payment_v1.alert_conditions c
                        WHERE (c.kind,c.subject,c.detail)=(i.kind,i.subject,i.detail))
                    """).update();
            // Getting worse is news even after someone acknowledged it.
            db.sql("""
                    WITH changed AS (
                        UPDATE payment_v1.alert_items i SET stage=c.stage,
                            told_seq=CASE WHEN c.stage>i.stage THEN NULL ELSE i.told_seq END,
                            acked_at=CASE WHEN c.stage>i.stage THEN NULL ELSE i.acked_at END
                        FROM payment_v1.alert_conditions c
                        WHERE (c.kind,c.subject,c.detail)=(i.kind,i.subject,i.detail) AND i.ended_at IS NULL AND c.stage<>i.stage
                        RETURNING i.number,i.stage
                    )
                    UPDATE payment_v1.alerts a SET raised=true FROM (SELECT DISTINCT number FROM changed WHERE stage=1) c
                    WHERE a.number=c.number
                    """).update();
            db.sql("""
                    INSERT INTO payment_v1.alerts(kind,project_id,level)
                    SELECT DISTINCT c.kind,c.project_id,c.level FROM payment_v1.alert_conditions c
                    WHERE NOT EXISTS (SELECT 1 FROM payment_v1.alerts a
                        WHERE (a.kind,a.project_id)=(c.kind,c.project_id) AND a.ended_at IS NULL)
                    """).update();
            db.sql("""
                    INSERT INTO payment_v1.alert_items(number,kind,subject,detail,stage,since)
                    SELECT a.number,c.kind,c.subject,c.detail,c.stage,c.since FROM payment_v1.alert_conditions c
                    JOIN payment_v1.alerts a ON (a.kind,a.project_id)=(c.kind,c.project_id) AND a.ended_at IS NULL
                    WHERE NOT EXISTS (SELECT 1 FROM payment_v1.alert_items i
                        WHERE (i.kind,i.subject,i.detail)=(c.kind,c.subject,c.detail) AND i.ended_at IS NULL)
                    """).update();
            // Several at once look like a PG outage. The level never falls again while the alert is open.
            db.sql("""
                    UPDATE payment_v1.alerts a SET level='URGENT',raised=true
                    WHERE kind IN ('APPROVAL_UNRESOLVED','CANCELLATION_UNRESOLVED') AND level='TODAY' AND ended_at IS NULL
                      AND (SELECT count(*) FROM payment_v1.alert_items i WHERE i.number=a.number AND i.ended_at IS NULL)>=5
                    """).update();
            // A notice nobody can have seen is dropped. An attempted one may have arrived, so its end is told.
            db.sql("""
                    WITH over AS (
                        SELECT number,level<>'INFO' AND (sent_seq>0 OR attempts>0) AS seen FROM payment_v1.alerts a
                        WHERE ended_at IS NULL AND NOT EXISTS (SELECT 1 FROM payment_v1.alert_items i
                            WHERE i.number=a.number AND i.ended_at IS NULL)
                    )
                    UPDATE payment_v1.alerts a SET ended_at=now(),raised=false,lease=NULL,attempts=0,
                        seq=seq+seen::int,notice=CASE WHEN seen THEN 'RESOLVED' END,
                        noticed_at=CASE WHEN seen THEN now() END,due_at=CASE WHEN seen THEN now() END
                    FROM over o WHERE o.number=a.number
                    """).update();
            db.sql("""
                    WITH open AS (
                        SELECT a.number,a.level,a.seq,a.raised,a.sent_at,bool_or(i.told_seq IS NULL) AS untold,
                               bool_or(i.acked_at IS NULL OR i.acked_at<=now()-interval '7 days') AS waiting
                        FROM payment_v1.alerts a JOIN payment_v1.alert_items i USING(number)
                        WHERE a.ended_at IS NULL AND a.notice IS NULL AND i.ended_at IS NULL
                        GROUP BY a.number
                    ), next AS (
                        SELECT number,CASE WHEN seq=0 THEN 'OPENED'
                            WHEN raised OR untold AND sent_at<=now()-interval '5 minutes' THEN 'CHANGED'
                            WHEN waiting AND level='URGENT' AND sent_at<=now()-interval '4 hours'
                              OR waiting AND level='TODAY' AND sent_at<=now()-interval '24 hours' THEN 'REPEATED' END AS notice
                        FROM open
                    )
                    UPDATE payment_v1.alerts a SET notice=n.notice,noticed_at=now(),due_at=now(),attempts=0,seq=seq+1
                    FROM next n WHERE n.number=a.number AND n.notice IS NOT NULL
                    """).update();
        });
    }

    private void deliver() {
        if (Instant.now().isBefore(quietUntil)) return;
        for (int i=0; i<50; i++) {
            var next = claim();
            if (next.isEmpty()) return;
            var reply = send(next.get());
            finish(next.get(),reply.status,reply.retryAfter);
            // They all use one receiver. The rest stay due for the next round.
            if (!accepted(reply.status)) {
                quietUntil = Instant.now().plusSeconds(reply.retryAfter);
                return;
            }
        }
    }

    /** Commits the attempt before anything leaves. A crash can repeat a notice under its number, but never lose it. */
    Optional<Notice> claim() {
        return tx.execute(status -> {
            alone();
            var number = db.sql("""
                    WITH candidate AS (
                        SELECT number FROM payment_v1.alerts WHERE notice IS NOT NULL AND due_at<=now()
                        ORDER BY level<>'URGENT',due_at,number LIMIT 1
                    ), claimed AS (
                        UPDATE payment_v1.alerts a SET lease=gen_random_uuid(),attempts=attempts+1,raised=false,
                            due_at=now()+interval '60 seconds'
                        FROM candidate c WHERE c.number=a.number RETURNING a.*
                    ), logged AS (
                        INSERT INTO payment_v1.alert_notices(number,seq,attempt,notice,outcome)
                        SELECT number,seq,attempts,notice,'SENDING' FROM claimed
                    )
                    SELECT number FROM claimed
                    """).query(Long.class).optional();
            if (number.isEmpty()) return Optional.empty();
            db.sql("""
                    UPDATE payment_v1.alert_items i SET told_seq=a.seq FROM payment_v1.alerts a
                    WHERE a.number=? AND i.number=a.number AND i.told_seq IS NULL AND i.ended_at IS NULL
                    """).param(number.get()).update();
            return Optional.of(db.sql("""
                    SELECT a.*,now() AS now,count(*) AS count,count(*) FILTER (WHERE i.stage=1 AND i.ended_at IS NULL) AS quarantined,min(i.since) AS since,
                           (array_agg(i.subject ORDER BY i.since,i.subject))[1:?] AS subjects
                    FROM payment_v1.alerts a JOIN payment_v1.alert_items i USING(number)
                    WHERE a.number=? AND (i.ended_at IS NULL OR a.ended_at IS NOT NULL) GROUP BY a.number
                    """).params(LISTED,number.get()).query((r,n) -> {
                        Array subjects = r.getArray("subjects");
                        return new Notice(r.getLong("number"),r.getInt("seq"),r.getInt("attempts"),
                                r.getObject("lease",UUID.class),r.getString("notice"),r.getString("kind"),r.getString("level"),
                                r.getString("project_id"),r.getInt("count"),r.getInt("quarantined"),
                                r.getObject("since",OffsetDateTime.class),Arrays.asList((UUID[])subjects.getArray()),
                                r.getObject("now",OffsetDateTime.class));
                    }).single());
        });
    }

    private Reply send(Notice notice) {
        try {
            return http.post().uri(channel).contentType(MediaType.APPLICATION_JSON).body(body(notice)).exchange((req,res) -> {
                String wait = res.getHeaders().getFirst("Retry-After");
                int seconds = wait!=null && wait.matches("[0-9]{1,5}") ? Math.min(Integer.parseInt(wait),3600) : 0;
                return new Reply(res.getStatusCode().value(),seconds);
            });
        } catch (RuntimeException failure) {
            return new Reply(0,0);
        }
    }

    /** Only identifiers this server made, fixed names, counts and times. */
    Map<String,Object> body(Notice n) {
        var body = new LinkedHashMap<String,Object>();
        body.put("environment",environment);
        body.put("number",n.number);
        body.put("sequence",n.seq);
        body.put("notice",n.type);
        body.put("situation",n.kind);
        body.put("level",n.level);
        body.put("project",n.project);
        body.put("count",n.count);
        body.put("quarantined",n.quarantined);
        body.put("since",n.since.toInstant().toString());
        body.put("subjects",n.subjects);
        long minutes = Math.max(0,Duration.between(n.since,n.now).toMinutes());
        String text = "[%s] %s %s · %s · %s %d건".formatted(environment,LEVELS.get(n.level),NOTICES.get(n.type),
                NAMES.get(n.kind),n.project,n.count);
        if (n.quarantined>0) text += " (격리 %d건)".formatted(n.quarantined);
        text += " · 가장 오래된 것 %d분 전 · 알림 %d-%d · 절차 payment-alerts.md".formatted(minutes,n.number,n.seq);
        body.put("text",text);
        return body;
    }

    private static boolean accepted(int status) { return status>=200 && status<300; }

    /** Never gives up. A receiver that stays broken stops the signal, and someone hears about it another way. */
    int finish(Notice notice, int status, int retryAfter) {
        boolean sent = accepted(status);
        int delay = Math.max(DELAYS[Math.min(notice.attempt,DELAYS.length)-1],retryAfter);
        int updated = db.sql("""
                WITH finished AS (
                    UPDATE payment_v1.alerts SET lease=NULL,
                        notice=CASE WHEN ? THEN NULL ELSE notice END,noticed_at=CASE WHEN ? THEN NULL ELSE noticed_at END,
                        due_at=CASE WHEN ? THEN NULL ELSE now()+make_interval(secs => ?) END,
                        sent_seq=CASE WHEN ? THEN seq ELSE sent_seq END,sent_at=CASE WHEN ? THEN now() ELSE sent_at END
                    WHERE number=? AND lease=? RETURNING number
                )
                INSERT INTO payment_v1.alert_notices(number,seq,attempt,notice,outcome,http_status)
                SELECT number,?,?,?,?,NULLIF(?,0) FROM finished
                """).params(sent,sent,sent,delay,sent,sent,notice.number,notice.lease,
                        notice.seq,notice.attempt,notice.type,sent ? "SENT" : "FAILED",status).update();
        if (!sent) LOG.warn("Alert {} notice {} was not accepted: attempt {} status {}",
                notice.number,notice.seq,notice.attempt,status);
        return updated;
    }

    private boolean stuck() {
        return db.sql("SELECT EXISTS (SELECT 1 FROM payment_v1.alerts WHERE noticed_at<=now()-interval '10 minutes')")
                .query(Boolean.class).single();
    }

    private void signal() {
        try {
            http.post().uri(signal).contentType(MediaType.APPLICATION_JSON).body(Map.of("environment",environment))
                    .exchange((req,res) -> res.getStatusCode().value());
        } catch (RuntimeException failure) {
            // Its absence is the message.
        }
    }
}
