-- Disposable GAME/SHOP fixtures. Run as the test DB owner, never as an application migration.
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
INSERT INTO owners
SELECT project_id,gen_random_uuid(),'https://id.invalid/realms/test','person',lower(project_id) || '-member'
FROM projects;
INSERT INTO merchant_accounts SELECT gen_random_uuid(),'MOCK',project_id,'vault-ref' FROM projects;
INSERT INTO project_merchants SELECT account_ref,merchant_id,true FROM merchant_accounts;

INSERT INTO payments(payment_id,project_id,owner_id,merchant_id,external_order_id,pg_order_id,order_name,
                     reservation_version,amount,currency,status,current_command_id)
SELECT gen_random_uuid(),project_id,owner_id,merchant_id,'ORDER-001','PG-' || project_id,'Sample',
       1,CASE project_id WHEN 'GAME' THEN 10000 ELSE 30000 END,'KRW','READY',gen_random_uuid()
FROM owners JOIN project_merchants USING (project_id);
INSERT INTO commands(command_id,project_id,payment_id,owner_id,issuer,client_id,action,
                     key_digest,request_digest,digest_version,status,started_at,finished_at)
SELECT p.current_command_id,p.project_id,p.payment_id,p.owner_id,c.issuer,c.client_id,'CREATE',
       decode(repeat('01',32),'hex'),decode(repeat('02',32),'hex'),1,'READY',now(),now()
FROM payments p JOIN clients c USING (project_id) WHERE c.purpose='CUSTOMER';
INSERT INTO payment_history
SELECT project_id,payment_id,0,current_command_id,NULL,'READY','CREATED',gen_random_uuid(),now() FROM payments;

-- next transaction
INSERT INTO attempts(attempt_digest,project_id,payment_id,owner_id,expires_at,state,closed_at,consumed_by,issued_at)
SELECT decode(repeat('03',32),'hex'),project_id,payment_id,owner_id,now()+interval '1 min',
       'CONSUMED',now(),gen_random_uuid(),now()-interval '1 min'
FROM payments WHERE project_id='GAME';
INSERT INTO commands(command_id,project_id,payment_id,owner_id,issuer,client_id,action,
                     key_digest,request_digest,digest_version,status,attempt_digest)
SELECT a.consumed_by,a.project_id,a.payment_id,a.owner_id,c.issuer,c.client_id,'CONFIRM',
       decode(repeat('04',32),'hex'),decode(repeat('05',32),'hex'),1,'CONFIRMING',a.attempt_digest
FROM attempts a JOIN clients c USING (project_id) WHERE c.purpose='CUSTOMER';
UPDATE payments SET status='CONFIRMING',current_command_id=a.consumed_by,version=1,
       pg_key_ref='virtual-ref',pg_key_digest=decode(repeat('06',32),'hex')
FROM attempts a WHERE payments.payment_id=a.payment_id;
INSERT INTO payment_history
SELECT project_id,payment_id,1,current_command_id,'READY','CONFIRMING','CLAIMED',gen_random_uuid(),now()
FROM payments WHERE project_id='GAME';

-- next transaction
UPDATE commands SET status='PAID',finished_at=clock_timestamp() WHERE action='CONFIRM';
UPDATE payments SET status='PAID',version=2,last_sequence=1 WHERE project_id='GAME';
INSERT INTO payment_history
SELECT project_id,payment_id,2,current_command_id,'CONFIRMING','PAID','APPROVED',gen_random_uuid(),now()
FROM payments WHERE project_id='GAME';
INSERT INTO result_outbox(event_id,project_id,payment_id,command_id,event_type,sequence)
SELECT gen_random_uuid(),project_id,payment_id,current_command_id,'PAYMENT_APPROVED',1
FROM payments WHERE project_id='GAME';
