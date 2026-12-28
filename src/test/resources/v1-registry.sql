-- Disposable GAME/SHOP registry with no members or payments. Run as the test DB owner, never as a migration.
SET search_path = payment_v1, pg_catalog;
INSERT INTO projects(project_id,organization_ref,enabled,verify_url,return_url,delivery_url)
SELECT id,'JJS',true,'https://' || lower(id) || '.invalid/internal/v1/orders/verify',
       'https://web.invalid/back','https://events.invalid/inbox'
FROM (VALUES ('GAME'),('SHOP')) AS t(id);
INSERT INTO clients(client_id,project_id,issuer,azp,purpose,audience,enabled,worker_subject,credential_ref)
SELECT gen_random_uuid(),project_id,'https://id.invalid/realms/test',lower(project_id) || suffix,
       kind, CASE WHEN kind='ORDER_CHECK' THEN lower(project_id) || '-orders' ELSE 'payment-api' END,
       true,CASE WHEN kind='WORKER' THEN lower(project_id) || '-machine' END,
       CASE WHEN kind='ORDER_CHECK' THEN lower(project_id) || '-ref' END
FROM projects CROSS JOIN (VALUES ('-web','CUSTOMER'),('-worker','WORKER'),('-check','ORDER_CHECK')) AS x(suffix,kind);
INSERT INTO client_scopes
SELECT client_id,project_id,issuer,purpose,
       CASE purpose WHEN 'CUSTOMER' THEN 'payments:read' WHEN 'WORKER' THEN 'payment-events:read' ELSE 'orders:verify' END
FROM clients;
INSERT INTO client_scopes
SELECT client_id,project_id,issuer,purpose,scope FROM clients
CROSS JOIN (VALUES ('payments:create'),('payments:confirm'),('payments:cancel'),('payments:reconcile')) AS w(scope) WHERE purpose='CUSTOMER';
INSERT INTO merchant_accounts SELECT gen_random_uuid(),'MOCK',project_id,'vault-ref' FROM projects;
INSERT INTO project_merchants SELECT account_ref,merchant_id,true FROM merchant_accounts;
