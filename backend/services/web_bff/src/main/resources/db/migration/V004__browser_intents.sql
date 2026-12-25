-- Short-lived, one-use admission for a browser login. These digests cannot authenticate.
CREATE TABLE web_bff.login_intents (
    nonce_hash text PRIMARY KEY CHECK (length(nonce_hash) = 43),
    expires_at timestamptz NOT NULL,
    claimed_at timestamptz,
    session_hash text CHECK (length(session_hash) = 43),
    CHECK (session_hash IS NULL OR claimed_at IS NOT NULL)
);
CREATE INDEX login_intents_expiry ON web_bff.login_intents (expires_at);
GRANT SELECT, INSERT, UPDATE, DELETE ON web_bff.login_intents TO web_bff_app;
