CREATE TABLE recipe_account_state (
 account_id uuid PRIMARY KEY, preference_revision bigint NOT NULL DEFAULT 0, history_revision bigint NOT NULL DEFAULT 0
);
CREATE TABLE recipe_preferences (
 account_id uuid REFERENCES recipe_account_state ON DELETE CASCADE, recipe_id uuid REFERENCES recipes,
 preference text NOT NULL CHECK(preference IN ('FAVORITE','DO_NOT_RECOMMEND')),
 updated_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY(account_id,recipe_id)
);
CREATE INDEX favorites ON recipe_preferences(account_id,preference,recipe_id);
CREATE TABLE recipe_commands (
 account_id uuid REFERENCES recipe_account_state ON DELETE CASCADE, idempotency_key uuid,
 operation text NOT NULL, request_hash text NOT NULL, result jsonb NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY(account_id,idempotency_key)
);
ALTER TABLE recipe_account_state ENABLE ROW LEVEL SECURITY;
CREATE POLICY state_visible ON recipe_account_state FOR SELECT TO recipe_app USING(true);
CREATE POLICY state_live ON recipe_account_state FOR INSERT TO recipe_app
 WITH CHECK(NOT EXISTS(SELECT FROM account_tombstones t WHERE t.account_id=recipe_account_state.account_id));
CREATE POLICY state_update ON recipe_account_state FOR UPDATE TO recipe_app USING(true)
 WITH CHECK(NOT EXISTS(SELECT FROM account_tombstones t WHERE t.account_id=recipe_account_state.account_id));
CREATE POLICY state_erasure ON recipe_account_state FOR DELETE TO recipe_app
 USING(EXISTS(SELECT FROM account_tombstones t WHERE t.account_id=recipe_account_state.account_id));
GRANT SELECT,INSERT,DELETE,UPDATE(preference_revision,history_revision) ON recipe_account_state TO recipe_app;
GRANT SELECT,INSERT,UPDATE(preference,updated_at),DELETE ON recipe_preferences TO recipe_app;
GRANT SELECT,INSERT ON recipe_commands TO recipe_app;


-- Inspect with the owner's visibility even if someone changes the app's row policies.
CREATE FUNCTION recipe_erased(subject uuid) RETURNS boolean LANGUAGE sql STABLE SECURITY DEFINER
 SET search_path = pg_catalog, public, pg_temp AS $$
 SELECT EXISTS(SELECT FROM public.account_tombstones WHERE account_id=subject)
    AND NOT EXISTS(SELECT FROM public.recipe_account_state WHERE account_id=subject)
$$;
REVOKE ALL ON FUNCTION recipe_erased(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION recipe_erased(uuid) TO recipe_app;

CREATE FUNCTION recipe_rls_signature() RETURNS text LANGUAGE sql STABLE
 SET search_path = pg_catalog, public, pg_temp AS $$
 -- pg_dump restores role names, but the new cluster may allocate different role OIDs.
 SELECT md5(string_agg(concat_ws('|',polname,polcmd,
       ARRAY(SELECT CASE WHEN role_id=0 THEN 'PUBLIC' ELSE pg_get_userbyid(role_id)::text END
             FROM unnest(polroles) role_id ORDER BY 1),polpermissive,
       pg_get_expr(polqual,polrelid),pg_get_expr(polwithcheck,polrelid)),',' ORDER BY polname))
 FROM pg_policy WHERE polrelid='public.recipe_account_state'::regclass
$$;
DO $$
BEGIN
 EXECUTE format('CREATE FUNCTION recipe_rls_expected() RETURNS text LANGUAGE sql IMMUTABLE AS %L',
    'SELECT '||quote_literal(recipe_rls_signature())||'::text');
END $$;
