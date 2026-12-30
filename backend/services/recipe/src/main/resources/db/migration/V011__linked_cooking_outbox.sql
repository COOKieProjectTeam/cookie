-- Stop writers, drain the previous protocol and migrate before enabling the new publisher.
-- Never turn an unconfirmed cross-service decision into an invented local failure.
DO $$
BEGIN
 IF EXISTS (SELECT FROM planned_start_attempts WHERE state='PENDING' OR confirmed_at IS NULL OR next_attempt_at IS NOT NULL)
 THEN RAISE EXCEPTION 'Drain all planned cooking decisions before upgrading Recipe'; END IF;
END $$;

-- Existing successful commands already have receipts. Keep failed keys final across the cutover.
INSERT INTO recipe_commands(account_id,idempotency_key,operation,request_hash,result,created_at)
 SELECT account_id,idempotency_key,'planned/legacy',request_hash,jsonb_build_object('plannedRejection',reason),created_at
 FROM planned_start_attempts WHERE state='ABORTED';
REVOKE INSERT,UPDATE(state,session_id,reason,confirmed_at,reported_version,next_attempt_at)
 ON planned_start_attempts FROM recipe_app;
DROP INDEX pending_attempts;

CREATE TABLE outbox_events (
 event_id uuid PRIMARY KEY,
 account_id uuid NOT NULL,
 session_id uuid NOT NULL,
 version bigint NOT NULL CHECK (version>0),
 envelope jsonb NOT NULL,
 occurred_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 available_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 claim_id uuid, claimed_until timestamptz, attempts integer NOT NULL DEFAULT 0,
 published_at timestamptz, last_error text,
 FOREIGN KEY (account_id,session_id) REFERENCES cooking_sessions(account_id,id) ON DELETE CASCADE,
 UNIQUE(account_id,session_id,version),
 CHECK ((claim_id IS NULL)=(claimed_until IS NULL))
);
CREATE INDEX recipe_outbox_due ON outbox_events(available_at,event_id) WHERE published_at IS NULL;
GRANT SELECT,INSERT,UPDATE(available_at,claim_id,claimed_until,attempts,published_at,last_error)
 ON outbox_events TO recipe_app;

CREATE OR REPLACE FUNCTION recipe_privileges_ok(principal name) RETURNS boolean
LANGUAGE sql STABLE SET search_path = pg_catalog, public, pg_temp AS $$
 WITH required(rel,app,editor,provisioner,partial_updates) AS (VALUES
   ('ingredients','s','siu','',''), ('ingredient_aliases','s','sid','',''),
   ('catalog_state','s','su','',''), ('recipe_delivery_guard','s','','',''),
   ('account_tombstones','si','','',''), ('inbox_events','si','','',''),
   ('message_quarantine','si','','',''), ('operator_principals','','s','siu',''),
   ('operator_auth_attempts','','siud','',''), ('operator_commands','','si','',''),
   ('editorial_audit','','si','i',''), ('ingredient_profiles','','siu','',''),
   ('ingredient_allergens','','sid','',''), ('ingredient_measures','','sid','',''),
   ('recipes','s','siu','',''), ('recipe_drafts','','siud','',''),
   ('import_batches','','siu','',''), ('import_items','','si','',''),
   ('import_requirements','','siu','',''), ('draft_ingredient_bindings','','siud','',''),
   ('recipe_planning_candidates','s','si','',''), ('recipe_version_revocations','s','si','',''),
   ('recipe_versions','s','si','',''), ('recipe_variant_index','s','s','',''),
   ('recipe_account_state','sid','','','preference_revision,history_revision'),
   ('recipe_preferences','sid','','','preference,updated_at'),
   ('recipe_commands','si','','',''), ('cooking_yield_revisions','si','','',''),
   ('planned_start_attempts','s','','',''), ('outbox_events','si','','','available_at,claim_id,claimed_until,attempts,published_at,last_error'),
   ('cooking_sessions','si','','','status,version,actual_yield,completed_at,cancelled_at,current_step_index'),
   ('flyway_schema_history','','','','')
 ), expected AS (
   SELECT to_regclass('public.'||rel) AS oid,partial_updates,
      CASE principal WHEN 'recipe_app' THEN app WHEN 'recipe_operator' THEN editor
           WHEN 'recipe_provisioner' THEN provisioner END AS rights
   FROM required
 )
 SELECT principal IN ('recipe_app','recipe_operator','recipe_provisioner')
    AND NOT EXISTS (SELECT FROM pg_roles WHERE rolname=principal AND
       (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls))
    AND NOT EXISTS (SELECT FROM pg_auth_members WHERE member=principal::regrole)
    AND NOT has_schema_privilege(principal,'public','CREATE')
    AND NOT has_function_privilege(principal,'public.project_version()','EXECUTE')
    AND NOT has_database_privilege(principal,current_database(),'CREATE')
    AND has_function_privilege(principal,'public.observe_recipe_delivery(text,bigint,bigint,timestamptz,boolean)','EXECUTE')=(principal='recipe_app')
    AND (SELECT relrowsecurity FROM pg_class WHERE oid='public.recipe_account_state'::regclass)
    AND public.recipe_rls_signature() = public.recipe_rls_expected()
    AND has_function_privilege(principal,'public.recipe_erased(uuid)','EXECUTE')=(principal='recipe_app')
    AND NOT EXISTS (
      SELECT FROM expected e WHERE e.oid IS NULL
       OR has_table_privilege(principal,e.oid,'TRUNCATE,TRIGGER,REFERENCES,MAINTAIN')
       OR has_table_privilege(principal,e.oid,'DELETE') <> (rights LIKE '%d%')
       OR has_table_privilege(principal,e.oid,'SELECT') <> (rights LIKE '%s%')
       OR has_table_privilege(principal,e.oid,'INSERT') <> (rights LIKE '%i%')
       OR has_table_privilege(principal,e.oid,'UPDATE') <> (rights LIKE '%u%')
       OR EXISTS (SELECT FROM pg_attribute a WHERE a.attrelid=e.oid AND a.attnum>0 AND NOT a.attisdropped AND (
          has_column_privilege(principal,e.oid,a.attnum,'REFERENCES')
          OR has_column_privilege(principal,e.oid,a.attnum,'SELECT') <> (rights LIKE '%s%')
          OR has_column_privilege(principal,e.oid,a.attnum,'INSERT') <> (rights LIKE '%i%')
          OR has_column_privilege(principal,e.oid,a.attnum,'UPDATE') <>
             (rights LIKE '%u%' OR (principal='recipe_app' AND a.attname=ANY(string_to_array(partial_updates,','))))
       ))
    )
    AND NOT EXISTS (SELECT FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(d.defaclacl) a
       WHERE d.defaclobjtype='r' AND a.grantee IN (0,principal::regrole::oid))
$$;
REVOKE ALL ON FUNCTION recipe_privileges_ok(name) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION recipe_privileges_ok(name) TO recipe_app,recipe_operator;
