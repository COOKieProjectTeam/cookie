-- A single PostgreSQL row is the authority for all HTTP replicas. Only the
-- deployment owner may update it. A missing row is a configuration error.
CREATE TABLE identity_runtime_config (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    russian_domains_only boolean NOT NULL DEFAULT false
);
INSERT INTO identity_runtime_config DEFAULT VALUES;

-- The client holds the random capability before sending an irreversible request.
-- Legacy clients can still submit without it. It is never part of an event.
ALTER TABLE account_deletion_requests
    ADD COLUMN status_secret_hash varchar(64)
        CHECK (status_secret_hash ~ '^[0-9a-f]{64}$');
CREATE UNIQUE INDEX uq_deletion_status_secret ON account_deletion_requests(status_secret_hash)
    WHERE status_secret_hash IS NOT NULL;

DO $$
BEGIN
    IF current_database() = 'identity' AND current_schema() = 'public'
        AND current_user = 'identity_migrator' THEN
        GRANT SELECT ON identity_runtime_config TO identity_app;
        GRANT INSERT (status_secret_hash) ON account_deletion_requests TO identity_app;
    END IF;
END;
$$;
