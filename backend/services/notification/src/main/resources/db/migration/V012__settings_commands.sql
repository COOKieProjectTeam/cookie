ALTER TABLE settings ADD COLUMN version bigint NOT NULL DEFAULT 1 CHECK (version > 0);

-- Automatic rollback can restore the old binary on this schema. Its PATCH
-- always assigns locale_overridden (even for an unrelated field), while
-- profile events only assign locale. Never allow the old blind merge.
CREATE FUNCTION notification_require_settings_version() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.version <> OLD.version + 1 THEN
        RAISE EXCEPTION 'A versioned settings command is required';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER settings_command_guard BEFORE UPDATE OF locale_overridden ON settings
    FOR EACH ROW EXECUTE FUNCTION notification_require_settings_version();

-- Keep the default locale versioned even when a previous consumer is restored.
-- A PATCH already advances version, including for an explicit same-value choice.
CREATE FUNCTION notification_version_default_locale() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    NEW.version := OLD.version + 1;
    RETURN NEW;
END;
$$;
CREATE TRIGGER settings_profile_locale BEFORE UPDATE OF locale ON settings
    FOR EACH ROW WHEN (OLD.locale <> NEW.locale AND OLD.version = NEW.version)
    EXECUTE FUNCTION notification_version_default_locale();

CREATE TABLE settings_commands (
    user_id uuid NOT NULL REFERENCES settings(user_id) ON DELETE CASCADE,
    command_id uuid NOT NULL,
    expected_version bigint NOT NULL CHECK (expected_version > 0),
    patch_hash bytea NOT NULL CHECK (octet_length(patch_hash) = 32),
    PRIMARY KEY (user_id, command_id)
);

-- Provisioning reruns the same invoker-only hook. V008 resets all grants first.
ALTER FUNCTION notification_apply_runtime_grants() RENAME TO notification_apply_v008_grants;
CREATE FUNCTION notification_apply_runtime_grants() RETURNS void
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM notification_apply_v008_grants();
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='notification_app') THEN
        GRANT SELECT, INSERT ON settings_commands TO notification_app;
    END IF;
END;
$$;
REVOKE ALL ON FUNCTION notification_apply_runtime_grants() FROM PUBLIC;
SELECT notification_apply_runtime_grants();
