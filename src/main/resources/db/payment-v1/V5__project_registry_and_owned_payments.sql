-- Dedicated local v1 database only. Flyway creates the schema and its own history.
SET LOCAL search_path = payment_v1, pg_catalog;

CREATE DOMAIN ref AS varchar(128) COLLATE "C"
    CHECK (VALUE ~ '^[A-Za-z0-9._:-]+$');
CREATE DOMAIN digest32 AS bytea CHECK (octet_length(VALUE) = 32);

CREATE TABLE projects (
    project_id ref PRIMARY KEY,
    organization_ref ref NOT NULL,
    enabled boolean NOT NULL DEFAULT false,
    delivery_enabled boolean NOT NULL DEFAULT false,
    revision bigint NOT NULL DEFAULT 1 CHECK (revision > 0),
    verify_url text NOT NULL,
    return_url text NOT NULL,
    delivery_url text NOT NULL,
    CHECK (verify_url ~ '^https://[^/?#@[:space:]]+/internal/v1/orders/verify$'),
    CHECK (return_url ~ '^https://[^/?#@[:space:]]+/[^?#[:space:]]*$'),
    CHECK (delivery_url ~ '^https://[^/?#@[:space:]]+/[^?#[:space:]]*$')
);

-- One issuer/client pair cannot represent two projects or two purposes.
CREATE TABLE clients (
    client_id uuid PRIMARY KEY,
    project_id ref NOT NULL REFERENCES projects,
    issuer varchar(512) COLLATE "C" NOT NULL CHECK (issuer ~ '^https://[^?#[:space:]]+$' OR issuer ~ '^http://127[.]0[.]0[.]1:[0-9]+/realms/[A-Za-z0-9_-]+$'),
    azp ref NOT NULL,
    purpose text NOT NULL CHECK (purpose IN ('CUSTOMER','WORKER','ORDER_CHECK','DELIVERY')),
    audience ref NOT NULL,
    credential_ref ref,
    enabled boolean NOT NULL DEFAULT false,
    worker_subject varchar(255) COLLATE "C",
    CHECK ((purpose='WORKER') = (worker_subject IS NOT NULL)),
    CHECK (worker_subject ~ '^[^[:space:][:cntrl:]]+$'),
    UNIQUE (issuer, azp),
    UNIQUE (project_id, client_id, issuer, purpose),
    CHECK (CASE WHEN purpose IN ('CUSTOMER','WORKER')
                THEN audience = 'payment-api' AND credential_ref IS NULL
                ELSE audience <> 'payment-api' AND credential_ref IS NOT NULL END)
);
CREATE UNIQUE INDEX one_order_checker ON clients(project_id) WHERE enabled AND purpose='ORDER_CHECK';
CREATE TABLE client_scopes (
    client_id uuid NOT NULL,
    project_id ref NOT NULL,
    issuer varchar(512) COLLATE "C" NOT NULL,
    purpose text NOT NULL,
    scope text NOT NULL,
    PRIMARY KEY (client_id, scope),
    FOREIGN KEY (project_id, client_id, issuer, purpose)
        REFERENCES clients (project_id, client_id, issuer, purpose),
    CHECK ((purpose='CUSTOMER' AND scope IN ('payments:create','payments:read','payments:confirm',
                                            'payments:cancel','payments:reconcile'))
        OR (purpose='WORKER' AND scope='payment-events:read')
        OR (purpose='ORDER_CHECK' AND scope='orders:verify')
        OR (purpose='DELIVERY' AND scope='payment-events:deliver'))
);

-- Merchant identifiers are permanent. A secret reference may be rotated without changing identity.
CREATE TABLE merchant_accounts (
    merchant_id uuid PRIMARY KEY,
    provider ref NOT NULL,
    account_ref ref NOT NULL,
    credential_ref ref NOT NULL,
    UNIQUE (provider, account_ref)
);
CREATE TABLE project_merchants (
    project_id ref NOT NULL REFERENCES projects,
    merchant_id uuid NOT NULL REFERENCES merchant_accounts,
    for_new_orders boolean NOT NULL DEFAULT false,
    PRIMARY KEY (project_id, merchant_id)
);
CREATE UNIQUE INDEX one_current_merchant ON project_merchants (project_id) WHERE for_new_orders;

