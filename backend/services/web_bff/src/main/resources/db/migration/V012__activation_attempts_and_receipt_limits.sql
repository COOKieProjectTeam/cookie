-- One unresolved attempt is enough to allow a separate authenticated login.
-- A later rejection must not erase the outcome of an earlier interrupted call.
ALTER TABLE web_bff.activations RENAME COLUMN confirm_uncertain TO unresolved_confirmations;
ALTER TABLE web_bff.activations ALTER COLUMN unresolved_confirmations DROP DEFAULT;
ALTER TABLE web_bff.activations ALTER COLUMN unresolved_confirmations TYPE integer
    USING unresolved_confirmations::integer;
ALTER TABLE web_bff.activations ALTER COLUMN unresolved_confirmations SET DEFAULT 0,
    ADD CONSTRAINT nonnegative_confirmations CHECK (unresolved_confirmations >= 0);

-- Short-lived, keyed digest of the forwarded client address. No account or receipt identifier.
CREATE TABLE web_bff.receipt_limits (
    scope_hash text PRIMARY KEY CHECK (length(scope_hash) = 43),
    expires_at timestamptz NOT NULL
);
CREATE INDEX receipt_limits_expiry ON web_bff.receipt_limits(expires_at);
DO $$
BEGIN
    IF EXISTS (SELECT FROM web_bff.store_binding WHERE realm = 'site') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON web_bff.receipt_limits TO web_bff_app;
    END IF;
END;
$$;
