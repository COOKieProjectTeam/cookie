-- Require signed evidence for the site even when the account never signed in
-- on the web. Keep V013's checks and the restricted operator grant unchanged.
CREATE OR REPLACE FUNCTION finalize_identity_erasure(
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
        OR p_owners IS DISTINCT FROM ARRAY['food_catalog','health','meal_planner','media',
                                          'notification','nutrition','progress','recipe','user','web_bff']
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

    IF EXISTS (SELECT FROM identity_unattributed_registrations) THEN
        RAISE EXCEPTION 'legacy registration retention incomplete';
    END IF;

    -- The current address can have several previous owners. Only unassigned
    -- attempts still belong to its current owner. Use exactly the scrubbed IDs
    -- for outbox cleanup too. Lease and evidence failures roll back both.
    WITH erased AS (
        UPDATE registration_attempts
        SET email = id::text || '@deleted.invalid', pending_password_hash = NULL, locale = NULL,
            erasure_account_id = NULL,
            abandoned_at = CASE WHEN completed_at IS NULL THEN
                COALESCE(abandoned_at, GREATEST(created_at, statement_timestamp())) END
        WHERE activated_account_id = p_account OR erasure_account_id = p_account
           OR (completed_at IS NULL AND erasure_account_id IS NULL AND email = address)
        RETURNING id::text, created_at
    ), erased_challenges AS (
        -- Only SIGNUP is ownerless. A RESET or CHANGE can still belong to
        -- the previous owner even when it targets today's address.
        DELETE FROM identity_email_challenges
        WHERE account_id = p_account OR (account_id IS NULL AND email = address)
        RETURNING id::text
    ), removed AS (
        DELETE FROM outbox_events o
        WHERE (o.aggregate_type = 'account' AND o.aggregate_id = p_account::text)
           -- Client-supplied attempt IDs can be reused after tombstone expiry.
           OR (o.event_type = 'notification.email.requested' AND (
               o.event_id IN (
                SELECT m.event_id FROM erased a JOIN outbox_events m ON a.id = m.aggregate_id
                WHERE m.aggregate_type = 'registration_attempt' AND m.occurred_at >= a.created_at)
               OR (o.aggregate_type = 'email_action' AND o.aggregate_id IN (SELECT id FROM erased_challenges))
               OR o.event_id IN (SELECT event_id FROM identity_email_dispatches WHERE account_id = p_account)
           ))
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
                AND o.occurred_at >= a.created_at
          )
    ) THEN
        RAISE EXCEPTION 'mail retention incomplete';
    END IF;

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
