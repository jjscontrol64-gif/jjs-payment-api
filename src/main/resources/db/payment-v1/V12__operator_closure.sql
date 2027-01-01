-- Closing a payment the PG never settles, by one assigned operator on evidence the system gathers. V5 to V11 stay unchanged.
-- jjs_v1_closer must exist before migration. It stores a closure and its result, and can never open a claim.
SET LOCAL search_path = payment_v1, pg_catalog;

-- Operators use their own client, one per project like every other purpose.
ALTER TABLE clients DROP CONSTRAINT clients_purpose_check, DROP CONSTRAINT clients_check1;
ALTER TABLE clients ADD CONSTRAINT clients_purpose_check
    CHECK (purpose IN ('CUSTOMER','WORKER','ORDER_CHECK','DELIVERY','OPERATOR'));
ALTER TABLE clients ADD CONSTRAINT clients_audience_check
    CHECK (CASE WHEN purpose IN ('CUSTOMER','WORKER','OPERATOR')
                THEN audience = 'payment-api' AND credential_ref IS NULL
                ELSE audience <> 'payment-api' AND credential_ref IS NOT NULL END);
ALTER TABLE client_scopes DROP CONSTRAINT client_scopes_check;
ALTER TABLE client_scopes ADD CONSTRAINT client_scopes_check
    CHECK ((purpose='CUSTOMER' AND scope IN ('payments:create','payments:read','payments:confirm',
                                            'payments:cancel','payments:reconcile'))
        OR (purpose='WORKER' AND scope='payment-events:read')
        OR (purpose='ORDER_CHECK' AND scope='orders:verify')
        OR (purpose='DELIVERY' AND scope='payment-events:deliver')
        OR (purpose='OPERATOR' AND scope='payments:close'));

-- The client alone is not enough. Each person is assigned to each project.
CREATE TABLE operators (
    project_id ref NOT NULL REFERENCES projects,
    issuer varchar(512) COLLATE "C" NOT NULL,
    subject varchar(255) COLLATE "C" NOT NULL CHECK (subject ~ '^[^[:space:][:cntrl:]]+$'),
    enabled boolean NOT NULL DEFAULT false,
    PRIMARY KEY (project_id,issuer,subject)
);

CREATE FUNCTION hold_operator(caller_project text, caller_issuer text, caller_azp text, caller_subject text)
RETURNS boolean LANGUAGE sql SECURITY DEFINER SET search_path = payment_v1, pg_catalog, pg_temp AS $$
    SELECT EXISTS (SELECT 1 FROM (
        SELECT 1 FROM projects p JOIN clients c USING (project_id)
        JOIN client_scopes s USING (project_id,client_id,issuer,purpose)
        JOIN operators o USING (project_id,issuer)
        WHERE p.project_id=caller_project AND p.enabled AND c.enabled AND c.purpose='OPERATOR'
          AND c.issuer=caller_issuer AND c.azp=caller_azp AND c.audience='payment-api' AND s.scope='payments:close'
          AND o.subject=caller_subject AND o.enabled
        FOR SHARE) held)
