\set ON_ERROR_STOP on
SELECT EXISTS(SELECT FROM pg_publication WHERE pubname='progress_commit_markers') AS configured \gset
\if :configured
DO $$
BEGIN
 IF NOT EXISTS(SELECT FROM pg_replication_slots WHERE slot_name='user_progress'
     AND database=current_database() AND plugin='pgoutput' AND invalidation_reason IS NULL) THEN
  RAISE EXCEPTION 'Missing User commit evidence. Reconcile before resuming writes.';
 END IF;
END $$;
\else
\i /config/progress-capture.sql
\endif
