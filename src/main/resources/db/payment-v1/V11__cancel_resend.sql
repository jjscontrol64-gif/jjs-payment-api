-- Bounded resending of an unresolved full cancellation under its original operation ID. V5 to V10 stay unchanged.
-- No new account. Approvals are never sent again, and no account gains the right to start a cancellation here.
SET LOCAL search_path = payment_v1, pg_catalog;

-- What the first request was made of. A cancellation claimed before V11 has no row and is therefore never resent.
-- Rotating a PG key must change merchant_accounts.credential_ref, because a PG recognises an operation ID per key.
CREATE TABLE cancel_requests (
    command_id uuid PRIMARY KEY,
    project_id ref NOT NULL,
    payment_id uuid NOT NULL,
    credential_ref ref NOT NULL,
    sealed_reason bytea CHECK (octet_length(sealed_reason) BETWEEN 29 AND 1024),
    FOREIGN KEY (project_id,payment_id,command_id) REFERENCES commands(project_id,payment_id,command_id)
);

-- Each row is committed before its request leaves, so a crash can only use up an attempt, never add one.
CREATE TABLE cancel_resends (
    command_id uuid NOT NULL REFERENCES cancel_requests,
    number int NOT NULL CHECK (number BETWEEN 1 AND 3),
    trace_id uuid NOT NULL,
    result_code ref,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (command_id,number)
);

-- The customer's text has no use once the cancellation is settled, whichever account settles it.
CREATE FUNCTION erase_reason() RETURNS trigger LANGUAGE plpgsql
    SECURITY DEFINER SET search_path = payment_v1, pg_catalog, pg_temp AS $$
BEGIN
    UPDATE cancel_requests SET sealed_reason=NULL WHERE command_id=NEW.command_id;
    RETURN NULL;
END $$;
REVOKE ALL ON FUNCTION erase_reason() FROM PUBLIC;
CREATE TRIGGER settled_cancellation AFTER UPDATE ON commands FOR EACH ROW
    WHEN (NEW.action='CANCEL' AND NEW.finished_at IS NOT NULL) EXECUTE FUNCTION erase_reason();

GRANT SELECT (credential_ref) ON merchant_accounts TO jjs_v1_canceler, jjs_v1_recoverer;
GRANT INSERT ON cancel_requests TO jjs_v1_canceler;
GRANT SELECT ON cancel_requests, cancel_resends TO jjs_v1_recoverer;
GRANT INSERT (command_id, number, trace_id), UPDATE (result_code) ON cancel_resends TO jjs_v1_recoverer;
