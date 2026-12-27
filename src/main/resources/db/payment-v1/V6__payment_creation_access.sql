-- Least privilege for registering payments. V5 stays unchanged because it has already been published.
-- jjs_v1_creator must exist before migration, like jjs_v1_reader. It can add READY payments only.
SET LOCAL search_path = payment_v1, pg_catalog;

GRANT USAGE ON SCHEMA payment_v1 TO jjs_v1_creator;
GRANT SELECT (project_id, enabled, revision, verify_url) ON projects TO jjs_v1_creator;
GRANT SELECT ON clients, client_scopes, owners, project_merchants TO jjs_v1_creator;
GRANT SELECT (project_id, payment_id, owner_id, external_order_id, amount, currency,
              reservation_version, status, current_command_id) ON payments TO jjs_v1_creator;
GRANT SELECT (project_id, payment_id, owner_id, client_id, command_id, action,
              key_digest, request_digest) ON commands TO jjs_v1_creator;

-- The evidence trigger runs as the inserting account and reads these two tables at commit.
GRANT SELECT (project_id, payment_id, version, command_id, previous_status, next_status)
    ON payment_history TO jjs_v1_creator;
GRANT SELECT (project_id, payment_id, command_id, sequence) ON result_outbox TO jjs_v1_creator;

-- No UPDATE or DELETE. PG keys and attempt links cannot be supplied, so this account cannot claim an approval.
GRANT INSERT (project_id, owner_id, issuer, subject, member_ref) ON owners TO jjs_v1_creator;
GRANT INSERT (payment_id, project_id, owner_id, merchant_id, external_order_id, pg_order_id, order_name,
              reservation_version, amount, currency, status, current_command_id) ON payments TO jjs_v1_creator;
GRANT INSERT (command_id, project_id, payment_id, owner_id, issuer, client_id, action, key_digest,
              request_digest, digest_version, status, started_at, finished_at) ON commands TO jjs_v1_creator;
GRANT INSERT ON payment_history TO jjs_v1_creator;
