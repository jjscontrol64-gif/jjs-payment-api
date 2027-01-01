-- One management client per project. Run as the test DB owner after v1-registry.sql, never as a migration.
SET search_path = payment_v1, pg_catalog;
INSERT INTO clients(client_id,project_id,issuer,azp,purpose,audience,enabled)
SELECT gen_random_uuid(),project_id,issuer,lower(project_id) || '-operator','OPERATOR','payment-api',true
FROM clients WHERE purpose='CUSTOMER';
INSERT INTO client_scopes SELECT client_id,project_id,issuer,purpose,'payments:close' FROM clients WHERE purpose='OPERATOR';
INSERT INTO operators(project_id,issuer,subject,enabled)
SELECT project_id,issuer,lower(project_id) || '-admin',true FROM clients WHERE purpose='OPERATOR';
