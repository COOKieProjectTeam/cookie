CREATE TABLE planning_constraints (
    user_id uuid PRIMARY KEY REFERENCES profiles ON DELETE CASCADE,
    planning_revision bigint NOT NULL DEFAULT 1 CHECK (planning_revision > 0),
    override_revision bigint NOT NULL DEFAULT 0,
    calendar_revision bigint NOT NULL DEFAULT 1,
    excluded_ingredient_ids uuid[] NOT NULL DEFAULT '{}',
    CHECK (cardinality(excluded_ingredient_ids) <= 256 AND array_position(excluded_ingredient_ids, NULL) IS NULL)
);
INSERT INTO planning_constraints(user_id) SELECT user_id FROM profiles;

-- Goal acceptance and ordinary profile writes use different paths but both update the profile version.
CREATE FUNCTION user_advance_planning_revision() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER AS $$
BEGIN
    IF TG_TABLE_NAME='profiles' THEN
        IF TG_OP='INSERT' THEN
            INSERT INTO planning_constraints(user_id) VALUES (NEW.user_id);
        ELSIF (NEW.profile_version, NEW.goal_revision, NEW.timezone)
            IS DISTINCT FROM (OLD.profile_version, OLD.goal_revision, OLD.timezone) THEN
            UPDATE planning_constraints SET planning_revision=planning_revision+1,
                calendar_revision=calendar_revision+(NEW.timezone<>OLD.timezone)::int WHERE user_id=NEW.user_id;
        END IF;
    ELSIF NEW.decision='APPLIED' THEN
        UPDATE planning_constraints SET planning_revision=planning_revision+1, override_revision=NEW.revision
            WHERE user_id=NEW.user_id;
    END IF;
    RETURN NEW;
END $$;
DO $$ BEGIN
    EXECUTE format('ALTER FUNCTION user_advance_planning_revision() SET search_path=pg_catalog,%I,pg_temp', current_schema());
END $$;
REVOKE ALL ON FUNCTION user_advance_planning_revision() FROM PUBLIC;
CREATE TRIGGER planning_profile AFTER INSERT OR UPDATE OF profile_version,goal_revision,timezone ON profiles
    FOR EACH ROW EXECUTE FUNCTION user_advance_planning_revision();
CREATE TRIGGER planning_override AFTER UPDATE OF decision ON override_changes
    FOR EACH ROW EXECUTE FUNCTION user_advance_planning_revision();

-- Only the complete exclusion set is writable by the HTTP role. Never allow a
-- list change without advancing the same revision seen by Recipe and Meal Planner.
CREATE FUNCTION user_advance_exclusion_revision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.excluded_ingredient_ids IS DISTINCT FROM ARRAY(
        SELECT DISTINCT id FROM unnest(NEW.excluded_ingredient_ids) AS ids(id) ORDER BY id
    ) THEN
        RAISE EXCEPTION 'Expected sorted distinct ingredient IDs' USING ERRCODE='23514';
    END IF;
    NEW.planning_revision := OLD.planning_revision + 1;
    RETURN NEW;
END $$;
CREATE TRIGGER bump_exclusions BEFORE UPDATE OF excluded_ingredient_ids ON planning_constraints
    FOR EACH ROW EXECUTE FUNCTION user_advance_exclusion_revision();

ALTER FUNCTION user_apply_runtime_grants() RENAME TO user_apply_override_grants;
CREATE FUNCTION user_apply_runtime_grants() RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    PERFORM user_apply_override_grants();
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='user_app') THEN RETURN; END IF;
    GRANT SELECT,UPDATE(excluded_ingredient_ids) ON planning_constraints TO user_app;
END $$;
REVOKE ALL ON FUNCTION user_apply_runtime_grants() FROM PUBLIC;
SELECT user_apply_runtime_grants();
