-- A snapshot used by pending reset/change codes must survive ordinary logins
-- and become invalid even when the owner changes away and back to the same email.
ALTER TABLE email_credentials
    ADD COLUMN credential_version bigint NOT NULL DEFAULT 1 CHECK (credential_version > 0);

CREATE FUNCTION identity_credential_version() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF NEW.email IS DISTINCT FROM OLD.email OR NEW.password_hash IS DISTINCT FROM OLD.password_hash THEN
        NEW.credential_version := OLD.credential_version + 1;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER advance_identity_credential_version
BEFORE UPDATE OF email, password_hash ON email_credentials
FOR EACH ROW EXECUTE FUNCTION identity_credential_version();

-- V008 intentionally denies arbitrary writes to the login identifier and hash.
-- Restrict replacement to one field of a locked, active and version-matched owner.
CREATE FUNCTION identity_replace_credential(
    p_id uuid, p_expected_version bigint, p_new_hash text, p_new_email text
) RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp
AS $$
BEGIN
    IF num_nonnulls(p_new_hash, p_new_email) <> 1
        OR (p_new_hash IS NOT NULL AND p_new_hash NOT LIKE '$argon2id$%') THEN
        RETURN false;
    END IF;
    PERFORM 1 FROM accounts WHERE id = p_id AND status = 'ACTIVE' FOR UPDATE;
    IF NOT FOUND THEN RETURN false; END IF;
    UPDATE email_credentials
    SET email = COALESCE(p_new_email, email),
        password_hash = COALESCE(p_new_hash, password_hash),
        failed_login_count = 0, locked_until = NULL,
        updated_at = GREATEST(updated_at, clock_timestamp())
    WHERE account_id = p_id AND credential_version = p_expected_version;
    RETURN FOUND;
END;
$$;

REVOKE ALL ON FUNCTION identity_replace_credential(uuid, bigint, text, text) FROM PUBLIC;

CREATE TABLE identity_email_challenges (
    id uuid PRIMARY KEY,
    purpose varchar(12) NOT NULL CHECK (purpose IN ('SIGNUP', 'RESET', 'CHANGE')),
    email varchar(254) NOT NULL CHECK (char_length(email) >= 3 AND email = lower(email)),
    locale varchar(255),
    account_id uuid REFERENCES accounts(id) ON DELETE CASCADE,
    credential_version bigint,
    code_verifier char(32) NOT NULL CHECK (code_verifier ~ '^[0-9a-f]{32}$'),
    issued_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL CHECK (expires_at = issued_at + interval '15 minutes'),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 5),
    CHECK (
        (purpose = 'SIGNUP' AND account_id IS NULL AND credential_version IS NULL)
        OR (purpose <> 'SIGNUP' AND account_id IS NOT NULL
            AND credential_version IS NOT NULL AND credential_version > 0)
    )
);
CREATE INDEX idx_identity_email_challenge_expiry ON identity_email_challenges (expires_at, id);
CREATE INDEX idx_identity_email_challenge_email ON identity_email_challenges (email);
CREATE INDEX idx_identity_email_challenge_owner ON identity_email_challenges (account_id) WHERE account_id IS NOT NULL;

DO $$
BEGIN
    IF current_database() = 'identity' AND current_schema() = 'public'
        AND current_user = 'identity_migrator' THEN
        GRANT EXECUTE ON FUNCTION identity_replace_credential(uuid, bigint, text, text) TO identity_app;
        GRANT SELECT, INSERT, DELETE, UPDATE (attempts) ON identity_email_challenges TO identity_app;
    END IF;
END;
$$;

-- Local deletion bookkeeping. The broker never receives the association.
CREATE TABLE identity_email_dispatches (
    event_id uuid PRIMARY KEY REFERENCES outbox_events(event_id) ON DELETE CASCADE,
    account_id uuid NOT NULL REFERENCES accounts(id) ON DELETE CASCADE
);
CREATE INDEX idx_identity_email_dispatch_owner ON identity_email_dispatches (account_id);

-- A legacy registration, a new signup or an email change can win the address.
-- Invalidate every signup code for it and attach its mail history to the winner.
CREATE FUNCTION identity_complete_signup_mail() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    WITH claimed AS (
        DELETE FROM identity_email_challenges WHERE purpose = 'SIGNUP' AND email = NEW.email
        RETURNING id
    )
    INSERT INTO identity_email_dispatches(event_id, account_id)
    SELECT o.event_id, NEW.account_id
      FROM claimed c JOIN outbox_events o ON o.event_id = c.id;
    DELETE FROM identity_email_challenges WHERE purpose = 'CHANGE' AND email = NEW.email;
    RETURN NEW;
END;
$$;

CREATE TRIGGER claim_signup_mail
AFTER INSERT OR UPDATE OF email ON email_credentials
FOR EACH ROW EXECUTE FUNCTION identity_complete_signup_mail();

DO $$
BEGIN
    IF current_database() = 'identity' AND current_schema() = 'public'
        AND current_user = 'identity_migrator' THEN
        GRANT SELECT, INSERT ON identity_email_dispatches TO identity_app;
    END IF;
END;
$$;

-- Enrolling a new authenticator invalidates changes authorized before enrollment.
-- A pending reset checks the current factor during completion instead.
CREATE FUNCTION invalidate_pre_enrollment_email_changes() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    DELETE FROM identity_email_challenges WHERE account_id = NEW.account_id AND purpose = 'CHANGE';
    RETURN NEW;
END;
$$;

CREATE TRIGGER invalidate_email_changes_on_enrollment
AFTER UPDATE OF setup_session_id ON account_second_factors
FOR EACH ROW WHEN (OLD.setup_session_id IS NOT NULL AND NEW.setup_session_id IS NULL)
EXECUTE FUNCTION invalidate_pre_enrollment_email_changes();

REVOKE ALL ON FUNCTION identity_credential_version() FROM PUBLIC;
REVOKE ALL ON FUNCTION identity_complete_signup_mail() FROM PUBLIC;
REVOKE ALL ON FUNCTION invalidate_pre_enrollment_email_changes() FROM PUBLIC;
