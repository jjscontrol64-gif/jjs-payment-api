-- psql -X -v ON_ERROR_STOP=1 -v number=... -v reason=... -f verification/acknowledge.sql
-- Run locally as the v1 DB owner. Reasons: INVESTIGATING, PG_INQUIRY, PLANNED, HANDLED.
-- Only payments a delivered notice already mentioned become quiet. HANDLED also ends a contradiction, nothing else.
WITH seen AS (
    UPDATE payment_v1.alert_items i SET acked_at=now(),
        ended_at=CASE WHEN i.kind='RESULT_CONTRADICTED' AND :'reason'='HANDLED' THEN now() END
    FROM payment_v1.alerts a
    WHERE a.number=:'number'::bigint AND i.number=a.number AND i.ended_at IS NULL AND i.told_seq<=a.sent_seq
    RETURNING i.number
)
INSERT INTO payment_v1.alert_acknowledgements(number,reason_code)
SELECT DISTINCT number,:'reason' FROM seen RETURNING number;
