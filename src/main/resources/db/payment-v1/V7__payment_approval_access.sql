-- Attempts, approvals and result recovery. V5 and V6 stay unchanged.
-- jjs_v1_approver must exist before migration. It cannot create payments or change amounts, owners or merchants.
SET LOCAL search_path = payment_v1, pg_catalog;

-- The PG key is needed after a restart to look up an unresolved approval. Only an AES-GCM ciphertext is stored.
CREATE TABLE pg_keys (
    key_ref ref PRIMARY KEY,
    project_id ref NOT NULL,
    payment_id uuid NOT NULL UNIQUE,
    sealed bytea NOT NULL CHECK (octet_length(sealed) BETWEEN 29 AND 1024),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (project_id,payment_id) REFERENCES payments(project_id,payment_id)
);

-- Row locks need UPDATE privilege. Lock the registration as its owner instead of letting the app change it.
CREATE FUNCTION hold_access(caller_project text, caller_issuer text, caller_azp text, wanted_scope text)
RETURNS boolean LANGUAGE sql SECURITY DEFINER SET search_path = payment_v1, pg_catalog, pg_temp AS $$
    SELECT EXISTS (SELECT 1 FROM (
        SELECT 1 FROM projects p JOIN clients c USING (project_id)
        JOIN client_scopes s USING (project_id,client_id,issuer,purpose)
        WHERE p.project_id=caller_project AND p.enabled AND c.enabled AND c.purpose='CUSTOMER'
          AND c.issuer=caller_issuer AND c.azp=caller_azp AND c.audience='payment-api' AND s.scope=wanted_scope
        FOR SHARE) held)
$$;
REVOKE ALL ON FUNCTION hold_access(text,text,text,text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION hold_access(text,text,text,text) TO jjs_v1_approver;

GRANT USAGE ON SCHEMA payment_v1 TO jjs_v1_approver;
GRANT SELECT (project_id, enabled, revision, verify_url) ON projects TO jjs_v1_approver;
GRANT SELECT (merchant_id, provider) ON merchant_accounts TO jjs_v1_approver;
GRANT SELECT ON clients, client_scopes, owners, payments, attempts, commands, payment_history, result_outbox, pg_keys
    TO jjs_v1_approver;

GRANT INSERT (attempt_digest, project_id, payment_id, owner_id, issued_at, expires_at) ON attempts TO jjs_v1_approver;
GRANT UPDATE (state, closed_at, consumed_by) ON attempts TO jjs_v1_approver;
GRANT INSERT (command_id, project_id, payment_id, owner_id, issuer, client_id, action, key_digest,
              request_digest, digest_version, attempt_digest, status) ON commands TO jjs_v1_approver;
GRANT UPDATE (status, finished_at) ON commands TO jjs_v1_approver;
GRANT UPDATE (status, current_command_id, pg_key_ref, pg_key_digest, version, last_sequence, updated_at)
    ON payments TO jjs_v1_approver;
GRANT INSERT (key_ref, project_id, payment_id, sealed) ON pg_keys TO jjs_v1_approver;
GRANT INSERT ON payment_history TO jjs_v1_approver;
GRANT INSERT (event_id, project_id, payment_id, command_id, event_type, sequence) ON result_outbox TO jjs_v1_approver;
