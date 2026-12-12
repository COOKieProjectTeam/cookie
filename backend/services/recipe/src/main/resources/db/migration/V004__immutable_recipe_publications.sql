CREATE TABLE recipe_versions (
 recipe_id uuid REFERENCES recipes, version_number bigint CHECK(version_number>=1), snapshot_schema_version integer NOT NULL,
 document jsonb NOT NULL, document_hash text NOT NULL, default_variant_id uuid NOT NULL,
 published_at timestamptz NOT NULL DEFAULT now(), published_by uuid NOT NULL REFERENCES operator_principals,
 PRIMARY KEY(recipe_id,version_number)
);
ALTER TABLE recipes ADD FOREIGN KEY (id,current_version) REFERENCES recipe_versions(recipe_id,version_number);
CREATE TABLE recipe_variant_index (
 recipe_id uuid, version_number bigint, variant_id uuid, is_default boolean NOT NULL,
 recipe_type text NOT NULL CHECK(recipe_type IN ('STANDARD','BUILDER')), title text NOT NULL,
 normalized_title text NOT NULL, description text NOT NULL, cuisine text NOT NULL, difficulty text NOT NULL,
 active_seconds integer NOT NULL CHECK(active_seconds>=0), total_seconds integer NOT NULL CHECK(total_seconds>=active_seconds),
 meal_prep boolean NOT NULL, is_demo boolean NOT NULL, catalog_visible boolean NOT NULL,
 meal_types jsonb NOT NULL, diet_tags jsonb NOT NULL,
 calories numeric(20,3) NOT NULL, protein_g numeric(20,3) NOT NULL, fat_g numeric(20,3) NOT NULL,
 carbs_g numeric(20,3) NOT NULL, fiber_g numeric(20,3) NOT NULL, allergens jsonb NOT NULL,
 default_ingredient_ids jsonb NOT NULL, available_ingredient_ids jsonb NOT NULL,
 normalized_label text NOT NULL, published_at timestamptz NOT NULL,
 PRIMARY KEY(recipe_id,version_number,variant_id),
 FOREIGN KEY(recipe_id,version_number) REFERENCES recipe_versions
);
CREATE UNIQUE INDEX one_default_per_version ON recipe_variant_index(recipe_id,version_number) WHERE is_default;
CREATE FUNCTION project_version() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER
 SET search_path = pg_catalog, public, pg_temp AS $$
DECLARE
 meta jsonb := NEW.document->'metadata';
 item jsonb;
 nutrients jsonb;
BEGIN
 IF (NEW.document->>'recipeId')::uuid IS DISTINCT FROM NEW.recipe_id
    OR (NEW.document->>'version')::bigint IS DISTINCT FROM NEW.version_number
    OR NEW.version_number<>(SELECT coalesce(current_version,0)+1 FROM public.recipes WHERE id=NEW.recipe_id)
 THEN RAISE EXCEPTION 'Invalid publication sequence'; END IF;
 FOR item IN SELECT jsonb_array_elements(NEW.document->'variants') LOOP
  nutrients:=item#>'{perServing,nutritionTotal}';
  INSERT INTO public.recipe_variant_index VALUES (
    NEW.recipe_id,NEW.version_number,(item#>>'{variant,variantId}')::uuid,(item#>>'{variant,default}')::boolean,
    meta->>'type',meta->>'title',NEW.document->>'normalizedTitle',meta->>'description',meta->>'cuisine',meta->>'difficulty',
    (meta->>'activeSeconds')::int,(meta->>'totalSeconds')::int,(meta->>'mealPrep')::boolean,
    (meta->>'isDemo')::boolean,(meta->>'catalogVisible')::boolean,meta->'mealTypes',meta->'dietTags',
    (nutrients->>'calories')::numeric,(nutrients->>'proteinG')::numeric,(nutrients->>'fatG')::numeric,
    (nutrients->>'carbsG')::numeric,(nutrients->>'fiberG')::numeric,item#>'{original,allergens}',
    jsonb_path_query_array(item,'$.original.lines[*].ingredientId'),
    item->'availableIngredientIds',item->>'normalizedLabel',NEW.published_at);
 END LOOP;
 IF NOT EXISTS(SELECT FROM public.recipe_variant_index WHERE recipe_id=NEW.recipe_id AND version_number=NEW.version_number
    AND variant_id=NEW.default_variant_id AND is_default)
 THEN RAISE EXCEPTION 'Default variant missing'; END IF;
 RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION project_version() FROM PUBLIC;
CREATE TRIGGER project_publication AFTER INSERT ON recipe_versions FOR EACH ROW EXECUTE FUNCTION project_version();
CREATE FUNCTION reject_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'Immutable publication'; END $$;
CREATE TRIGGER immutable_versions BEFORE UPDATE OR DELETE OR TRUNCATE ON recipe_versions
 FOR EACH STATEMENT EXECUTE FUNCTION reject_change();
CREATE TRIGGER immutable_projection BEFORE UPDATE OR DELETE OR TRUNCATE ON recipe_variant_index
 FOR EACH STATEMENT EXECUTE FUNCTION reject_change();
GRANT SELECT ON recipes,recipe_versions,recipe_variant_index TO recipe_app;
GRANT SELECT,INSERT ON recipe_versions TO recipe_operator;
GRANT SELECT ON recipe_variant_index TO recipe_operator;
