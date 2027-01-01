-- Telling a person about payments that no longer settle by themselves. V5 to V12 stay unchanged.
-- jjs_v1_alerter must exist before migration. It reads one view and writes only the alert tables.
SET LOCAL search_path = payment_v1, pg_catalog;

-- One open alert per situation and project. It carries at most one notice that still has to go out.
CREATE TABLE alerts (
    number bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    kind text NOT NULL CHECK (kind IN ('APPROVAL_UNRESOLVED','CANCELLATION_UNRESOLVED','RESULT_UNDELIVERED',
        'RESULT_CONTRADICTED','LOOKUP_STALLED','RECHECK_UNANSWERED','CLOSED_BY_OPERATOR')),
    project_id ref NOT NULL REFERENCES projects,
    level text NOT NULL CHECK (level IN ('URGENT','TODAY','INFO')),
    opened_at timestamptz NOT NULL DEFAULT now(),
    ended_at timestamptz,
    raised boolean NOT NULL DEFAULT false,
    notice text CHECK (notice IN ('OPENED','CHANGED','REPEATED','RESOLVED')),
    noticed_at timestamptz,
    due_at timestamptz,
    lease uuid,
    attempts int NOT NULL DEFAULT 0 CHECK (attempts>=0),
    seq int NOT NULL DEFAULT 0 CHECK (seq>=0),
    sent_seq int NOT NULL DEFAULT 0 CHECK (sent_seq BETWEEN 0 AND seq),
    sent_at timestamptz,
    CHECK ((notice IS NULL)=(noticed_at IS NULL) AND (notice IS NULL)=(due_at IS NULL)),
    CHECK (lease IS NULL OR notice IS NOT NULL),
    CHECK ((sent_at IS NULL)=(sent_seq=0))
);
CREATE UNIQUE INDEX one_open_alert ON alerts(kind,project_id) WHERE ended_at IS NULL;
CREATE INDEX alert_notice_due ON alerts(due_at) WHERE notice IS NOT NULL;

-- The payments behind an alert. subject is a command, or an event for RESULT_UNDELIVERED.
-- told_seq is the notice that first mentioned it. A person has been told only once that notice was accepted.
CREATE TABLE alert_items (
    number bigint NOT NULL REFERENCES alerts,
    kind text NOT NULL,
    subject uuid NOT NULL,
    detail ref NOT NULL,
    stage int NOT NULL CHECK (stage IN (0,1)),
    since timestamptz NOT NULL,
    ended_at timestamptz,
    told_seq int,
    acked_at timestamptz
);
CREATE UNIQUE INDEX one_open_item ON alert_items(kind,subject,detail) WHERE ended_at IS NULL;
CREATE INDEX items_of_alert ON alert_items(number);

