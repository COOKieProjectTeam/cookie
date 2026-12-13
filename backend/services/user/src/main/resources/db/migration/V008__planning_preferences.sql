CREATE TABLE planning_preferences (
    user_id uuid PRIMARY KEY REFERENCES profiles ON DELETE CASCADE,
    planning_revision bigint NOT NULL DEFAULT 1 CHECK (planning_revision > 0),
    override_revision bigint NOT NULL DEFAULT 0,
    calendar_revision bigint NOT NULL DEFAULT 1,
    meal_template text[] NOT NULL DEFAULT '{BREAKFAST,LUNCH,DINNER,SNACK}',
    weekday_active_minutes integer CHECK (weekday_active_minutes>0),
    weekend_active_minutes integer CHECK (weekend_active_minutes>0),
    preferred_difficulty text CHECK (preferred_difficulty IN ('EASY','MEDIUM','HARD')),
    batch_cooking_preference text NOT NULL DEFAULT 'SOMETIMES'
        CHECK (batch_cooking_preference IN ('FRESH','SOMETIMES','BATCH')),
    CHECK (array_ndims(meal_template)=1 AND cardinality(meal_template) BETWEEN 2 AND 4 AND
        meal_template <@ ARRAY['BREAKFAST','LUNCH','DINNER','SNACK'] AND
        cardinality(meal_template) = ('BREAKFAST'=ANY(meal_template))::int + ('LUNCH'=ANY(meal_template))::int
            + ('DINNER'=ANY(meal_template))::int + ('SNACK'=ANY(meal_template))::int)
);
CREATE TABLE excluded_ingredients (
    user_id uuid NOT NULL REFERENCES planning_preferences ON DELETE CASCADE,
    ingredient_id uuid NOT NULL,
    PRIMARY KEY (user_id,ingredient_id)
);
INSERT INTO planning_preferences(user_id) SELECT user_id FROM profiles;

-- Goal acceptance and ordinary profile writes use different paths but both update the profile version.
CREATE FUNCTION user_advance_planning_revision() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER AS $$
BEGIN
    IF TG_TABLE_NAME='profiles' THEN
        IF TG_OP='INSERT' THEN
            INSERT INTO planning_preferences(user_id) VALUES (NEW.user_id);
        ELSIF (NEW.profile_version, NEW.goal_revision, NEW.timezone)
            IS DISTINCT FROM (OLD.profile_version, OLD.goal_revision, OLD.timezone) THEN
            UPDATE planning_preferences SET planning_revision=planning_revision+1,
                calendar_revision=calendar_revision+(NEW.timezone<>OLD.timezone)::int WHERE user_id=NEW.user_id;
        END IF;
    ELSIF NEW.decision='APPLIED' THEN
        UPDATE planning_preferences SET planning_revision=planning_revision+1, override_revision=NEW.revision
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

CREATE FUNCTION planning_preference_changed() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.planning_revision := OLD.planning_revision + 1;
    RETURN NEW;
END $$;
CREATE TRIGGER bump_preferences BEFORE UPDATE OF meal_template,weekday_active_minutes,weekend_active_minutes,
    preferred_difficulty,batch_cooking_preference ON planning_preferences
    FOR EACH ROW EXECUTE FUNCTION planning_preference_changed();

ALTER FUNCTION user_apply_runtime_grants() RENAME TO user_apply_override_grants;
CREATE FUNCTION user_apply_runtime_grants() RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    PERFORM user_apply_override_grants();
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='user_app') THEN RETURN; END IF;
    GRANT SELECT,UPDATE(meal_template,weekday_active_minutes,weekend_active_minutes,
        preferred_difficulty,batch_cooking_preference) ON planning_preferences TO user_app;
    GRANT SELECT,INSERT,DELETE ON excluded_ingredients TO user_app;
END $$;
REVOKE ALL ON FUNCTION user_apply_runtime_grants() FROM PUBLIC;
SELECT user_apply_runtime_grants();
