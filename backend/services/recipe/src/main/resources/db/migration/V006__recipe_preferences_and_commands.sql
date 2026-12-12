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
CREATE INDEX command_time ON recipe_commands(account_id,created_at);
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