$$;
REVOKE ALL ON FUNCTION hold_operator(text,text,text,text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION hold_operator(text,text,text,text) TO jjs_v1_closer;

-- "Not found" only means something under the key the approval was sent with. NULL for approvals claimed before V12.
ALTER TABLE commands ADD COLUMN credential_ref ref;
ALTER TABLE commands ADD CONSTRAINT credential_for_confirm_only CHECK (credential_ref IS NULL OR action='CONFIRM');

-- What the PG answered each time an operator asked. passed is derived, so nobody can claim it.
CREATE TABLE closure_checks (
    command_id uuid NOT NULL REFERENCES commands,
    number int NOT NULL CHECK (number>0),
    key_code ref NOT NULL,
    order_code ref,
    reference_payment uuid REFERENCES payments,
    reference_code ref,
    list_code ref,
    pg_status ref,
    pg_amount bigint,
    pg_balance bigint,
    project_id ref NOT NULL,
    issuer varchar(512) COLLATE "C" NOT NULL,
    subject varchar(255) COLLATE "C" NOT NULL,
    trace_id uuid NOT NULL,
    began_at timestamptz NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    passed boolean NOT NULL GENERATED ALWAYS AS (key_code='CANCELED_ELSEWHERE' OR (key_code='NOT_FOUND'
        AND coalesce(order_code='NOT_FOUND' AND reference_code='APPROVED' AND list_code='NOT_LISTED',false))) STORED,
    PRIMARY KEY (command_id,number),
    FOREIGN KEY (project_id,issuer,subject) REFERENCES operators,
    CHECK (began_at<=recorded_at)
);

CREATE TABLE closures (
    command_id uuid PRIMARY KEY,
    project_id ref NOT NULL,
    payment_id uuid NOT NULL,
    outcome text NOT NULL CHECK (outcome IN ('FAILED','CANCELED')),
    reason_code text NOT NULL CHECK (reason_code IN ('ALERT_REVIEW','CUSTOMER_REQUEST','PG_INQUIRY')),
    check_number int NOT NULL,
    issuer varchar(512) COLLATE "C" NOT NULL,
    subject varchar(255) COLLATE "C" NOT NULL,
    trace_id uuid NOT NULL,
    closed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (project_id,payment_id,command_id) REFERENCES commands(project_id,payment_id,command_id),
    FOREIGN KEY (command_id,check_number) REFERENCES closure_checks,
    FOREIGN KEY (project_id,issuer,subject) REFERENCES operators
);

-- One more look a day later. Kept apart, because closures themselves never change.
CREATE TABLE closure_rechecks (
    command_id uuid PRIMARY KEY REFERENCES closures,
    attempts int NOT NULL DEFAULT 0 CHECK (attempts>=0),
    due_at timestamptz NOT NULL DEFAULT now()+interval '24 hours',
    lease uuid,
    finished_at timestamptz,
    result_code ref
);
CREATE INDEX recheck_due ON closure_rechecks(due_at) WHERE finished_at IS NULL;

-- A PG answer that disagrees with a final result. It changes nothing, but a person has to know.
CREATE TABLE contradictions (
    command_id uuid NOT NULL REFERENCES commands,
    stored_status text NOT NULL,
    seen_code ref NOT NULL,
    trace_id uuid NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (command_id,seen_code)
);

-- The operators' account may finish a command only as its own closure says.
CREATE FUNCTION require_closure() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    -- Two steps, because the other accounts may not even read closures.
    IF session_user='jjs_v1_closer' THEN
        IF NOT EXISTS (
            SELECT 1 FROM payment_v1.closures c WHERE c.command_id=NEW.command_id AND c.outcome=NEW.status
        ) THEN
            RAISE EXCEPTION 'missing closure' USING ERRCODE='23514', CONSTRAINT='closure_required';
        END IF;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER closed_with_record BEFORE UPDATE ON commands
    FOR EACH ROW EXECUTE FUNCTION require_closure();

GRANT SELECT (credential_ref) ON merchant_accounts TO jjs_v1_approver;
GRANT INSERT (credential_ref) ON commands TO jjs_v1_approver;
GRANT SELECT (credential_ref) ON commands TO jjs_v1_recoverer;

GRANT USAGE ON SCHEMA payment_v1 TO jjs_v1_closer;
GRANT SELECT (merchant_id, provider, credential_ref) ON merchant_accounts TO jjs_v1_closer;
GRANT SELECT (project_id, payment_id, merchant_id, pg_order_id, amount, status, current_command_id, pg_key_ref,
              version, last_sequence) ON payments TO jjs_v1_closer;
GRANT SELECT (command_id, project_id, payment_id, action, status, event_type, started_at, finished_at, credential_ref)
    ON commands TO jjs_v1_closer;
GRANT SELECT ON payment_history, result_outbox, pg_keys, lookup_history, closure_checks, closures TO jjs_v1_closer;
GRANT SELECT (command_id, lease), UPDATE (due_at) ON lookups TO jjs_v1_closer;

-- No INSERT on commands and no UPDATE of current_command_id: this account cannot start an approval or cancellation.
GRANT UPDATE (status, finished_at) ON commands TO jjs_v1_closer;
GRANT UPDATE (status, version, last_sequence, updated_at) ON payments TO jjs_v1_closer;
GRANT INSERT ON payment_history TO jjs_v1_closer;
GRANT INSERT (event_id, project_id, payment_id, command_id, event_type, sequence) ON result_outbox TO jjs_v1_closer;
GRANT INSERT (command_id, number, key_code, order_code, reference_payment, reference_code, list_code, pg_status,
              pg_amount, pg_balance, project_id, issuer, subject, trace_id, began_at) ON closure_checks TO jjs_v1_closer;
GRANT INSERT (command_id, project_id, payment_id, outcome, reason_code, check_number, issuer, subject, trace_id)
    ON closures TO jjs_v1_closer;
GRANT INSERT (command_id) ON closure_rechecks TO jjs_v1_closer;

GRANT SELECT ON closures, closure_rechecks TO jjs_v1_recoverer;
GRANT UPDATE (attempts, due_at, lease, finished_at, result_code) ON closure_rechecks TO jjs_v1_recoverer;
GRANT INSERT (command_id, stored_status, seen_code, trace_id) ON contradictions
    TO jjs_v1_approver, jjs_v1_canceler, jjs_v1_recoverer, jjs_v1_closer;
