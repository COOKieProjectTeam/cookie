CREATE TABLE cooking_sessions (
 id uuid PRIMARY KEY, account_id uuid NOT NULL REFERENCES recipe_account_state ON DELETE CASCADE,
 recipe_id uuid NOT NULL, recipe_version bigint NOT NULL, variant_id uuid NOT NULL,
 selection jsonb NOT NULL, base_servings integer NOT NULL CHECK(base_servings BETWEEN 1 AND 9999),
 requested_servings integer NOT NULL CHECK(requested_servings BETWEEN 1 AND 9999),
 snapshot jsonb NOT NULL, expected_yield numeric NOT NULL CHECK(expected_yield>0),
 actual_yield measured CHECK(actual_yield>0), yield_unit text NOT NULL CHECK(yield_unit IN ('SERVING','PIECE')),
 serving_size numeric NOT NULL CHECK(serving_size>0), planned_cook_id uuid CHECK(planned_cook_id IS NULL),
 status text NOT NULL, version bigint NOT NULL DEFAULT 1, started_at timestamptz NOT NULL DEFAULT now(),
 completed_at timestamptz, cancelled_at timestamptz, UNIQUE(account_id,id),
 FOREIGN KEY(recipe_id,recipe_version,variant_id) REFERENCES recipe_variant_index,
 CHECK(yield_unit<>'PIECE' OR actual_yield=trunc(actual_yield)),
 CHECK((status='IN_PROGRESS' AND actual_yield IS NULL AND completed_at IS NULL AND cancelled_at IS NULL)
    OR (status='COMPLETED' AND actual_yield IS NOT NULL AND completed_at IS NOT NULL AND cancelled_at IS NULL)
    OR (status='CANCELLED' AND actual_yield IS NULL AND completed_at IS NULL AND cancelled_at IS NOT NULL))
);
CREATE UNIQUE INDEX cooking_sessions_one_active ON cooking_sessions(account_id,recipe_id) WHERE status='IN_PROGRESS';
CREATE INDEX session_history ON cooking_sessions(account_id,started_at DESC,id DESC) WHERE status IN ('IN_PROGRESS','COMPLETED');
CREATE INDEX session_by_recipe ON cooking_sessions(account_id,recipe_id,started_at DESC);
CREATE TABLE cooking_yield_revisions (
 session_id uuid, account_id uuid NOT NULL, version bigint, actual_yield measured NOT NULL CHECK(actual_yield>0),
 changed_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY(session_id,version),
 FOREIGN KEY(account_id,session_id) REFERENCES cooking_sessions(account_id,id) ON DELETE CASCADE
);
CREATE INDEX session_corrections ON cooking_yield_revisions(account_id,session_id);
GRANT SELECT,INSERT,UPDATE(status,version,actual_yield,completed_at,cancelled_at) ON cooking_sessions TO recipe_app;
GRANT SELECT,INSERT ON cooking_yield_revisions TO recipe_app;
