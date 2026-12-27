ALTER TABLE operator_principals ADD COLUMN confirm_planning boolean NOT NULL DEFAULT false,
    ADD COLUMN revoke_versions boolean NOT NULL DEFAULT false;
ALTER TABLE operator_commands ADD COLUMN required_privilege text
    CHECK (required_privilege IN ('confirm_planning','revoke_versions'));

CREATE TABLE recipe_version_revocations (
    recipe_id uuid, version_number bigint,
    revoked_by uuid NOT NULL REFERENCES operator_principals,
    revoked_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (recipe_id,version_number),
    FOREIGN KEY (recipe_id,version_number) REFERENCES recipe_versions
);
CREATE TABLE recipe_planning_candidates (
    recipe_id uuid, version_number bigint, variant_id uuid NOT NULL, preset_key text NOT NULL,
    selection_digest text NOT NULL, canonical_selection jsonb NOT NULL,
    profile jsonb NOT NULL, compact jsonb NOT NULL, review_digest text NOT NULL, ingredient_ids uuid[] NOT NULL,
    algorithm integer NOT NULL CHECK(algorithm=1),
    PRIMARY KEY (recipe_id,version_number,preset_key),
    UNIQUE (recipe_id,version_number,selection_digest),
    FOREIGN KEY (recipe_id,version_number,variant_id) REFERENCES recipe_variant_index,
    CHECK (jsonb_typeof(profile)='object' AND profile @> '{"allergensReviewed":true,"distributionPolicy":{"reviewed":true}}')
);
GRANT SELECT ON recipe_version_revocations,recipe_planning_candidates TO recipe_app;
GRANT SELECT,INSERT ON recipe_version_revocations,recipe_planning_candidates TO recipe_operator;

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
