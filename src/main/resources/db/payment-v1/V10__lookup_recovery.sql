-- Scheduled read-only PG lookups for unresolved approvals and cancellations. V5 to V9 stay unchanged.
-- jjs_v1_recoverer must exist before migration. It stores results but can never open a claim.
SET LOCAL search_path = payment_v1, pg_catalog;

-- One row per unresolved command. It is finished when the command is, so it needs no state of its own.
CREATE TABLE lookups (
    command_id uuid PRIMARY KEY,
    project_id ref NOT NULL,
    payment_id uuid NOT NULL,
    attempts int NOT NULL DEFAULT 0 CHECK (attempts>=0),
    due_at timestamptz NOT NULL DEFAULT now(),
    lease uuid,
    alerted_at timestamptz,
    FOREIGN KEY (project_id,payment_id,command_id) REFERENCES commands(project_id,payment_id,command_id)
);
CREATE INDEX lookup_due ON lookups(due_at);

-- What each lookup saw. A repeated unresolved answer is recorded here and not in payment_history.
CREATE TABLE lookup_history (
    command_id uuid NOT NULL REFERENCES lookups,
    attempt int NOT NULL,
    result_code ref NOT NULL,
    trace_id uuid NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (command_id,attempt)
);

GRANT USAGE ON SCHEMA payment_v1 TO jjs_v1_recoverer;
GRANT SELECT (merchant_id, provider) ON merchant_accounts TO jjs_v1_recoverer;
GRANT SELECT (project_id, payment_id, merchant_id, pg_order_id, amount, status, current_command_id, pg_key_ref,
              version, last_sequence) ON payments TO jjs_v1_recoverer;
GRANT SELECT (command_id, project_id, payment_id, action, status, event_type, started_at, finished_at)
    ON commands TO jjs_v1_recoverer;
GRANT SELECT ON payment_history, result_outbox, pg_keys, lookups, lookup_history TO jjs_v1_recoverer;

-- No INSERT on commands and no UPDATE of current_command_id: this account cannot start an approval or cancellation.
GRANT UPDATE (status, finished_at) ON commands TO jjs_v1_recoverer;
GRANT UPDATE (status, version, last_sequence, updated_at) ON payments TO jjs_v1_recoverer;
GRANT INSERT ON payment_history TO jjs_v1_recoverer;
GRANT INSERT (event_id, project_id, payment_id, command_id, event_type, sequence) ON result_outbox TO jjs_v1_recoverer;
GRANT INSERT (command_id, project_id, payment_id), UPDATE (attempts, due_at, lease, alerted_at)
    ON lookups TO jjs_v1_recoverer;
GRANT INSERT (command_id, attempt, result_code, trace_id) ON lookup_history TO jjs_v1_recoverer;
