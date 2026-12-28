-- Full cancellations and their results. V5 to V8 stay unchanged.
-- jjs_v1_canceler must exist before migration. It cannot create or approve payments, or change amounts and owners.
SET LOCAL search_path = payment_v1, pg_catalog;

-- The project issued this UUID for its own hold. Returning it is the only way to tell which hold a result settles.
-- key_digest cannot serve this purpose, because the project cannot compare a keyed digest.
ALTER TABLE commands ADD COLUMN cancel_intent uuid;
ALTER TABLE commands ADD CONSTRAINT intent_for_cancel_only CHECK ((action='CANCEL')=(cancel_intent IS NOT NULL));

GRANT USAGE ON SCHEMA payment_v1 TO jjs_v1_canceler;
GRANT EXECUTE ON FUNCTION hold_access(text,text,text,text) TO jjs_v1_canceler;
GRANT SELECT (project_id, enabled, revision, verify_url) ON projects TO jjs_v1_canceler;
GRANT SELECT (merchant_id, provider) ON merchant_accounts TO jjs_v1_canceler;
GRANT SELECT ON clients, client_scopes, owners, payments, commands, payment_history, result_outbox, pg_keys
    TO jjs_v1_canceler;
GRANT INSERT (command_id, project_id, payment_id, owner_id, issuer, client_id, action, key_digest,
              request_digest, digest_version, status, cancel_intent) ON commands TO jjs_v1_canceler;
GRANT UPDATE (status, finished_at) ON commands TO jjs_v1_canceler;
GRANT UPDATE (status, current_command_id, version, last_sequence, updated_at) ON payments TO jjs_v1_canceler;
GRANT INSERT ON payment_history TO jjs_v1_canceler;
GRANT INSERT (event_id, project_id, payment_id, command_id, event_type, sequence) ON result_outbox TO jjs_v1_canceler;

GRANT SELECT (cancel_intent) ON commands TO jjs_v1_reader;

-- Consumers must accept all four outcomes before cancellations are enabled.
CREATE OR REPLACE VIEW delivery_targets AS
SELECT e.event_id,e.schema_version,e.project_id,e.payment_id,p.external_order_id,e.event_type,
       e.sequence,p.amount,p.currency,e.occurred_at,r.delivery_url,c.issuer,c.azp,c.audience,c.credential_ref,
       b.cancel_intent
FROM result_outbox e JOIN payments p USING(project_id,payment_id)
JOIN commands b ON (b.project_id,b.payment_id,b.command_id)=(e.project_id,e.payment_id,e.command_id)
JOIN projects r ON r.project_id=e.project_id
JOIN clients c ON c.project_id=e.project_id
JOIN client_scopes s ON (s.project_id,s.client_id,s.issuer,s.purpose)=(c.project_id,c.client_id,c.issuer,c.purpose)
WHERE r.enabled AND r.delivery_enabled AND c.enabled AND c.purpose='DELIVERY'
  AND s.scope='payment-events:deliver';
