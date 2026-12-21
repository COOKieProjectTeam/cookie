-- Only the 20-byte TOTP seed requires decryption. Keep the 12-byte nonce and
-- 16-byte GCM tag with the ciphertext. No plaintext secrets or recovery codes.
CREATE TABLE account_second_factors (
    account_id uuid PRIMARY KEY REFERENCES accounts(id) ON DELETE CASCADE,
    encrypted_seed bytea NOT NULL CHECK (octet_length(encrypted_seed) = 48),
    setup_session_id uuid,
    expires_at timestamptz,
    last_accepted_step bigint,
    CONSTRAINT ck_account_factor_state CHECK (
        (setup_session_id IS NOT NULL AND expires_at IS NOT NULL AND last_accepted_step IS NULL)
        OR (setup_session_id IS NULL AND expires_at IS NULL
            AND last_accepted_step IS NOT NULL AND last_accepted_step >= 0)
    )
);
CREATE INDEX idx_account_factor_pending_expiry
    ON account_second_factors(expires_at) WHERE expires_at IS NOT NULL;

CREATE TABLE account_recovery_codes (
    account_id uuid NOT NULL REFERENCES account_second_factors(account_id) ON DELETE CASCADE,
    verifier bytea NOT NULL CHECK (octet_length(verifier) = 32),
    PRIMARY KEY (account_id, verifier)
);

-- Older replicas do not understand second factors. They may keep serving
-- unenrolled accounts during rollout, but cannot open a family or start
-- deletion for an enrolled account. Successful verification marks only the
-- current transaction. This is a version guard, not a boundary against SQL
-- issued by a compromised runtime role.
CREATE FUNCTION require_verified_factor() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    owner_id uuid;
BEGIN
    IF TG_OP = 'INSERT' THEN
        owner_id := NEW.account_id;
        -- Serialize even a legacy INSERT that did not lock the account first
        -- with a concurrent enrollment holding FOR UPDATE.
        PERFORM 1 FROM accounts WHERE id = owner_id FOR KEY SHARE;
    ELSE
        owner_id := NEW.id;
    END IF;
    IF current_setting('cookie.factor_verified', true) IS DISTINCT FROM owner_id::text
       AND EXISTS (SELECT 1 FROM account_second_factors
                   WHERE account_id = owner_id AND last_accepted_step IS NOT NULL) THEN
        RAISE EXCEPTION 'A second factor must be verified before this operation' USING ERRCODE = '42501';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_guard_new_family_factor
    BEFORE INSERT ON refresh_families FOR EACH ROW EXECUTE FUNCTION require_verified_factor();
CREATE TRIGGER trg_guard_deletion_request_factor
    BEFORE INSERT ON account_deletion_requests FOR EACH ROW EXECUTE FUNCTION require_verified_factor();
CREATE TRIGGER trg_guard_deleting_account_factor
    BEFORE UPDATE OF status ON accounts FOR EACH ROW
    WHEN (NEW.status = 'DELETION_PENDING' AND OLD.status IS DISTINCT FROM NEW.status)
    EXECUTE FUNCTION require_verified_factor();

-- Deletion is irreversible. Purge both setup and active factors within the
-- transaction which accepts it, including on an upgrade from a previous writer.
CREATE FUNCTION purge_deleting_account_factor() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    DELETE FROM account_second_factors WHERE account_id = NEW.id;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_purge_deleting_account_factor
    AFTER UPDATE OF status ON accounts FOR EACH ROW
    WHEN (NEW.status = 'DELETION_PENDING' AND OLD.status IS DISTINCT FROM NEW.status)
    EXECUTE FUNCTION purge_deleting_account_factor();

REVOKE ALL ON FUNCTION require_verified_factor() FROM PUBLIC;
REVOKE ALL ON FUNCTION purge_deleting_account_factor() FROM PUBLIC;

DO $$
BEGIN
    IF current_database() = 'identity' AND current_schema() = 'public'
        AND current_user = 'identity_migrator' THEN
        GRANT SELECT, INSERT, DELETE, UPDATE (setup_session_id, expires_at, last_accepted_step)
            ON account_second_factors TO identity_app;
        GRANT SELECT, INSERT, DELETE ON account_recovery_codes TO identity_app;
    END IF;
END;
$$;
