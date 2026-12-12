CREATE TABLE operator_principals (
 id uuid PRIMARY KEY, login text UNIQUE NOT NULL, certificate_spki_sha256 text UNIQUE NOT NULL,
 password_hash text NOT NULL, enabled boolean NOT NULL, credential_epoch bigint NOT NULL DEFAULT 1,
 updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE operator_auth_attempts (
 operator_id uuid PRIMARY KEY REFERENCES operator_principals, window_start timestamptz NOT NULL DEFAULT now(),
 failures integer NOT NULL, blocked_until timestamptz
);
CREATE TABLE operator_commands (
 operator_id uuid REFERENCES operator_principals, idempotency_key uuid, operation text NOT NULL,
 request_hash text NOT NULL, result_ref jsonb NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY(operator_id,idempotency_key)
);
CREATE TABLE editorial_audit (
 id uuid PRIMARY KEY, actor_type text NOT NULL DEFAULT 'EDITOR', operator_id uuid REFERENCES operator_principals,
 occurred_at timestamptz NOT NULL DEFAULT now(),
 action text NOT NULL, entity_type text NOT NULL, entity_id uuid, before_version bigint, after_version bigint,
 request_id uuid NOT NULL, change_digest text NOT NULL
);
CREATE INDEX audit_entity ON editorial_audit(entity_type,entity_id,occurred_at DESC);
CREATE INDEX audit_operator ON editorial_audit(operator_id,occurred_at DESC);
CREATE DOMAIN measured AS numeric CHECK(value BETWEEN 0 AND 1000000 AND scale(trim_scale(value))<=6);
CREATE TABLE ingredient_profiles (
 id uuid PRIMARY KEY, ingredient_id uuid NOT NULL REFERENCES ingredients, editorial_key text NOT NULL,
 label text NOT NULL, version bigint NOT NULL, active boolean NOT NULL,
 calories measured, protein_g measured, fat_g measured, carbs_g measured, fiber_g measured,
 UNIQUE(ingredient_id,editorial_key), UNIQUE(ingredient_id,id)
);
CREATE TABLE ingredient_allergens (
 ingredient_id uuid REFERENCES ingredients, allergen text, PRIMARY KEY(ingredient_id,allergen)
);
CREATE TABLE ingredient_measures (
 id uuid PRIMARY KEY, ingredient_id uuid NOT NULL REFERENCES ingredients, label text NOT NULL,
 base_amount measured NOT NULL CHECK (base_amount>0), position integer NOT NULL, UNIQUE(ingredient_id,label)
);
ALTER TABLE ingredients ADD COLUMN primary_profile_id uuid;
ALTER TABLE ingredients ADD COLUMN document jsonb;
ALTER TABLE ingredients ADD FOREIGN KEY (id,primary_profile_id) REFERENCES ingredient_profiles(ingredient_id,id) DEFERRABLE INITIALLY DEFERRED;
CREATE FUNCTION verify_primary_profile() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF EXISTS(SELECT FROM ingredients i WHERE i.active AND NOT EXISTS(
  SELECT FROM ingredient_profiles p WHERE p.ingredient_id=i.id AND p.id=i.primary_profile_id AND p.active))
 THEN RAISE EXCEPTION 'Missing active primary profile'; END IF;
 RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER primary_ingredient AFTER INSERT OR UPDATE ON ingredients
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION verify_primary_profile();
CREATE CONSTRAINT TRIGGER primary_profile AFTER UPDATE OR DELETE ON ingredient_profiles
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION verify_primary_profile();
GRANT SELECT,INSERT,UPDATE ON operator_principals TO recipe_provisioner;
GRANT INSERT ON editorial_audit TO recipe_provisioner;
GRANT SELECT ON operator_principals TO recipe_operator;
GRANT SELECT,INSERT,UPDATE,DELETE ON operator_auth_attempts,ingredient_aliases,ingredient_allergens,ingredient_measures TO recipe_operator;
GRANT SELECT,INSERT ON editorial_audit,operator_commands TO recipe_operator;
GRANT SELECT,INSERT,UPDATE ON ingredients,ingredient_profiles TO recipe_operator;
GRANT SELECT,UPDATE ON catalog_state TO recipe_operator;
