-- A closed namespace. Consumer deletion, credential recovery and email changes have
-- no authority over these rows. The two-slot key bounds concurrent provisioning.
CREATE TABLE admin_owners (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    slot integer NOT NULL UNIQUE CHECK (slot IN (1, 2)),
    login text NOT NULL UNIQUE CHECK (login COLLATE "C" ~ '^[a-z][a-z0-9._-]{2,63}$'),
    enabled boolean NOT NULL,
    invitation_hash bytea UNIQUE CHECK (octet_length(invitation_hash) = 32),
    activation_id uuid UNIQUE,
    deadline timestamptz,
    password_hash text,
    encrypted_seed bytea CHECK (octet_length(encrypted_seed) = 48),
    last_step bigint CHECK (last_step >= 0),
    CONSTRAINT admin_owner_state CHECK (
        (NOT enabled AND invitation_hash IS NULL AND activation_id IS NULL AND deadline IS NULL
            AND password_hash IS NULL AND encrypted_seed IS NULL AND last_step IS NULL)
        OR (enabled AND invitation_hash IS NOT NULL AND deadline IS NOT NULL AND activation_id IS NULL
            AND password_hash IS NULL AND encrypted_seed IS NULL AND last_step IS NULL)
        OR (enabled AND invitation_hash IS NULL AND password_hash IS NOT NULL AND encrypted_seed IS NOT NULL
            AND ((activation_id IS NOT NULL AND deadline IS NOT NULL AND last_step IS NULL)
              OR (activation_id IS NULL AND deadline IS NULL AND last_step IS NOT NULL)))
    )
);

CREATE TABLE admin_owner_sessions (
    token_hash bytea PRIMARY KEY CHECK (octet_length(token_hash) = 32),
    owner_id uuid NOT NULL REFERENCES admin_owners(id),
    expires_at timestamptz NOT NULL
);
CREATE INDEX admin_owner_sessions_by_owner ON admin_owner_sessions(owner_id, expires_at);

CREATE TABLE admin_owner_audit (
    event_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    occurred_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    owner_id uuid NOT NULL REFERENCES admin_owners(id),
    action text NOT NULL CHECK (action IN (
        'create', 'recover', 'disable', 'start', 'confirm', 'login', 'logout',
        'login_denied', 'confirm_denied'
    ))
);
CREATE INDEX admin_owner_audit_history ON admin_owner_audit(owner_id, occurred_at);

-- No SECURITY DEFINER and no grant to the HTTP role. Operator inputs never
-- include a raw secret, password or factor. Reissuing rotates every credential.
CREATE FUNCTION provision_owner(command text, requested_slot integer, requested_login text, verifier bytea)
RETURNS uuid LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    subject uuid;
BEGIN
    IF command IS NULL OR command NOT IN ('create', 'recover', 'disable') OR
        requested_login IS NULL OR requested_slot IS NULL OR
        (command = 'disable') <> (verifier IS NULL) THEN
        RAISE EXCEPTION 'Invalid owner command';
    END IF;
    IF command = 'create' THEN
        INSERT INTO admin_owners(slot, login, enabled)
        VALUES (requested_slot, requested_login, false) RETURNING id INTO subject;
    ELSE
        SELECT id INTO STRICT subject FROM admin_owners
        WHERE slot = requested_slot AND login = requested_login FOR UPDATE;
    END IF;
    DELETE FROM admin_owner_sessions WHERE owner_id = subject;
    UPDATE admin_owners SET enabled = command <> 'disable', invitation_hash = verifier,
        deadline = CASE WHEN verifier IS NOT NULL THEN clock_timestamp() + interval '30 minutes' END,
        activation_id = NULL, password_hash = NULL, encrypted_seed = NULL, last_step = NULL
    WHERE id = subject;
    INSERT INTO admin_owner_audit(owner_id, action) VALUES (subject, command);
    RETURN subject;
END;
$$;
REVOKE ALL ON FUNCTION provision_owner(text, integer, text, bytea) FROM PUBLIC;

DO $$
BEGIN
    IF current_database() = 'identity' AND current_schema() = 'public'
        AND current_user = 'identity_migrator' THEN
        GRANT SELECT, UPDATE (invitation_hash, activation_id, deadline, password_hash, encrypted_seed, last_step)
            ON admin_owners TO identity_app;
        GRANT SELECT, INSERT, DELETE ON admin_owner_sessions TO identity_app;
        GRANT INSERT (owner_id, action) ON admin_owner_audit TO identity_app;
    END IF;
END;
$$;
