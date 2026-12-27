-- Do not retain an account ID or foreign key after the workflow has completed.
CREATE TABLE account_deletion_receipts (
    id uuid PRIMARY KEY,
    status_secret_hash varchar(64) UNIQUE CHECK (status_secret_hash ~ '^[0-9a-f]{64}$'),
    requested_at timestamptz NOT NULL,
    completed_at timestamptz NOT NULL CHECK (completed_at >= requested_at)
);
CREATE INDEX idx_deletion_receipts_retention ON account_deletion_receipts(completed_at, id);

-- The capability must identify at most one row across both tables. In particular,
-- an INSERT blocked on a concurrent finalization must see the new receipt.
CREATE FUNCTION check_deletion_status_secret() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF NEW.status_secret_hash IS NULL THEN RETURN NEW; END IF;
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'deletion status requires read committed';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('identity:deletion-status:' || NEW.status_secret_hash, 0));
    IF TG_TABLE_NAME = 'account_deletion_requests' THEN
        PERFORM 1 FROM account_deletion_receipts WHERE status_secret_hash = NEW.status_secret_hash;
    ELSE
        PERFORM 1 FROM account_deletion_requests WHERE status_secret_hash = NEW.status_secret_hash;
    END IF;
    IF FOUND THEN
        RAISE unique_violation USING MESSAGE = 'deletion status capability already in use';
    END IF;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION check_deletion_status_secret() FROM PUBLIC;
CREATE TRIGGER check_pending_status_secret BEFORE INSERT OR UPDATE OF status_secret_hash
    ON account_deletion_requests FOR EACH ROW EXECUTE FUNCTION check_deletion_status_secret();
CREATE TRIGGER check_completed_status_secret BEFORE INSERT OR UPDATE OF status_secret_hash
    ON account_deletion_receipts FOR EACH ROW EXECUTE FUNCTION check_deletion_status_secret();

CREATE FUNCTION prune_identity_deletion_receipts() RETURNS integer
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
    WITH expired AS (
        SELECT id FROM account_deletion_receipts
        WHERE completed_at <= statement_timestamp() - interval '30 days'
        ORDER BY completed_at, id LIMIT 500 FOR UPDATE SKIP LOCKED
    ), removed AS (
        DELETE FROM account_deletion_receipts r USING expired e WHERE r.id = e.id RETURNING r.id
    )
    SELECT count(*)::integer FROM removed
$$;
REVOKE ALL ON FUNCTION prune_identity_deletion_receipts() FROM PUBLIC;

-- Only the isolated signature verifier can be granted EXECUTE, after cutover.
-- Re-check the protocol and clock against Identity before any change.
CREATE FUNCTION finalize_identity_erasure(
    p_account uuid, p_request uuid, p_owners text[], p_oldest bigint, p_newest bigint
) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
DECLARE
    address text;
    pending account_deletion_requests%ROWTYPE;
    busy boolean;
