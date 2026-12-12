-- Execute with psql as a database operator after Flyway and before accepting writes.
-- The operator creates nutrition_progress_capture (LOGIN) and a separate
-- nutrition_progress_replication (LOGIN REPLICATION) with service-local access.
-- Refer to the service README for the privileges of the replication credential.
\set ON_ERROR_STOP on
BEGIN;
GRANT USAGE ON SCHEMA public TO nutrition_progress_capture;
GRANT SELECT ON progress_commit_markers, progress_source_accounts, progress_source_commits,
 progress_source_cuts, progress_wal_cursor TO nutrition_progress_capture;
GRANT UPDATE(observed_at,fenced_through,evidence_fault,captured_seq) ON progress_source_accounts TO nutrition_progress_capture;
GRANT INSERT ON progress_source_commits, progress_source_cuts, progress_source_faults, outbox_events TO nutrition_progress_capture;
GRANT UPDATE(end_lsn) ON progress_wal_cursor TO nutrition_progress_capture;
DROP POLICY IF EXISTS progress_capture_read ON progress_source_accounts;
DROP POLICY IF EXISTS progress_capture_update ON progress_source_accounts;
CREATE POLICY progress_capture_read ON progress_source_accounts FOR SELECT TO nutrition_progress_capture USING (true);
CREATE POLICY progress_capture_update ON progress_source_accounts FOR UPDATE TO nutrition_progress_capture USING (true) WITH CHECK (true);
DO $$
BEGIN
 IF NOT EXISTS (SELECT FROM pg_publication WHERE pubname='progress_commit_markers') THEN
   CREATE PUBLICATION progress_commit_markers FOR TABLE public.progress_commit_markers (marker_id)
     WITH (publish = 'insert');
 END IF;
 IF NOT EXISTS (SELECT FROM pg_publication WHERE pubname='progress_commit_markers'
       AND pubinsert AND NOT (pubupdate OR pubdelete OR pubtruncate OR puballtables))
    OR (SELECT count(*) FROM pg_publication_tables WHERE pubname='progress_commit_markers') <> 1
    OR NOT EXISTS (SELECT FROM pg_publication_tables WHERE pubname='progress_commit_markers'
       AND schemaname='public' AND tablename='progress_commit_markers'
       AND attnames=ARRAY['marker_id']::name[] AND rowfilter IS NULL) THEN
   RAISE EXCEPTION 'Unexpected progress publication. Refusing to modify existing capture.';
 END IF;
 IF EXISTS (SELECT FROM pg_replication_slots WHERE slot_name='nutrition_progress'
     AND (database IS DISTINCT FROM current_database() OR plugin IS DISTINCT FROM 'pgoutput'
       OR slot_type<>'logical' OR temporary OR wal_status='lost' OR invalidation_reason IS NOT NULL))
    OR (NOT EXISTS (SELECT FROM pg_replication_slots WHERE slot_name='nutrition_progress')
       AND (EXISTS (SELECT FROM progress_wal_cursor WHERE end_lsn <> '0/0')
         OR EXISTS (SELECT FROM progress_commit_markers))) THEN
   RAISE EXCEPTION 'Invalid or lost Nutrition slot. Restore capture evidence before provisioning.';
 END IF;
END $$;
COMMIT;
-- A repeated invocation must not reset or advance the existing slot.
SELECT (pg_create_logical_replication_slot('nutrition_progress','pgoutput')).slot_name
WHERE NOT EXISTS (SELECT FROM pg_replication_slots WHERE slot_name='nutrition_progress');
