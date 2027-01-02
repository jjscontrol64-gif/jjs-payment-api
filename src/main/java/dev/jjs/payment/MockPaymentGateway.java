package dev.jjs.payment;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
@Profile("mock & !toss-test")
@Transactional(propagation = Propagation.NEVER)
class MockPaymentGateway implements PaymentGateway {
    private final JdbcClient db;
    private final boolean loseConfirm;
    private final boolean loseCancel;

    MockPaymentGateway(JdbcClient db, @Value("${payments.mock.lose-confirm-response}") boolean loseConfirm,
                       @Value("${payments.mock.lose-cancel-response}") boolean loseCancel) {
        this.db = db;
        this.loseConfirm = loseConfirm;
        this.loseCancel = loseCancel;
    }

    @Override
    public String provider() { return "MOCK"; }

    @Override
    public String browserKey() { return "mock-only"; }

    @Override
    public Result confirm(Approval approval) {
        logRequest("CONFIRM", approval.operationId());
        // Autocommit makes the PG decision durable before we simulate a lost reply.
        db.sql("""
                INSERT INTO mock_pg.approvals(operation_id, payment_key, order_id, amount, currency, status, balance_amount)
                VALUES (?, ?, ?, ?, 'KRW', 'DONE', ?) ON CONFLICT (operation_id) DO NOTHING
                """).params(approval.operationId(), approval.paymentKey(), approval.orderId(),
                        approval.amount(), approval.amount()).update();
        if (loseConfirm) {
            throw new Uncertain(Issue.RESPONSE_LOST);
        }
        return find(approval.paymentKey(), approval.operationId());
    }

    @Override
    public Result cancel(Cancellation request) {
        logRequest("CANCEL", request.operationId());
        // One autocommitted statement changes the balance and records the decision atomically.
        db.sql("""
                WITH decision AS (
                    UPDATE mock_pg.approvals
                    SET status = CASE WHEN reject_cancel THEN 'DONE' ELSE 'CANCELED' END,
                        balance_amount = CASE WHEN reject_cancel THEN amount ELSE 0 END
                    WHERE payment_key = ? AND status = 'DONE' AND balance_amount = amount
                      AND NOT EXISTS (SELECT 1 FROM mock_pg.cancellations WHERE operation_id = ?)
                    RETURNING payment_key, amount, reject_cancel
                )
                INSERT INTO mock_pg.cancellations(operation_id, payment_key, amount, reason, status, delay_visibility)
                SELECT ?, payment_key, amount, ?, CASE WHEN reject_cancel THEN 'REJECTED' ELSE 'DONE' END, ?
                FROM decision
                """).params(request.paymentKey(), request.operationId(), request.operationId(),
                        request.reason(), loseCancel).update();
        if (loseCancel) throw new Uncertain(Issue.RESPONSE_LOST);
        return find(request.paymentKey(), request.operationId());
    }

    @Override
    public Result lookup(String paymentKey, UUID operationId) {
        logRequest("LOOKUP", operationId);
        return find(paymentKey, operationId);
    }

    @Override
    public Result lookupOrder(String orderId, UUID operationId) {
        logRequest("LOOKUP_ORDER", operationId);
        String key = db.sql("SELECT payment_key FROM mock_pg.approvals WHERE order_id = ?").param(orderId)
                .query(String.class).optional().orElseThrow(() -> new Uncertain(Issue.NOT_FOUND));
        return find(key, operationId);
    }

    @Override
    public Set<String> orders(Instant from, Instant to, UUID operationId) {
        logRequest("LIST", operationId);
        return db.sql("""
                SELECT order_id FROM mock_pg.approvals a WHERE EXISTS (SELECT 1 FROM mock_pg.requests r
                    WHERE r.operation = 'CONFIRM' AND r.operation_id = a.operation_id AND r.created_at BETWEEN ? AND ?)
                """).params(from.atOffset(ZoneOffset.UTC), to.atOffset(ZoneOffset.UTC)).query(String.class).set();
    }

    private Result find(String key, UUID operationId) {
        // Simulate a lagging read replica on the first lookup without changing the committed ledger.
        return db.sql("""
                WITH snapshot AS (
                    SELECT a.*, c.status AS cancel_status, c.amount AS cancel_amount,
                        c.delay_visibility AND c.status = 'DONE' AND
                            (SELECT count(*) FROM mock_pg.requests
                             WHERE operation_id = c.operation_id AND operation = 'LOOKUP') = 1 AS delayed
                    FROM mock_pg.approvals a LEFT JOIN mock_pg.cancellations c
                      ON c.payment_key = a.payment_key AND c.operation_id = ?
                    WHERE a.payment_key = ?
                )
                SELECT order_id, payment_key, amount AS total_amount, currency,
                       CASE WHEN delayed THEN 'DONE' ELSE status END AS status,
                       CASE WHEN delayed THEN amount ELSE balance_amount END AS balance_amount,
                       CASE WHEN NOT delayed THEN cancel_status END AS cancel_status,
                       CASE WHEN NOT delayed THEN cancel_amount END AS cancel_amount
                FROM snapshot
                """).params(operationId, key).query(Result.class).optional()
                .orElseThrow(() -> new Uncertain(Issue.NOT_FOUND));
    }

    private void logRequest(String operation, UUID id) {
        db.sql("INSERT INTO mock_pg.requests(operation, operation_id) VALUES (?, ?)").params(operation, id).update();
    }
}
