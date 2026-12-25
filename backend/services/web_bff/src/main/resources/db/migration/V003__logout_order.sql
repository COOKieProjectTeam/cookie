-- A failed attempt rejoins the queue at its next due time. For an abandoned claim use
-- the lease deadline. The session constraints prohibit simultaneous retry and lease.
CREATE INDEX sessions_logout_due
    ON web_bff.sessions ((COALESCE(retry_at, lease_until, revoked_at)), session_hash)
    WHERE revoked_at IS NOT NULL;
DROP INDEX web_bff.sessions_logout;