-- A link identifies one membership lifetime. It is not an authorization cache.
CREATE TABLE owners (
    project_id ref NOT NULL REFERENCES projects,
    owner_id uuid NOT NULL,
    issuer varchar(512) COLLATE "C" NOT NULL CHECK (issuer ~ '^https://[^?#[:space:]]+$' OR issuer ~ '^http://127[.]0[.]0[.]1:[0-9]+/realms/[A-Za-z0-9_-]+$'),
    subject varchar(255) COLLATE "C" NOT NULL CHECK (subject ~ '^[^[:space:][:cntrl:]]+$'),
    member_ref ref NOT NULL,
    PRIMARY KEY (project_id, owner_id),
    UNIQUE (project_id, member_ref),
    UNIQUE (project_id, owner_id, issuer)
);
CREATE INDEX owner_by_identity ON owners(project_id, issuer, subject);

CREATE TABLE payments (
    payment_id uuid PRIMARY KEY,
    project_id ref NOT NULL,
    owner_id uuid NOT NULL,
    merchant_id uuid NOT NULL,
    external_order_id ref NOT NULL,
    pg_order_id varchar(64) COLLATE "C" NOT NULL UNIQUE CHECK (pg_order_id ~ '^[A-Za-z0-9_-]+$'),
    order_name varchar(100) NOT NULL CHECK (length(order_name)>0),
    reservation_version bigint NOT NULL CHECK (reservation_version BETWEEN 1 AND 9007199254740991),
    amount bigint NOT NULL CHECK (amount BETWEEN 1 AND 9007199254740991),
    currency text NOT NULL CHECK (currency='KRW'),
    status text NOT NULL CHECK (status IN ('READY','CONFIRMING','UNKNOWN','PAID','FAILED','CANCELING','CANCELED')),
    current_command_id uuid NOT NULL,
    pg_key_ref ref,
    pg_key_digest digest32 UNIQUE,
    version bigint NOT NULL DEFAULT 0 CHECK (version>=0),
    last_sequence bigint NOT NULL DEFAULT 0 CHECK (last_sequence BETWEEN 0 AND 9007199254740991),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (project_id, external_order_id),
    UNIQUE (project_id, payment_id),
    UNIQUE (project_id, payment_id, owner_id),
    FOREIGN KEY (project_id, owner_id) REFERENCES owners,
    FOREIGN KEY (project_id, merchant_id) REFERENCES project_merchants,
    CHECK ((status='READY' AND pg_key_ref IS NULL AND pg_key_digest IS NULL)
        OR (status<>'READY' AND pg_key_ref IS NOT NULL AND pg_key_digest IS NOT NULL))
);
CREATE INDEX payments_by_owner ON payments(project_id,owner_id,created_at DESC);
CREATE INDEX possible_recovery ON payments(updated_at,payment_id)
    WHERE status IN ('CONFIRMING','CANCELING','UNKNOWN');

CREATE TABLE attempts (
    attempt_digest digest32 PRIMARY KEY,
    project_id ref NOT NULL,
    payment_id uuid NOT NULL,
    owner_id uuid NOT NULL,
    issued_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    expires_at timestamptz NOT NULL,
    state text NOT NULL DEFAULT 'ISSUED',
    closed_at timestamptz,
    consumed_by uuid,
    FOREIGN KEY (project_id,payment_id,owner_id) REFERENCES payments(project_id,payment_id,owner_id),
    UNIQUE (project_id,payment_id,attempt_digest,consumed_by),
    CHECK (expires_at > issued_at),
    CHECK (closed_at IS NULL OR closed_at >= issued_at),
    CHECK ((state='ISSUED' AND closed_at IS NULL AND consumed_by IS NULL)
        OR (state='REPLACED' AND closed_at IS NOT NULL AND consumed_by IS NULL)
        OR (state='EXPIRED' AND closed_at IS NOT NULL AND closed_at>=expires_at AND consumed_by IS NULL)
        OR (state='CONSUMED' AND closed_at IS NOT NULL AND closed_at<expires_at AND consumed_by IS NOT NULL))
);
CREATE UNIQUE INDEX one_open_attempt ON attempts(project_id,payment_id) WHERE state='ISSUED';
CREATE INDEX due_attempts ON attempts(expires_at) WHERE state='ISSUED';

