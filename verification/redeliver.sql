-- psql -X -v ON_ERROR_STOP=1 -v event_id=... -f verification/redeliver.sql
-- Run locally as the v1 DB owner. Only a quarantined event can start another cycle.
WITH reset AS (
    UPDATE payment_v1.deliveries SET state='READY', attempts=0, due_at=now()
    WHERE event_id=:'event_id'::uuid AND state='QUARANTINED'
    RETURNING event_id
)
INSERT INTO payment_v1.delivery_history(event_id,attempt,outcome)
SELECT event_id,0,'MANUAL_REQUEUE' FROM reset RETURNING event_id;
