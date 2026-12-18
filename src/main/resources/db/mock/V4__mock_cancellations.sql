ALTER TABLE mock_pg.approvals
    ADD COLUMN balance_amount bigint,
    ADD COLUMN reject_cancel boolean NOT NULL DEFAULT false;
UPDATE mock_pg.approvals SET balance_amount = amount WHERE status = 'DONE';

CREATE TABLE mock_pg.cancellations (
    operation_id uuid PRIMARY KEY,
    payment_key varchar(200) NOT NULL REFERENCES mock_pg.approvals(payment_key),
    amount bigint NOT NULL CHECK (amount > 0),
    reason varchar(200) NOT NULL,
    status text NOT NULL,
    delay_visibility boolean NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX one_full_cancel_per_payment ON mock_pg.cancellations(payment_key) WHERE status = 'DONE';
CREATE INDEX requests_by_operation ON mock_pg.requests(operation_id, operation);
