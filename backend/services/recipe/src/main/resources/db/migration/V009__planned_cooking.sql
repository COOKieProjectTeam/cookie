ALTER TABLE cooking_sessions ALTER COLUMN base_servings TYPE numeric,
 ALTER COLUMN requested_servings TYPE numeric,
 ADD COLUMN planned_cook_id uuid,
 ADD CHECK(base_servings=trunc(base_servings) AND requested_servings=trunc(requested_servings)),
 ADD UNIQUE(account_id,planned_cook_id);
CREATE TABLE planned_start_attempts (
 account_id uuid NOT NULL REFERENCES recipe_account_state ON DELETE CASCADE,
 attempt_id uuid PRIMARY KEY, idempotency_key uuid NOT NULL, request_hash text NOT NULL, planned_cook_id uuid NOT NULL,
 state text NOT NULL DEFAULT 'PENDING' CHECK(state IN ('PENDING','COMMITTED','ABORTED')),
 reason text, session_id uuid, created_at timestamptz NOT NULL DEFAULT clock_timestamp(), confirmed_at timestamptz,
 next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp(), reported_version bigint NOT NULL DEFAULT 0,
 UNIQUE(account_id,idempotency_key), UNIQUE(account_id,session_id),
 FOREIGN KEY(account_id,session_id) REFERENCES cooking_sessions(account_id,id),
 CHECK((state='COMMITTED')=(session_id IS NOT NULL)), CHECK((state='ABORTED')=(reason IS NOT NULL))
);
CREATE INDEX pending_attempts ON planned_start_attempts(next_attempt_at);
CREATE FUNCTION protect_start_outcome() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF (OLD.state<>'PENDING' AND (OLD.state,OLD.reason,OLD.session_id) IS DISTINCT FROM
    (NEW.state,NEW.reason,NEW.session_id)) OR NEW.reported_version<OLD.reported_version
    OR (OLD.confirmed_at IS NOT NULL AND NEW.confirmed_at IS NULL) THEN
    RAISE EXCEPTION 'invalid attempt transition' USING ERRCODE='23514';
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER start_outcome BEFORE UPDATE ON planned_start_attempts FOR EACH ROW EXECUTE FUNCTION protect_start_outcome();
GRANT SELECT,INSERT,UPDATE(state,session_id,reason,confirmed_at,reported_version,next_attempt_at)
 ON planned_start_attempts TO recipe_app;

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
   ('planned_start_attempts','si','','','state,session_id,reason,confirmed_at,reported_version,next_attempt_at'),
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
