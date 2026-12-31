-- Stop old writers and drain the two-way protocol before the cutover. Hold
-- these locks through the conversion so no old command can slip past the guard.
LOCK TABLE goal_attempts, outbox_events, idempotency_commands, accepted_goal_versions IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT FROM goal_attempts WHERE status='PENDING')
       OR EXISTS (SELECT FROM outbox_events WHERE event_type='user.goal_assessment.requested' AND published_at IS NULL)
    THEN
        RAISE EXCEPTION 'Drain pending assessments and unpublished assessment requests before upgrading User';
    END IF;
END $$;

-- Existing command keys must replay the final result even though the original
-- HTTP response may have been stored before the operation finished.
UPDATE idempotency_commands c
SET response = CASE WHEN a.status='COMPLETED' THEN
        jsonb_strip_nulls(jsonb_build_object(
            'onboardingCompleted', true, 'outcome', a.response->'outcome',
            'reason', a.response->'reason', 'goalRevision', a.response->'goalRevision',
            'hydrationRevision', a.response->'hydrationRevision'))
    ELSE '{"error":"NEEDS_NEW_PREVIEW"}'::jsonb END
FROM goal_attempts a
WHERE c.operation='assessment:' || a.purpose AND c.user_id=a.user_id
    AND c.response->>'onboardingId'=a.id::text;
DO $$
BEGIN
    IF EXISTS (SELECT FROM idempotency_commands WHERE operation IN ('assessment:INITIAL','assessment:RECALC')
        AND NOT (response @> '{"error":"NEEDS_NEW_PREVIEW"}'::jsonb OR
            response ?& ARRAY['onboardingCompleted','outcome','goalRevision','hydrationRevision']))
    THEN
        RAISE EXCEPTION 'Unresolved assessment command evidence in User';
    END IF;
END $$;

ALTER TABLE accepted_goal_versions ADD COLUMN receipt_id uuid;
UPDATE accepted_goal_versions g SET receipt_id=a.receipt_id
FROM goal_attempts a WHERE g.user_id=a.user_id AND g.attempt_id=a.id AND a.status='COMPLETED';
ALTER TABLE accepted_goal_versions
    ALTER COLUMN receipt_id SET NOT NULL,
    ADD UNIQUE (user_id,receipt_id),
    DROP COLUMN attempt_id;
DROP TABLE goal_attempts;

-- Restore exactly the V004 grants still needed by the runtime. V005 and later
-- migrations call this helper through user_apply_runtime_grants().
CREATE OR REPLACE FUNCTION user_apply_goal_grants() RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    PERFORM user_apply_lifecycle_grants();
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='user_app') THEN RETURN; END IF;
    GRANT UPDATE(sex,birth_date,onboarding_completed) ON profiles TO user_app;
    REVOKE INSERT ON nutrition_goal_versions FROM user_app;
    GRANT SELECT,INSERT ON accepted_goal_versions TO user_app;
END $$;
REVOKE ALL ON FUNCTION user_apply_goal_grants() FROM PUBLIC;
SELECT user_apply_runtime_grants();
