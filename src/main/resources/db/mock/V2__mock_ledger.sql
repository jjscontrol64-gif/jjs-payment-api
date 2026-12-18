-- The mock's request log counts every invocation, including deduplicated calls.
CREATE TABLE mock_pg.requests (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    operation text NOT NULL,
    operation_id uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE mock_pg.approvals (
    operation_id uuid PRIMARY KEY,
    payment_key varchar(200) NOT NULL UNIQUE,
    order_id varchar(64) NOT NULL UNIQUE,
    amount bigint NOT NULL,
    currency text NOT NULL,
    status text NOT NULL
);
