-- SQL CHECK accepts UNKNOWN. Close the nullable reason gap on new writes
-- without rewriting previously applied migrations or scanning old families.
ALTER TABLE refresh_families
    ADD CONSTRAINT ck_refresh_family_revoked_reason
    CHECK (status <> 'REVOKED' OR revoke_reason IS NOT NULL) NOT VALID;

-- Confirmation scrubs all losing attempts for one canonical email.
CREATE INDEX idx_registration_attempts_pending_email
    ON registration_attempts (email)
    WHERE completed_at IS NULL AND abandoned_at IS NULL;

-- Serve the publisher's oldest-first LIMIT directly, including queued replays.
-- Retain the available_at index for workloads dominated by deferred retries.
CREATE INDEX idx_outbox_pending_queue_order
    ON outbox_events (COALESCE(replay_queued_at, occurred_at), event_id)
    WHERE published_at IS NULL;