-- Durable request ledger. For CONFIRM and CANCEL the internal command_id is also the PG operation ID.
CREATE TABLE commands (
    command_id uuid PRIMARY KEY,
    project_id ref NOT NULL,
    payment_id uuid NOT NULL,
    owner_id uuid NOT NULL,
    issuer varchar(512) COLLATE "C" NOT NULL,
    client_id uuid NOT NULL,
    purpose text NOT NULL DEFAULT 'CUSTOMER' CHECK (purpose='CUSTOMER'),
    action text NOT NULL CHECK (action IN ('CREATE','CONFIRM','CANCEL')),
    key_digest digest32 NOT NULL,
    request_digest digest32 NOT NULL,
    digest_version smallint NOT NULL CHECK (digest_version>0),
    attempt_digest digest32,
    status text NOT NULL,
    started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    finished_at timestamptz,
    event_type text GENERATED ALWAYS AS (
        CASE WHEN action='CONFIRM' AND status='PAID' THEN 'PAYMENT_APPROVED'
             WHEN action='CONFIRM' AND status='FAILED' THEN 'PAYMENT_CONFIRM_REJECTED'
             WHEN action='CANCEL' AND status='CANCELED' THEN 'PAYMENT_CANCELED'
             WHEN action='CANCEL' AND status='PAID' THEN 'PAYMENT_CANCEL_REJECTED' END
    ) STORED,
    UNIQUE (project_id,client_id,owner_id,action,key_digest),
    UNIQUE (project_id,payment_id,command_id),
    UNIQUE (project_id,payment_id,command_id,status),
    UNIQUE (project_id,payment_id,command_id,event_type),
    UNIQUE (project_id,payment_id,attempt_digest,command_id),
    FOREIGN KEY (project_id,payment_id,owner_id) REFERENCES payments(project_id,payment_id,owner_id),
    FOREIGN KEY (project_id,owner_id,issuer) REFERENCES owners(project_id,owner_id,issuer),
    FOREIGN KEY (project_id,client_id,issuer,purpose) REFERENCES clients(project_id,client_id,issuer,purpose),
    FOREIGN KEY (project_id,payment_id,attempt_digest,command_id)
        REFERENCES attempts(project_id,payment_id,attempt_digest,consumed_by),
    CHECK ((action='CONFIRM') = (attempt_digest IS NOT NULL)),
    CHECK ((action='CREATE' AND status='READY')
        OR (action='CONFIRM' AND status IN ('CONFIRMING','UNKNOWN','PAID','FAILED'))
        OR (action='CANCEL' AND status IN ('CANCELING','UNKNOWN','PAID','CANCELED'))),
    CHECK ((status IN ('READY','PAID','FAILED','CANCELED')) = (finished_at IS NOT NULL)),
    CHECK (finished_at IS NULL OR finished_at>=started_at)
);
CREATE UNIQUE INDEX one_confirmation ON commands(project_id,payment_id) WHERE action='CONFIRM';
CREATE UNIQUE INDEX one_inflight ON commands(project_id,payment_id) WHERE finished_at IS NULL;
CREATE UNIQUE INDEX one_full_cancellation ON commands(project_id,payment_id) WHERE status='CANCELED';
-- Prevent a stale cancellation intention being executed via another authorized client.
CREATE UNIQUE INDEX one_cancel_intent ON commands(project_id,payment_id,key_digest) WHERE action='CANCEL';

