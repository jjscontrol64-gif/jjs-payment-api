-- PAID can also be the outcome of a definitively rejected cancellation.
ALTER TABLE payments
    DROP CONSTRAINT payments_status_check,
    DROP CONSTRAINT payments_check,
    ADD CONSTRAINT payments_operation_state CHECK (
        (status = 'READY' AND num_nonnulls(payment_key, operation, operation_id, started_at) = 0)
        OR (num_nonnulls(payment_key, operation, operation_id, started_at) = 4 AND (
            (operation = 'CONFIRM' AND status IN ('CONFIRMING', 'UNKNOWN', 'PAID', 'FAILED'))
            OR (operation = 'CANCEL' AND status IN ('CANCELING', 'UNKNOWN', 'CANCELED', 'PAID'))
        ))
    );
