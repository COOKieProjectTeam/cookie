-- Synthetic logins have no upstream identity. They cannot be used in a real realm.
ALTER TABLE web_bff.sessions
    ADD COLUMN created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    ADD COLUMN account_id uuid,
    ADD COLUMN sid uuid,
    ADD COLUMN email_generation bigint NOT NULL DEFAULT 0,
    ADD CONSTRAINT coherent_principal CHECK ((account_id IS NULL) = (sid IS NULL));
CREATE INDEX sessions_principal ON web_bff.sessions(account_id, sid);

CREATE TABLE web_bff.email_changes (
    session_hash text NOT NULL REFERENCES web_bff.sessions(session_hash) ON DELETE CASCADE,
    challenge_id uuid NOT NULL,
    expires_at timestamptz NOT NULL,
    PRIMARY KEY (session_hash, challenge_id)
);
CREATE INDEX email_changes_expiry ON web_bff.email_changes (expires_at);

-- A receipt has no authority over a session. Erasure detaches the account and
-- retry key, retaining only an independent, encrypted status capability.
CREATE TABLE web_bff.deletion_receipts (
    receipt_id uuid PRIMARY KEY,
    account_id uuid,
    browser_hash text NOT NULL CHECK (length(browser_hash) = 43),
    secret_cipher bytea NOT NULL,
    retry_key_cipher bytea,
    retry_at timestamptz,
    lease_until timestamptz,
    claim_id uuid,
    uncertain boolean NOT NULL DEFAULT false,
    accepted boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    expires_at timestamptz,
    UNIQUE (account_id, browser_hash)
);
CREATE INDEX deletion_browser ON web_bff.deletion_receipts(browser_hash, created_at);
CREATE INDEX deletion_expiry ON web_bff.deletion_receipts(expires_at);

CREATE TABLE web_bff.activations (
    nonce_hash text PRIMARY KEY CHECK (length(nonce_hash) = 43),
    activation_cipher bytea NOT NULL,
    expires_at timestamptz NOT NULL
);
CREATE INDEX activation_expiry ON web_bff.activations(expires_at);
GRANT SELECT, INSERT, UPDATE, DELETE ON web_bff.email_changes, web_bff.deletion_receipts, web_bff.activations TO web_bff_app;
