CREATE TABLE payments (
    id uuid PRIMARY KEY,
    order_id varchar(64) NOT NULL UNIQUE,
    order_name text NOT NULL,
    amount bigint NOT NULL CHECK (amount > 0),
    payment_key varchar(200) UNIQUE,
    status text NOT NULL CHECK (status IN ('READY','CONFIRMING','UNKNOWN','PAID','FAILED')),
    operation text,
    operation_id uuid UNIQUE,
    started_at timestamptz,
    version bigint NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CHECK (
        (status = 'READY' AND num_nonnulls(payment_key, operation, operation_id, started_at) = 0)
        OR (status <> 'READY' AND operation = 'CONFIRM'
            AND num_nonnulls(payment_key, operation, operation_id, started_at) = 4)
    )
);

CREATE TABLE payment_events (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payment_id uuid NOT NULL REFERENCES payments(id),
    operation text NOT NULL,
    operation_id uuid,
    previous_status text,
    next_status text NOT NULL,
    result_code text NOT NULL,
    trace_id uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX payment_events_history ON payment_events(payment_id, id);