CREATE TABLE alert_notices (
    number bigint NOT NULL REFERENCES alerts,
    seq int NOT NULL,
    attempt int NOT NULL,
    notice text NOT NULL,
    outcome text NOT NULL CHECK (outcome IN ('SENDING','SENT','FAILED')),
    http_status int,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

-- Who looked at an alert and why it may be quiet. Written by verification/acknowledge.sql, never by the server.
CREATE TABLE alert_acknowledgements (
    number bigint NOT NULL REFERENCES alerts,
    reason_code text NOT NULL CHECK (reason_code IN ('INVESTIGATING','PG_INQUIRY','PLANNED','HANDLED')),
    actor text NOT NULL DEFAULT session_user,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX unfinished_command ON commands(started_at) WHERE finished_at IS NULL;

-- Everything a person should know right now, computed from the payments themselves rather than from a log line.
-- It holds no order number, member, amount, PG key or reason. The times are this project's own choice.
CREATE VIEW alert_conditions AS
-- The lookup at 40 minutes, or 15 for a cancellation, may run up to 10% late. It gets to answer first.
SELECT CASE action WHEN 'CONFIRM' THEN 'APPROVAL_UNRESOLVED' ELSE 'CANCELLATION_UNRESOLVED' END AS kind,
       'TODAY' AS level,project_id,command_id AS subject,'-' AS detail,0 AS stage,started_at AS since
FROM commands WHERE finished_at IS NULL AND action IN ('CONFIRM','CANCEL')
  AND started_at<=now()-CASE action WHEN 'CONFIRM' THEN interval '50 minutes' ELSE interval '20 minutes' END
UNION ALL
-- Outbox first: a project whose delivery is switched off has no delivery row at all.
-- Sending an event again does not end its alert. Only its delivery does.
SELECT 'RESULT_UNDELIVERED','URGENT',e.project_id,e.event_id,'-',
       CASE WHEN d.state='QUARANTINED' THEN 1 ELSE 0 END,e.occurred_at
FROM result_outbox e LEFT JOIN deliveries d USING (event_id)
WHERE d.state IS DISTINCT FROM 'DELIVERED' AND (d.state='QUARANTINED' OR e.occurred_at<=now()-interval '30 minutes'
  OR EXISTS (SELECT 1 FROM alert_items i WHERE i.kind='RESULT_UNDELIVERED' AND i.subject=e.event_id AND i.ended_at IS NULL))
UNION ALL
-- Nothing in the payments ends this one. A person has to record that it was handled.
SELECT 'RESULT_CONTRADICTED','URGENT',b.project_id,x.command_id,x.seen_code,0,x.recorded_at
FROM contradictions x JOIN commands b USING (command_id)
WHERE NOT EXISTS (SELECT 1 FROM alert_items i WHERE i.kind='RESULT_CONTRADICTED' AND i.subject=x.command_id
  AND i.detail=x.seen_code AND i.ended_at IS NOT NULL)
UNION ALL
SELECT 'LOOKUP_STALLED','URGENT',b.project_id,b.command_id,'-',0,coalesce(l.due_at,b.started_at)
FROM commands b LEFT JOIN lookups l USING (command_id)
WHERE b.finished_at IS NULL AND b.action IN ('CONFIRM','CANCEL')
  AND coalesce(l.due_at,b.started_at)<=now()-interval '10 minutes'
UNION ALL
SELECT 'LOOKUP_STALLED','URGENT',c.project_id,c.command_id,'-',0,r.due_at
FROM closure_rechecks r JOIN closures c USING (command_id)
WHERE r.finished_at IS NULL AND r.due_at<=now()-interval '10 minutes'
UNION ALL
SELECT 'RECHECK_UNANSWERED','TODAY',c.project_id,c.command_id,'-',0,c.closed_at
FROM closure_rechecks r JOIN closures c USING (command_id)
WHERE r.finished_at IS NULL AND (r.attempts>3 OR r.attempts=3 AND r.lease IS NULL)
UNION ALL
-- Told once, so that a stolen operator account is noticed. Old closures are not news.
SELECT 'CLOSED_BY_OPERATOR','INFO',c.project_id,c.command_id,'-',0,c.closed_at
FROM closures c LEFT JOIN alert_items i ON i.kind='CLOSED_BY_OPERATOR' AND i.subject=c.command_id
WHERE i.ended_at IS NULL AND (i.subject IS NOT NULL OR c.closed_at>now()-interval '1 day');

GRANT USAGE ON SCHEMA payment_v1 TO jjs_v1_alerter;
GRANT SELECT ON alert_conditions, alerts, alert_items TO jjs_v1_alerter;
GRANT INSERT (kind, project_id, level),
      UPDATE (level, ended_at, raised, notice, noticed_at, due_at, lease, attempts, seq, sent_seq, sent_at)
    ON alerts TO jjs_v1_alerter;
GRANT INSERT (number, kind, subject, detail, stage, since), UPDATE (stage, ended_at, told_seq, acked_at)
    ON alert_items TO jjs_v1_alerter;
GRANT INSERT (number, seq, attempt, notice, outcome, http_status) ON alert_notices TO jjs_v1_alerter;
