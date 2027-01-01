package dev.jjs.payment.v1;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.jjs.payment.security.PaymentCaller;
import dev.jjs.payment.security.PaymentRegistry;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

public final class V1Store implements PaymentRegistry {
    private final JdbcClient db;

    V1Store(JdbcClient db) {
        this.db = db;
    }

    // Apply the live client and scope checks in the same statement as each authorized read.
    private static final String ACCESS = """
            WITH access AS (
                SELECT p.project_id, p.revision, p.verify_url, c.issuer, c.purpose, c.worker_subject, s.scope
                FROM payment_v1.projects p
                JOIN payment_v1.clients c USING (project_id)
                JOIN payment_v1.client_scopes s USING (project_id,client_id,issuer,purpose)
                WHERE p.enabled AND c.enabled AND c.issuer=:issuer AND c.azp=:client
                  AND c.audience='payment-api'
                  AND ((c.purpose='CUSTOMER' AND s.scope IN ('payments:read','payments:create',
                                                           'payments:confirm','payments:cancel','payments:reconcile'))
                    OR (c.purpose='WORKER' AND s.scope='payment-events:read')
                    OR (c.purpose='OPERATOR' AND s.scope='payments:close'))
            )
            """;

    @Override
    public Registration resolve(String issuer, String client) {
        return db.sql(ACCESS + """
                SELECT project_id,purpose,worker_subject,string_agg(scope,' ')
                FROM access GROUP BY project_id,purpose,worker_subject
                """)
                .param("issuer",issuer).param("client",client)
                .query((rs,n) -> new Registration(rs.getString(1), PaymentCaller.Purpose.valueOf(rs.getString(2)),
                        rs.getString(3),Set.of(rs.getString(4).split(" ")))).optional().orElse(null);
    }

    record Snapshot(UUID paymentId, String externalOrderId, long amount, String currency, String status,
                    String operation, String outcome, List<String> allowedActions) {}

    static Snapshot snapshot(UUID id, String order, long amount, String status, String action) {
        String outcome = switch (status) {
            case "READY" -> "CREATED";
            case "CONFIRMING","CANCELING","UNKNOWN" -> "PENDING";
            case "FAILED" -> "CONFIRM_REJECTED";
            case "CANCELED" -> "CANCELED";
            case "PAID" -> action.equals("CANCEL") ? "CANCEL_REJECTED" : "APPROVED";
            default -> throw new IllegalStateException("Unknown payment state");
        };
        return new Snapshot(id,order,amount,"KRW",status,action.equals("CREATE") ? null : action,outcome,List.of());
    }

    record Checker(String url, String client, String audience, String credentialRef) {}
    record Owned(Snapshot snapshot, String member, long reservation, long revision, Checker checker) {}

    Optional<Owned> owned(PaymentCaller caller, UUID id) {
        return owned(caller,id,"payments:read");
    }

    Optional<Owned> owned(PaymentCaller caller, UUID id, String scope) {
        if (caller.purpose()!=PaymentCaller.Purpose.CUSTOMER) return Optional.empty();
        return read(ACCESS + """
                SELECT p.external_order_id, p.amount, p.status, cmd.action, o.member_ref,
                       p.reservation_version, a.revision, a.verify_url, k.azp, k.audience, k.credential_ref
                FROM access a
                JOIN payment_v1.payments p ON p.project_id=a.project_id
                JOIN payment_v1.owners o ON (o.project_id,o.owner_id)=(p.project_id,p.owner_id)
                JOIN payment_v1.commands cmd ON (cmd.project_id,cmd.payment_id,cmd.command_id)
                    =(p.project_id,p.payment_id,p.current_command_id)
                LEFT JOIN payment_v1.clients k ON k.project_id=a.project_id AND k.enabled
                    AND k.purpose='ORDER_CHECK' AND k.issuer=a.issuer
                    AND EXISTS (SELECT 1 FROM payment_v1.client_scopes s
                                WHERE s.client_id=k.client_id AND s.scope='orders:verify')
                WHERE a.purpose='CUSTOMER' AND a.scope=:scope AND a.project_id=:project AND p.payment_id=:id
                  AND o.issuer=a.issuer AND o.subject=:subject
                """, caller, id).param("scope",scope).query((rs,n) -> {
                    var snapshot = snapshot(id,rs.getString("external_order_id"),rs.getLong("amount"),
                            rs.getString("status"),rs.getString("action"));
                    var checker = new Checker(rs.getString("verify_url"),rs.getString("azp"),
                            rs.getString("audience"),rs.getString("credential_ref"));
                    return new Owned(snapshot,rs.getString("member_ref"),rs.getLong("reservation_version"),
                            rs.getLong("revision"),checker);
                }).optional();
    }

    record Event(UUID eventId, int schemaVersion, String projectId, UUID paymentId, String externalOrderId,
                 String eventType, long sequence, long amount, String currency, Instant occurredAt,
                 // Absent from approval events, whose published shape must not change.
                 @JsonInclude(JsonInclude.Include.NON_NULL) UUID cancelIntentId) {}

    Optional<Event> event(PaymentCaller caller, UUID id) {
        return event(caller,id,0);
    }

    Optional<Event> event(PaymentCaller caller, UUID id, long sequence) {
        if (caller.purpose()!=PaymentCaller.Purpose.WORKER) return Optional.empty();
        return read(ACCESS + """
                SELECT e.schema_version,e.payment_id,p.external_order_id,e.event_type,e.sequence,
                       p.amount,p.currency,e.occurred_at,e.event_id,b.cancel_intent
                FROM access a
                JOIN payment_v1.result_outbox e ON e.project_id=a.project_id
                JOIN payment_v1.payments p ON (p.project_id,p.payment_id)=(e.project_id,e.payment_id)
                JOIN payment_v1.commands b ON (b.project_id,b.payment_id,b.command_id)=(e.project_id,e.payment_id,e.command_id)
                WHERE a.purpose='WORKER' AND a.project_id=:project AND a.worker_subject=:subject AND ((:seq=0 AND e.event_id=:id) OR (e.payment_id=:id AND e.sequence=:seq))
                """, caller, id).param("seq",sequence).query((rs,n) -> new Event(rs.getObject(9,UUID.class),rs.getInt(1),caller.project(),rs.getObject(2,UUID.class),
                        rs.getString(3),rs.getString(4),rs.getLong(5),rs.getLong(6),rs.getString(7),
                        rs.getObject(8, OffsetDateTime.class).toInstant(),
                        rs.getObject(10,UUID.class))).optional();
    }

    private JdbcClient.StatementSpec read(String sql, PaymentCaller caller, UUID id) {
        return db.sql(sql).param("issuer",caller.issuer()).param("client",caller.client())
                .param("project",caller.project()).param("subject",caller.subject()).param("id",id);
    }
}