BEGIN
    IF session_user <> 'identity_erasure_operator' OR current_database() <> 'identity'
        OR current_setting('transaction_isolation') <> 'read committed'
        OR p_owners IS DISTINCT FROM ARRAY['food_catalog','health','media','notification',
                                          'nutrition','progress','recipe','user']
        OR p_oldest IS NULL OR p_newest IS NULL OR p_oldest > p_newest
        OR to_timestamp(p_newest) > statement_timestamp() THEN
        RAISE EXCEPTION 'invalid erasure authorization';
    END IF;

    SELECT email INTO STRICT address FROM email_credentials WHERE account_id = p_account;
    PERFORM pg_advisory_xact_lock(hashtextextended('identity:registration:' || address, 0));
    PERFORM 1 FROM accounts a JOIN email_credentials c ON c.account_id = a.id
        WHERE a.id = p_account AND a.status = 'DELETION_PENDING' AND c.email = address
        FOR UPDATE OF a, c;
    IF NOT FOUND THEN RAISE EXCEPTION 'account is not pending deletion'; END IF;

    -- Reconciliation locks this row before queueing a replay. Retire both together.
    SELECT * INTO STRICT pending FROM account_deletion_requests
        WHERE id = p_request AND account_id = p_account AND status = 'DELETION_PENDING'
        FOR UPDATE;
    IF pending.requested_at > to_timestamp(p_oldest) - interval '24 hours'
        OR EXISTS (SELECT 1 FROM refresh_families WHERE account_id = p_account AND status = 'ACTIVE') THEN
        RAISE EXCEPTION 'account is not ready for erasure';
    END IF;
    IF pending.status_secret_hash IS NOT NULL THEN
        PERFORM pg_advisory_xact_lock(hashtextextended('identity:deletion-status:' || pending.status_secret_hash, 0));
    END IF;

    WITH removed AS (
        DELETE FROM outbox_events o
        WHERE (o.aggregate_type = 'account' AND o.aggregate_id = p_account::text)
           OR (o.aggregate_type = 'registration_attempt' AND o.aggregate_id IN (
                SELECT id::text FROM registration_attempts
                WHERE activated_account_id = p_account OR (completed_at IS NULL AND email = address)))
           OR (o.aggregate_type = 'email_action' AND o.aggregate_id IN (
                SELECT id::text FROM identity_email_challenges WHERE account_id = p_account OR email = address))
           OR o.event_id IN (SELECT event_id FROM identity_email_dispatches WHERE account_id = p_account)
        RETURNING claimed_until
    )
    SELECT EXISTS (SELECT 1 FROM removed WHERE claimed_until > statement_timestamp()) INTO busy;
    IF busy THEN RAISE EXCEPTION 'active publication lease'; END IF;

    -- A challenge may expire before its ciphertext leaves the outbox. If an old
    -- mail item has lost its association, wait for normal publication/retention.
    -- Never guess its recipient or delete another account's records.
    IF EXISTS (
        SELECT FROM outbox_events o
        WHERE o.event_type = 'notification.email.requested' AND o.occurred_at <= pending.requested_at
          AND NOT EXISTS (SELECT FROM identity_email_dispatches d WHERE d.event_id = o.event_id)
          AND NOT EXISTS (SELECT FROM identity_email_challenges c WHERE c.id = o.event_id)
          AND NOT EXISTS (
              SELECT FROM registration_attempts a
              WHERE o.aggregate_type = 'registration_attempt' AND a.id::text = o.aggregate_id
          )
    ) THEN
        RAISE EXCEPTION 'mail retention incomplete';
    END IF;

    -- Preserve bounded idempotency evidence and invalidate every prior signup.
    UPDATE registration_attempts
        SET email = id::text || '@deleted.invalid', pending_password_hash = NULL, locale = NULL,
            abandoned_at = CASE WHEN completed_at IS NULL THEN
                COALESCE(abandoned_at, GREATEST(created_at, statement_timestamp())) END
        WHERE activated_account_id = p_account OR (completed_at IS NULL AND email = address);
    DELETE FROM identity_email_challenges WHERE account_id = p_account OR email = address;
    DELETE FROM account_deletion_requests WHERE id = p_request;
    -- Cascades credentials, refresh families and credentials, factors and recovery codes.
    DELETE FROM accounts WHERE id = p_account;
    IF NOT FOUND OR to_timestamp(p_oldest) < clock_timestamp() - interval '15 minutes' THEN
        RAISE EXCEPTION 'missing account or stale erasure evidence';
    END IF;
    INSERT INTO account_deletion_receipts(id, status_secret_hash, requested_at, completed_at)
        VALUES (p_request, pending.status_secret_hash, pending.requested_at, clock_timestamp());
    RETURN true;
END;
$$;
REVOKE ALL ON FUNCTION finalize_identity_erasure(uuid, uuid, text[], bigint, bigint) FROM PUBLIC;

DO $$
BEGIN
    IF current_database() = 'identity' AND current_schema() = 'public'
        AND current_user = 'identity_migrator' THEN
        REVOKE ALL ON account_deletion_receipts FROM identity_app;
        GRANT SELECT ON account_deletion_receipts TO identity_app;
        GRANT EXECUTE ON FUNCTION prune_identity_deletion_receipts() TO identity_app;
    END IF;
END;
$$;
