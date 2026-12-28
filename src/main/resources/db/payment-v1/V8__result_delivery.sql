SET LOCAL search_path = payment_v1, pg_catalog;

CREATE UNIQUE INDEX one_delivery_client ON clients(project_id) WHERE enabled AND purpose='DELIVERY';

CREATE VIEW delivery_targets AS
SELECT e.event_id,e.schema_version,e.project_id,e.payment_id,p.external_order_id,e.event_type,
       e.sequence,p.amount,p.currency,e.occurred_at,r.delivery_url,c.issuer,c.azp,c.audience,c.credential_ref
FROM result_outbox e JOIN payments p USING(project_id,payment_id)
JOIN projects r USING(project_id)
JOIN clients c USING(project_id)
JOIN client_scopes s USING(project_id,client_id,issuer,purpose)
WHERE r.enabled AND r.delivery_enabled AND c.enabled AND c.purpose='DELIVERY'
  AND s.scope='payment-events:deliver'
  AND e.event_type IN ('PAYMENT_APPROVED','PAYMENT_CONFIRM_REJECTED');

CREATE TABLE deliveries (
    event_id uuid PRIMARY KEY REFERENCES result_outbox,
    state text NOT NULL DEFAULT 'READY' CHECK(state IN ('READY','SENDING','DELIVERED','QUARANTINED')),
    attempts int NOT NULL DEFAULT 0 CHECK(attempts BETWEEN 0 AND 10),
    due_at timestamptz NOT NULL DEFAULT now(),
    lease uuid,
    CHECK ((state='SENDING')=(lease IS NOT NULL))
);
CREATE INDEX delivery_due ON deliveries(due_at) WHERE state IN ('READY','SENDING');

CREATE TABLE delivery_history (
    event_id uuid NOT NULL REFERENCES deliveries,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    actor text NOT NULL DEFAULT session_user,
    attempt int NOT NULL,
    outcome text NOT NULL,
    http_status int
);

GRANT USAGE ON SCHEMA payment_v1 TO jjs_v1_deliverer;
GRANT SELECT ON delivery_targets TO jjs_v1_deliverer;
GRANT SELECT, INSERT(event_id), UPDATE(state,attempts,due_at,lease) ON deliveries TO jjs_v1_deliverer;
GRANT INSERT(event_id,attempt,outcome,http_status) ON delivery_history TO jjs_v1_deliverer;
