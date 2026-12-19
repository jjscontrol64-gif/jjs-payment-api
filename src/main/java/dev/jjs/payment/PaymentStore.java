package dev.jjs.payment;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static dev.jjs.payment.Payment.Status.*;

@Repository
class PaymentStore {
    private final JdbcClient db;

    PaymentStore(JdbcClient db) {
        this.db = db;
    }

    @Transactional
    public Payment create(UUID trace) {
        UUID id = UUID.randomUUID();
        Payment created = db.sql("""
                INSERT INTO payments (id, order_id, order_name, amount, status)
                VALUES (?, ?, '테스트 주문', 10000, 'READY') RETURNING *
                """).params(id, "ORDER_" + UUID.randomUUID()).query(Payment.class).single();
        event(created, "CREATE", null, "CREATED", trace);
        return created;
    }

    Payment byId(UUID id) {
        return db.sql("SELECT * FROM payments WHERE id = ?").param(id)
                .query(Payment.class).optional().orElseThrow(PaymentError::notFound);
    }

    Payment byOrder(String orderId) {
        return db.sql("SELECT * FROM payments WHERE order_id = ?").param(orderId)
                .query(Payment.class).optional().orElseThrow(PaymentError::notFound);
    }

    record Detail(Payment payment, List<Payment.Event> events) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Detail detail(UUID id) {
        Payment payment = byId(id);
        var events = db.sql("SELECT * FROM payment_events WHERE payment_id = ? ORDER BY id")
                .param(id).query(Payment.Event.class).list();
        return new Detail(payment, events);
    }

    record Claim(Payment payment, boolean acquired) {}

    @Transactional
    public Claim claimConfirmation(Payment current, String key, Instant now, UUID trace) {
        var claimed = db.sql("""
                UPDATE payments SET status = 'CONFIRMING', payment_key = ?, operation = 'CONFIRM',
                    operation_id = ?, started_at = ?, version = version + 1, updated_at = now()
                WHERE id = ? AND status = 'READY' AND version = ? RETURNING *
                """).params(key, UUID.randomUUID(), Timestamp.from(now), current.id(), current.version())
                .query(Payment.class).optional();
        return recordClaim(current, claimed, trace);
    }

    @Transactional
    public Claim claimCancellation(Payment current, Instant now, UUID trace) {
        var claimed = db.sql("""
                UPDATE payments SET status = 'CANCELING', operation = 'CANCEL',
                    operation_id = ?, started_at = ?, version = version + 1, updated_at = now()
                WHERE id = ? AND status = 'PAID' AND version = ? RETURNING *
                """).params(UUID.randomUUID(), Timestamp.from(now), current.id(), current.version())
                .query(Payment.class).optional();
        return recordClaim(current, claimed, trace);
    }

    private Claim recordClaim(Payment current, Optional<Payment> claimed, UUID trace) {
        if (claimed.isEmpty()) return new Claim(byId(current.id()), false);
        Payment saved = claimed.get();
        event(saved, saved.operation().name(), current.status(), "CLAIMED", trace);
        return new Claim(saved, true);
    }

    @Transactional
    public Payment finish(Payment expected, Payment.Status next, String operation, String code, UUID trace) {
        var changed = updateStatus(expected, next);
        if (changed.isEmpty() && next != UNKNOWN) {
            // A pending lookup advanced the version. Lock only after the PG has replied so
            // another pending result cannot invalidate the recheck before its update.
            Payment latest = db.sql("SELECT * FROM payments WHERE id = ? FOR UPDATE")
                    .param(expected.id()).query(Payment.class).single();
            if (latest.status() != UNKNOWN || !expected.operationId().equals(latest.operationId())) {
                return latest;
            }
            expected = latest;
            changed = updateStatus(expected, next);
        }
        if (changed.isEmpty()) return byId(expected.id());
        event(changed.get(), operation, expected.status(), code, trace);
        return changed.get();
    }

    private Optional<Payment> updateStatus(Payment expected, Payment.Status next) {
        return db.sql("""
                UPDATE payments SET status = ?, version = version + 1, updated_at = now()
                WHERE id = ? AND operation_id = ? AND status = ? AND version = ?
                RETURNING *
                """).params(next.name(), expected.id(), expected.operationId(), expected.status().name(),
                        expected.version()).query(Payment.class).optional();
    }

    private void event(Payment payment, String operation, Payment.Status previous, String code, UUID trace) {
        db.sql("""
                INSERT INTO payment_events
                    (payment_id, operation, operation_id, previous_status, next_status, result_code, trace_id)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """).param(payment.id()).param(operation).param(payment.operationId())
                .param(previous == null ? null : previous.name()).param(payment.status().name())
                .param(code).param(trace).update();
        // The event and row can still roll back together until commit succeeds.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                PaymentLog.committed(trace, payment, operation, previous, code);
            }
        });
    }
}
