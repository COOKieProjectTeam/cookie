CREATE TABLE recipes (
 id uuid PRIMARY KEY, editorial_key text UNIQUE NOT NULL, status text NOT NULL DEFAULT 'DRAFT'
 CHECK (status IN ('DRAFT','PUBLISHED','ARCHIVED')), current_version bigint,
 edit_version bigint NOT NULL DEFAULT 0, archived_at timestamptz, created_at timestamptz NOT NULL DEFAULT now(),
 updated_at timestamptz NOT NULL DEFAULT now(), CHECK ((status='DRAFT')=(current_version IS NULL))
);
CREATE TABLE recipe_drafts (
 recipe_id uuid PRIMARY KEY REFERENCES recipes, based_on_version bigint, document jsonb NOT NULL,
 document_hash text NOT NULL, validation_state text NOT NULL, validation_report jsonb NOT NULL DEFAULT '[]',
 review_digest text, updated_by uuid NOT NULL REFERENCES operator_principals, updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE import_batches (
 id uuid PRIMARY KEY, operator_id uuid REFERENCES operator_principals, version bigint NOT NULL DEFAULT 1,
 format_version integer NOT NULL CHECK(format_version=1), created_at timestamptz NOT NULL DEFAULT now()
);
-- Single drafts with explicit verified bindings have no import history.
ALTER TABLE recipe_drafts ADD COLUMN source_batch_id uuid REFERENCES import_batches;
CREATE TABLE import_items (
 source_batch_id uuid REFERENCES import_batches,
 CHECK ((status = 'ERROR') = (recipe_id IS NULL)),
 CHECK (status = 'UNCHANGED' OR (recipe_id IS NULL) = (source_batch_id IS NULL)),
 batch_id uuid REFERENCES import_batches, position integer, editorial_key text, recipe_id uuid REFERENCES recipes,
 draft_version bigint, status text NOT NULL, errors jsonb NOT NULL DEFAULT '[]',PRIMARY KEY(batch_id,position)
);
CREATE TABLE import_requirements (
 id uuid PRIMARY KEY, batch_id uuid REFERENCES import_batches, match_key text NOT NULL,
 requirement jsonb NOT NULL, status text NOT NULL, candidates jsonb NOT NULL, selected_profile_id uuid REFERENCES ingredient_profiles,
 version bigint NOT NULL DEFAULT 1, UNIQUE(batch_id,match_key)
);
CREATE TABLE draft_ingredient_bindings (
 recipe_id uuid REFERENCES recipe_drafts ON DELETE CASCADE, variant_key text, line_key text,
 requirement_id uuid REFERENCES import_requirements, ingredient_id uuid, profile_id uuid,
 ingredient_version bigint, profile_version bigint, binding_mode text NOT NULL DEFAULT 'BATCH',
 confirmed boolean NOT NULL DEFAULT false, frozen jsonb, PRIMARY KEY(recipe_id,variant_key,line_key),
 FOREIGN KEY(ingredient_id,profile_id) REFERENCES ingredient_profiles(ingredient_id,id)
);
-- Batch rows are read by their primary / unique key prefixes, irrespective of status.
CREATE INDEX binding_requirements ON draft_ingredient_bindings(requirement_id);
CREATE INDEX binding_profile ON draft_ingredient_bindings(ingredient_id,profile_id);
GRANT SELECT,INSERT,UPDATE ON recipes,import_batches,import_requirements TO recipe_operator;
GRANT SELECT,INSERT ON import_items TO recipe_operator;
GRANT SELECT,INSERT,UPDATE,DELETE ON recipe_drafts,draft_ingredient_bindings TO recipe_operator;