-- Both halves of each link must exist at commit; no hand-off through a committed partially claimed row.
ALTER TABLE attempts ADD CONSTRAINT consumed_by_confirmation
    FOREIGN KEY (project_id,payment_id,attempt_digest,consumed_by)
    REFERENCES commands(project_id,payment_id,attempt_digest,command_id) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE payments ADD CONSTRAINT snapshot_matches_command
    FOREIGN KEY (project_id,payment_id,current_command_id,status)
    REFERENCES commands(project_id,payment_id,command_id,status) DEFERRABLE INITIALLY DEFERRED;

CREATE TABLE payment_history (
    project_id ref NOT NULL,
    payment_id uuid NOT NULL,
    version bigint NOT NULL CHECK (version>=0),
    command_id uuid NOT NULL,
    previous_status text,
    next_status text NOT NULL,
    result_code ref NOT NULL,
    trace_id uuid NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (project_id,payment_id,version),
    FOREIGN KEY (project_id,payment_id,command_id) REFERENCES commands(project_id,payment_id,command_id),
    CHECK ((version=0 AND previous_status IS NULL AND next_status='READY') OR
           (version>0 AND previous_status IS NOT NULL AND next_status IN
             ('CONFIRMING','CANCELING','UNKNOWN','PAID','FAILED','CANCELED')))
);

-- Minimal durable outcome. Delivery leases and retries belong to the later delivery design.
CREATE TABLE result_outbox (
    event_id uuid PRIMARY KEY,
    project_id ref NOT NULL,
    payment_id uuid NOT NULL,
    command_id uuid NOT NULL,
    event_type text NOT NULL,
    sequence bigint NOT NULL CHECK (sequence BETWEEN 1 AND 9007199254740991),
    schema_version integer NOT NULL DEFAULT 1 CHECK (schema_version=1),
    occurred_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (project_id,payment_id,sequence),
    UNIQUE (command_id),
    FOREIGN KEY (project_id,payment_id,command_id,event_type)
        REFERENCES commands(project_id,payment_id,command_id,event_type)
);

-- Only the state fields below can change. Final command results cannot be rewritten.
CREATE FUNCTION protect_identity() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (to_jsonb(NEW) - COALESCE(TG_ARGV, '{}'::text[]))
       IS DISTINCT FROM (to_jsonb(OLD) - COALESCE(TG_ARGV, '{}'::text[])) THEN
        RAISE EXCEPTION 'immutable binding' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER permanent_owner BEFORE UPDATE ON owners
    FOR EACH ROW EXECUTE FUNCTION protect_identity();
CREATE TRIGGER permanent_client BEFORE UPDATE ON clients
    FOR EACH ROW EXECUTE FUNCTION protect_identity('enabled');
CREATE TRIGGER permanent_merchant BEFORE UPDATE ON merchant_accounts
    FOR EACH ROW EXECUTE FUNCTION protect_identity('credential_ref');
CREATE TRIGGER permanent_payment BEFORE UPDATE ON payments
    FOR EACH ROW EXECUTE FUNCTION protect_identity('status','current_command_id','updated_at',
        'version','last_sequence','pg_key_ref','pg_key_digest');
CREATE TRIGGER permanent_command BEFORE UPDATE ON commands
    FOR EACH ROW EXECUTE FUNCTION protect_identity('status','finished_at','event_type');
CREATE TRIGGER permanent_attempt BEFORE UPDATE ON attempts
    FOR EACH ROW EXECUTE FUNCTION protect_identity('state','closed_at','consumed_by');

