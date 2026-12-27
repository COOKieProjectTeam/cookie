-- Only the dedicated deployment database uses separate runtime and Flyway roles.
-- Roles are cluster-wide, so their mere existence does not identify this database.
DO $$
BEGIN
    IF current_database() <> 'identity' OR current_schema() <> 'public'
        OR current_user <> 'identity_migrator' THEN
        RETURN;
    END IF;

    -- The bootstrap script is not run again on an existing volume.
    REVOKE ALL ON DATABASE identity FROM PUBLIC;
    REVOKE ALL ON SCHEMA public FROM PUBLIC;
    GRANT CONNECT ON DATABASE identity TO identity_app;
    GRANT USAGE ON SCHEMA public TO identity_app;
    ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON TABLES FROM identity_app;
    ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON SEQUENCES FROM identity_app;
    REVOKE ALL ON ALL TABLES IN SCHEMA public FROM identity_app;
    REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM identity_app;

    -- No runtime access to Flyway history. Only maintenance roots need DELETE;
    -- their children are removed by the existing cascading foreign keys.
    GRANT SELECT, INSERT, UPDATE (status) ON accounts TO identity_app;
    GRANT SELECT, INSERT, UPDATE (failed_login_count, locked_until, updated_at)
        ON email_credentials TO identity_app;
    GRANT SELECT, INSERT, DELETE,
        UPDATE (locale, pending_password_hash, abandoned_at, completed_at, activated_account_id)
        ON registration_attempts TO identity_app;
    GRANT SELECT, INSERT, UPDATE (redeemed_at)
        ON registration_verification_tokens TO identity_app;
    GRANT SELECT, INSERT, DELETE,
        UPDATE (status, last_activity_at, revoked_at, revoke_reason, reuse_detected_at)
        ON refresh_families TO identity_app;
    GRANT SELECT, INSERT,
        UPDATE (redeemed_at, replaced_by_credential_id, rotation_idempotency_key, retry_until)
        ON refresh_credentials TO identity_app;
    GRANT SELECT, INSERT, DELETE, UPDATE (window_started_at, attempt_count, expires_at)
        ON rate_limit_buckets TO identity_app;

    -- The receipt is immutable; only replay bookkeeping changes after acceptance.
    GRANT SELECT, INSERT (id, account_id, idempotency_key, status, requested_at),
        UPDATE (replay_event_id, last_reconciled_at)
        ON account_deletion_requests TO identity_app;
    GRANT SELECT, DELETE,
        INSERT (event_id, event_type, event_version, aggregate_type, aggregate_id, payload,
                occurred_at, available_at, correlation_id, causation_id, trace_id, replay_queued_at),
        UPDATE (available_at, claim_id, claimed_until, published_at, attempt_count, last_error,
                correlation_id, causation_id, trace_id, replay_queued_at)
        ON outbox_events TO identity_app;
END;
$$;
