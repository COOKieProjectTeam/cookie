-- Persist the safe error response together with the owner's terminal decision.
ALTER TABLE planned_start_attempts ALTER COLUMN reason TYPE jsonb USING
 CASE WHEN reason IS NOT NULL THEN jsonb_build_object('code',reason,'status',409,'details','{}'::jsonb) END;
ALTER TABLE planned_start_attempts ALTER COLUMN next_attempt_at DROP NOT NULL;
UPDATE planned_start_attempts a SET next_attempt_at=NULL
 WHERE confirmed_at IS NOT NULL AND NOT EXISTS (
    SELECT FROM cooking_sessions s WHERE s.account_id=a.account_id AND s.id=a.session_id AND s.version>a.reported_version);
DROP INDEX pending_attempts;
CREATE INDEX pending_attempts ON planned_start_attempts(next_attempt_at) WHERE next_attempt_at IS NOT NULL;
