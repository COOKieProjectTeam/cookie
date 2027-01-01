-- Freeze the two old writers before taking any history snapshot.
LOCK TABLE profiles, accepted_goal_versions, hydration_goal_versions, outbox_events IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM outbox_events WHERE event_type='user.initial_weight.requested' AND published_at IS NULL)
    THEN
        RAISE EXCEPTION 'Drain unpublished initial weight requests before retiring the User publisher';
    END IF;
END $$;

-- The Health command sequence is independent of historical nutrition/water revisions.
ALTER TABLE profiles ADD COLUMN health_goal_seq bigint NOT NULL DEFAULT 0 CHECK (health_goal_seq >= 0);
CREATE TABLE pending_health_changes (
    user_id uuid NOT NULL REFERENCES profiles ON DELETE CASCADE,
    seq bigint NOT NULL CHECK (seq > 0),
    payload jsonb NOT NULL CHECK (jsonb_typeof(payload)='object'),
    PRIMARY KEY (user_id, seq)
);

ALTER FUNCTION user_apply_runtime_grants() RENAME TO user_apply_planning_grants;
CREATE FUNCTION user_apply_runtime_grants() RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    PERFORM user_apply_planning_grants();
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='user_app') THEN RETURN; END IF;
    REVOKE INSERT ON accepted_goal_versions, hydration_goal_versions FROM user_app;
    GRANT SELECT, INSERT, DELETE ON pending_health_changes TO user_app;
    GRANT UPDATE(health_goal_seq) ON profiles TO user_app;
END $$;
REVOKE ALL ON FUNCTION user_apply_runtime_grants() FROM PUBLIC;
SELECT user_apply_runtime_grants();
