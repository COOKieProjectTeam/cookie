CREATE SCHEMA web_bff;
REVOKE ALL ON SCHEMA web_bff FROM PUBLIC;

CREATE TABLE web_bff.sessions (
    session_hash text PRIMARY KEY CHECK (length(session_hash) = 43),
    access_cipher bytea,
    refresh_cipher bytea NOT NULL,
    access_until timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    pending_cipher bytea,
    retry_at timestamptz,
    revoked_at timestamptz,
    claim_id uuid,
    lease_until timestamptz,
    CHECK ((claim_id IS NULL) = (lease_until IS NULL)),
    CHECK ((revoked_at IS NULL) = (access_cipher IS NOT NULL)),
    CHECK (revoked_at IS NULL OR pending_cipher IS NULL),
    CHECK (claim_id IS NULL OR pending_cipher IS NOT NULL OR revoked_at IS NOT NULL),
    CHECK (retry_at IS NULL OR claim_id IS NULL)
);

CREATE INDEX sessions_expiry ON web_bff.sessions (expires_at);
CREATE INDEX sessions_logout ON web_bff.sessions (revoked_at) WHERE revoked_at IS NOT NULL;
GRANT USAGE ON SCHEMA web_bff TO web_bff_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON web_bff.sessions TO web_bff_app;
