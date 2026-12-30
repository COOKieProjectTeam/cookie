-- Drain the old request/result path before cutover. The first-weight row,
-- including a manual deletion, remains the durable per-account deduplication key.
LOCK TABLE assessment_executions, outbox_events IN ACCESS EXCLUSIVE MODE;
DO $drain$
BEGIN
    IF EXISTS (SELECT 1 FROM outbox_events WHERE event_type='health.goal_assessment.resolved' AND published_at IS NULL) THEN
        RAISE EXCEPTION 'Drain the assessment result outbox before migrating Health';
    END IF;
END
$drain$;

CREATE OR REPLACE FUNCTION health_apply_runtime_grants() RETURNS void LANGUAGE plpgsql AS $grant$
BEGIN
    PERFORM health_apply_measurement_grants();
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='health_app') THEN
        GRANT UPDATE(measurement_offset_minutes,measurement_local_date) ON weight_measurements TO health_app;
        GRANT SELECT,INSERT,DELETE ON connection_summaries TO health_app;
        GRANT UPDATE(active_count,version) ON connection_summaries TO health_app;
    END IF;
END
$grant$;
DROP FUNCTION health_apply_assessment_grants();
DROP TABLE assessment_executions;
SELECT health_apply_runtime_grants();
