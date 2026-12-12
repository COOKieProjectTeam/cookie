-- Retained outbox and archived overrides must be erasable by account.
CREATE INDEX user_outbox_account ON outbox_events(user_id);
CREATE INDEX user_archived_override_account ON legacy_custom_overrides(user_id);

ALTER FUNCTION user_apply_runtime_grants() RENAME TO user_apply_progress_grants;
CREATE FUNCTION user_apply_runtime_grants() RETURNS void LANGUAGE plpgsql AS $$
DECLARE s text := current_schema();
BEGIN
    PERFORM user_apply_progress_grants();
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='user_app') THEN RETURN; END IF;
    -- The migration owner owns the dedicated User database. Schema-only REVOKE
    -- cannot cancel a global default from older provisioning.
    ALTER DEFAULT PRIVILEGES REVOKE ALL ON TABLES FROM user_app;
    ALTER DEFAULT PRIVILEGES REVOKE ALL ON SEQUENCES FROM user_app;
    EXECUTE format('ALTER DEFAULT PRIVILEGES IN SCHEMA %I REVOKE ALL ON TABLES FROM user_app', s);
    EXECUTE format('ALTER DEFAULT PRIVILEGES IN SCHEMA %I REVOKE ALL ON SEQUENCES FROM user_app', s);
    EXECUTE format('REVOKE ALL ON ALL SEQUENCES IN SCHEMA %I FROM user_app', s);
    REVOKE UPDATE ON allergies, diet_preferences, daily_goal_overrides FROM user_app;
    GRANT UPDATE(calorie_target,protein_g,fat_g,carbs_g,fiber_g,unlimited_calories,type,updated_at)
        ON daily_goal_overrides TO user_app;
END $$;
REVOKE ALL ON FUNCTION user_apply_runtime_grants() FROM PUBLIC;
SELECT user_apply_runtime_grants();