CREATE FUNCTION guard_progress() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_TABLE_NAME='attempts' THEN
        IF OLD.state='ISSUED' AND NEW.state<>'ISSUED' THEN RETURN NEW; END IF;
    ELSIF TG_TABLE_NAME='commands' THEN
        IF OLD.finished_at IS NULL AND NEW.status IN ('UNKNOWN','PAID','FAILED','CANCELED') THEN
            RETURN NEW;
        END IF;
    ELSE
        IF NEW.version=OLD.version+1
           AND (OLD.status='READY' OR (NEW.pg_key_ref,NEW.pg_key_digest)
                                     IS NOT DISTINCT FROM (OLD.pg_key_ref,OLD.pg_key_digest))
           AND ((OLD.status='READY' AND NEW.status='CONFIRMING' AND NEW.current_command_id<>OLD.current_command_id)
             OR (OLD.status='PAID' AND NEW.status='CANCELING' AND NEW.current_command_id<>OLD.current_command_id)
             OR (OLD.status IN ('CONFIRMING','CANCELING','UNKNOWN')
                 AND NEW.status IN ('UNKNOWN','PAID','FAILED','CANCELED')
                 AND NEW.current_command_id=OLD.current_command_id))
           AND NEW.last_sequence=OLD.last_sequence+
               (CASE WHEN NEW.status IN ('PAID','FAILED','CANCELED') THEN 1 ELSE 0 END)
        THEN RETURN NEW; END IF;
    END IF;
    RAISE EXCEPTION 'invalid transition' USING ERRCODE='23514';
END $$;
CREATE TRIGGER advance_payment BEFORE UPDATE ON payments
    FOR EACH ROW EXECUTE FUNCTION guard_progress();
CREATE TRIGGER advance_command BEFORE UPDATE ON commands
    FOR EACH ROW EXECUTE FUNCTION guard_progress();
CREATE TRIGGER advance_attempt BEFORE UPDATE ON attempts
    FOR EACH ROW EXECUTE FUNCTION guard_progress();

-- Catch a missing INSERT as well as a failed INSERT. Check each new version at commit.
CREATE FUNCTION require_evidence() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='INSERT' AND (NEW.status<>'READY' OR NEW.version<>0 OR NEW.last_sequence<>0) THEN
        RAISE EXCEPTION 'invalid initial state' USING ERRCODE='23514';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM payment_v1.payment_history h
        WHERE h.project_id=NEW.project_id AND h.payment_id=NEW.payment_id AND h.version=NEW.version
          AND h.command_id=NEW.current_command_id AND h.next_status=NEW.status
          AND h.previous_status IS NOT DISTINCT FROM OLD.status
    ) THEN
        RAISE EXCEPTION 'missing history' USING ERRCODE='23514', CONSTRAINT='history_required';
    END IF;
    IF NEW.status IN ('PAID','FAILED','CANCELED') AND NOT EXISTS (
        SELECT 1 FROM payment_v1.result_outbox o
        WHERE o.project_id=NEW.project_id AND o.payment_id=NEW.payment_id
          AND o.command_id=NEW.current_command_id AND o.sequence=NEW.last_sequence
    ) THEN
        RAISE EXCEPTION 'missing outcome' USING ERRCODE='23514', CONSTRAINT='outcome_required';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER evidence_at_commit AFTER INSERT OR UPDATE ON payments
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION require_evidence();

-- The snapshot FK points to a command. Require the reverse link for new PG claims only.
-- An additional CREATE key may legitimately refer to an already existing payment.
CREATE FUNCTION require_claim() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.status NOT IN ('CONFIRMING','CANCELING') OR NOT EXISTS (
        SELECT 1 FROM payment_v1.payments p
        WHERE p.project_id=NEW.project_id AND p.payment_id=NEW.payment_id
          AND p.current_command_id=NEW.command_id AND p.status=NEW.status
    ) THEN
        RAISE EXCEPTION 'missing payment claim' USING ERRCODE='23514', CONSTRAINT='claim_required';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER claim_at_commit AFTER INSERT ON commands
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.action<>'CREATE')
    EXECUTE FUNCTION require_claim();

-- No runtime access to migration history, PG keys, command digests or raw audit records.
GRANT USAGE ON SCHEMA payment_v1 TO jjs_v1_reader;
GRANT SELECT (project_id, enabled, revision, verify_url) ON projects TO jjs_v1_reader;
GRANT SELECT ON clients, client_scopes, owners, result_outbox TO jjs_v1_reader;
GRANT SELECT (project_id, payment_id, owner_id, external_order_id, amount, currency,
              reservation_version, status, current_command_id) ON payments TO jjs_v1_reader;
GRANT SELECT (project_id, payment_id, command_id, action) ON commands TO jjs_v1_reader;
