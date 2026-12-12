-- Pre-upgrade quarantine entries have no trustworthy stream generation.
-- Keep them in a separate namespace, also used by a rolled-back binary.
ALTER TABLE message_quarantine
 ADD COLUMN stream_created_at timestamptz NOT NULL DEFAULT '-infinity',
 DROP CONSTRAINT message_quarantine_pkey,
 ADD PRIMARY KEY (stream_created_at, stream_sequence);

ALTER TABLE inbox_events
 ADD COLUMN consumer_name text NOT NULL DEFAULT 'progress-v1',
 ADD COLUMN event_type text NOT NULL DEFAULT 'unknown';
ALTER TABLE outbox_events ADD COLUMN last_error text;

-- Account erasure covers published rows as well as the pending queue.
CREATE INDEX progress_outbox_account ON outbox_events(user_id);
CREATE INDEX source_groups_high ON source_groups(user_id, owner, last_seq);
CREATE INDEX source_cuts_high ON source_cuts(user_id, owner, through_seq);

-- A temporary hold must reach every replica, independently of the permanent latch.
ALTER TABLE progress_broker_checkpoint ADD COLUMN reads_allowed boolean NOT NULL DEFAULT false;

-- Shared by reads, calendar work and claims of snapshots queued before this upgrade.
CREATE FUNCTION progress_baseline_known(account uuid) RETURNS boolean LANGUAGE sql STABLE
 SET search_path = pg_catalog, public, pg_temp AS $$
 SELECT COALESCE((SELECT f.payload->>'baseline'='true'
   FROM source_facts f JOIN source_cursors c USING(user_id,owner)
   WHERE f.user_id=account AND f.owner='user' AND f.kind='user.profile.updated'
     AND f.source_seq<=c.applied_through
   ORDER BY f.source_seq LIMIT 1),false)
$$;
REVOKE ALL ON FUNCTION progress_baseline_known(uuid) FROM PUBLIC;

-- Converge just the Progress objects. Other roles, schemas and the owner's
-- defaults remain operator-managed. Run this hook as the migration owner.
CREATE OR REPLACE FUNCTION progress_apply_runtime_grants() RETURNS void LANGUAGE plpgsql
 SET search_path = pg_catalog, public, pg_temp AS $$
BEGIN
 IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname='progress_app') THEN RETURN; END IF;
 IF EXISTS (
  SELECT FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(d.defaclacl) a
  WHERE d.defaclrole=current_user::regrole AND d.defaclobjtype='r'
    AND (d.defaclnamespace=0 OR d.defaclnamespace='public'::regnamespace)
    AND CASE WHEN a.grantee=0 THEN true ELSE (pg_has_role('progress_app',a.grantee,'USAGE') OR pg_has_role('progress_app',a.grantee,'SET')) END
 ) THEN
  RAISE EXCEPTION 'Review owner default table privileges for Progress before granting runtime access';
 END IF;
 REVOKE CREATE ON SCHEMA public FROM progress_app;
 GRANT USAGE ON SCHEMA public TO progress_app;
 GRANT EXECUTE ON FUNCTION progress_baseline_known(uuid) TO progress_app;
 REVOKE ALL ON progress_accounts,account_tombstones,inbox_events,message_quarantine,
  source_cursors,source_facts,source_groups,source_cuts,source_requests,calendar_days,
  day_results,notification_versions,outbox_events,progress_broker_checkpoint,progress_broker_receipts
  FROM PUBLIC,progress_app;

 GRANT SELECT,INSERT ON account_tombstones,inbox_events,message_quarantine,
  source_cursors,source_facts,source_groups,source_cuts,source_requests,calendar_days,
  day_results,notification_versions,outbox_events,progress_broker_checkpoint TO progress_app;
 GRANT SELECT,INSERT,DELETE ON progress_accounts,progress_broker_receipts TO progress_app;
 GRANT UPDATE(next_due_at,confirmed_streak,confirmed_best,last_confirmed_date,first_goal_applied)
  ON progress_accounts TO progress_app;
 GRANT UPDATE(applied_through) ON source_cursors TO progress_app;
 GRANT UPDATE(last_requested_at) ON source_requests TO progress_app;
 GRANT UPDATE(state,goal_seq) ON calendar_days TO progress_app;
 GRANT UPDATE(version,payload) ON notification_versions TO progress_app;
 GRANT UPDATE(available_at,published_at,claim_id,claimed_until,attempts,last_error) ON outbox_events TO progress_app;
 GRANT UPDATE(ack_floor,reconciliation_required,consumer_created_at,ack_delivery_floor,
  verified_through,sample_first,sample_last,sample_count,reads_allowed) ON progress_broker_checkpoint TO progress_app;

 -- Reject roles that can circumvent the direct grants, including via SET ROLE.
 IF EXISTS (
  SELECT FROM pg_roles r
  WHERE (pg_has_role('progress_app',r.oid,'USAGE') OR pg_has_role('progress_app',r.oid,'SET')) AND (
   r.rolsuper OR r.rolbypassrls OR r.rolcreaterole OR has_schema_privilege(r.oid,'public','CREATE')
   OR (r.rolname <> 'progress_app' AND EXISTS (
    SELECT FROM unnest(ARRAY['progress_accounts','account_tombstones','inbox_events','message_quarantine',
     'source_cursors','source_facts','source_groups','source_cuts','source_requests','calendar_days',
     'day_results','notification_versions','outbox_events','progress_broker_checkpoint','progress_broker_receipts']) AS t(name)
    WHERE has_table_privilege(r.oid,t.name,'DELETE,TRUNCATE,TRIGGER')
       OR has_any_column_privilege(r.oid,t.name,'INSERT,UPDATE')
   ))
  )
 ) THEN
  RAISE EXCEPTION 'Review inherited Progress runtime privileges';
 END IF;
END $$;
REVOKE ALL ON FUNCTION progress_apply_runtime_grants() FROM PUBLIC;
SELECT progress_apply_runtime_grants();
