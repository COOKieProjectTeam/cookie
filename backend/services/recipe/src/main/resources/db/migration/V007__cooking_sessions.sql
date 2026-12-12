CREATE TABLE cooking_sessions (
 id uuid PRIMARY KEY, account_id uuid NOT NULL REFERENCES recipe_account_state ON DELETE CASCADE,
 recipe_id uuid NOT NULL, recipe_version bigint NOT NULL, variant_id uuid NOT NULL,
 selection jsonb NOT NULL, base_servings integer NOT NULL CHECK(base_servings BETWEEN 1 AND 9999),
 requested_servings integer NOT NULL CHECK(requested_servings BETWEEN 1 AND 9999),
 snapshot jsonb NOT NULL, expected_yield numeric NOT NULL CHECK(expected_yield>0),
 actual_yield numeric CHECK(actual_yield>0 AND actual_yield<10000000000 AND scale(trim_scale(actual_yield))<=6), yield_unit text NOT NULL CHECK(yield_unit IN ('SERVING','PIECE')),
 serving_size numeric NOT NULL CHECK(serving_size>0), current_step_index integer NOT NULL DEFAULT 0 CHECK(current_step_index BETWEEN 0 AND 99),
 status text NOT NULL, version bigint NOT NULL DEFAULT 1, started_at timestamptz NOT NULL DEFAULT now(),
 completed_at timestamptz, cancelled_at timestamptz, UNIQUE(account_id,id),
 FOREIGN KEY(recipe_id,recipe_version,variant_id) REFERENCES recipe_variant_index,
 CHECK(yield_unit<>'PIECE' OR actual_yield=trunc(actual_yield)),
 CHECK((status='IN_PROGRESS' AND actual_yield IS NULL AND completed_at IS NULL AND cancelled_at IS NULL)
    OR (status='COMPLETED' AND completed_at IS NOT NULL AND cancelled_at IS NULL)
    OR (status='CANCELLED' AND actual_yield IS NULL AND completed_at IS NULL AND cancelled_at IS NOT NULL))
);
CREATE UNIQUE INDEX cooking_sessions_one_active ON cooking_sessions(account_id,recipe_id) WHERE status='IN_PROGRESS';
CREATE INDEX session_history ON cooking_sessions(account_id,started_at DESC,id DESC) WHERE status IN ('IN_PROGRESS','COMPLETED');
CREATE INDEX session_by_recipe ON cooking_sessions(account_id,recipe_id,started_at DESC);
CREATE TABLE cooking_yield_revisions (
 session_id uuid, account_id uuid NOT NULL, version bigint, actual_yield numeric NOT NULL CHECK(actual_yield>0 AND actual_yield<10000000000 AND scale(trim_scale(actual_yield))<=6),
 changed_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY(session_id,version),
 FOREIGN KEY(account_id,session_id) REFERENCES cooking_sessions(account_id,id) ON DELETE CASCADE
);
CREATE INDEX session_corrections ON cooking_yield_revisions(account_id,session_id);
GRANT SELECT,INSERT,UPDATE(status,version,actual_yield,completed_at,cancelled_at,current_step_index) ON cooking_sessions TO recipe_app;
GRANT SELECT,INSERT ON cooking_yield_revisions TO recipe_app;


CREATE FUNCTION recipe_privileges_ok(principal name) RETURNS boolean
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
   ('recipe_versions','s','si','',''), ('recipe_variant_index','s','s','',''),
   ('recipe_account_state','sid','','','preference_revision,history_revision'),
   ('recipe_preferences','sid','','','preference,updated_at'),
   ('recipe_commands','si','','',''), ('cooking_yield_revisions','si','','',''),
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
