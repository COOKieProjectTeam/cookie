-- Legacy losers keep proof, retry and resend state until the ordinary
-- retention deadline. Bind them before the previous address becomes reusable.
-- Fence changes between the pre-release inventory and trigger installation.
LOCK TABLE email_credentials IN SHARE ROW EXCLUSIVE MODE;
ALTER TABLE registration_attempts ADD COLUMN erasure_account_id uuid REFERENCES accounts(id),
    ADD CONSTRAINT ck_registration_erasure_owner CHECK (erasure_account_id IS NULL OR abandoned_at IS NOT NULL);
CREATE INDEX idx_registration_attempts_erasure_owner ON registration_attempts(erasure_account_id)
    WHERE erasure_account_id IS NOT NULL;
CREATE INDEX idx_registration_attempts_unclaimed_email ON registration_attempts(email)
    WHERE completed_at IS NULL AND erasure_account_id IS NULL;
CREATE INDEX idx_outbox_registration_attempt ON outbox_events(aggregate_id)
    WHERE aggregate_type = 'registration_attempt';

-- A runtime DELETE must not discard live attempts, retry evidence or an
-- upgrade hold through its cascading FK. Use elapsed hours across DST.
CREATE FUNCTION identity_check_registration_retention() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF current_user = 'identity_app' AND (
        (OLD.completed_at IS NULL AND OLD.abandoned_at IS NULL)
        OR COALESCE(OLD.completed_at, GREATEST(OLD.abandoned_at, OLD.expires_at))
            >= statement_timestamp() - interval '720 hours'
    ) THEN
        RAISE insufficient_privilege USING MESSAGE = 'registration retention incomplete';
    END IF;
    RETURN OLD;
END;
$$;
REVOKE ALL ON FUNCTION identity_check_registration_retention() FROM PUBLIC;
CREATE TRIGGER check_registration_retention BEFORE DELETE ON registration_attempts
FOR EACH ROW EXECUTE FUNCTION identity_check_registration_retention();

CREATE FUNCTION identity_check_mail_dispatch() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM outbox_events WHERE event_id = NEW.event_id
                   AND event_type = 'notification.email.requested'
                   AND (aggregate_type = 'email_action'
                        OR (aggregate_type = 'registration_attempt' AND current_user <> 'identity_app'))) THEN
        RAISE check_violation USING MESSAGE = 'dispatch requires an email event';
    END IF;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION identity_check_mail_dispatch() FROM PUBLIC;
CREATE TRIGGER check_mail_dispatch BEFORE INSERT OR UPDATE OF event_id ON identity_email_dispatches
FOR EACH ROW EXECUTE FUNCTION identity_check_mail_dispatch();

-- No writer before V013 could legitimately assign a legacy message.
DO $$
BEGIN
    IF EXISTS (SELECT FROM identity_email_dispatches d JOIN outbox_events o USING (event_id)
               WHERE o.aggregate_type = 'registration_attempt') THEN
        RAISE EXCEPTION 'unexpected legacy email association before ownership migration';
    END IF;
END;
$$;

-- Only pre-release installations could change addresses before this migration.
-- Older incomplete rows have no reliable owner history, even if the same address
-- now has an owner. Wait for normal tombstone retention rather than guessing.
CREATE TABLE identity_unattributed_registrations (
    attempt_id uuid PRIMARY KEY REFERENCES registration_attempts(id) ON DELETE CASCADE
);
INSERT INTO identity_unattributed_registrations(attempt_id)
SELECT id FROM registration_attempts
WHERE completed_at IS NULL AND email <> id::text || '@deleted.invalid'
  AND (EXISTS (SELECT FROM email_credentials WHERE credential_version > 1)
       OR EXISTS (SELECT FROM account_deletion_receipts));

CREATE FUNCTION identity_release_legacy_registrations() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
BEGIN
    -- The owner lock also serializes legacy register/resend. A waiter rechecks
    -- the address and can only create the successor's attempt after commit.
    WITH released AS (
        UPDATE registration_attempts r
        SET erasure_account_id = CASE WHEN NOT EXISTS (
                SELECT FROM identity_unattributed_registrations WHERE attempt_id = r.id
            ) THEN OLD.account_id END,
            pending_password_hash = NULL, locale = NULL,
            abandoned_at = COALESCE(abandoned_at, GREATEST(created_at, statement_timestamp()))
        WHERE email = OLD.email AND completed_at IS NULL AND erasure_account_id IS NULL
        RETURNING id, created_at, erasure_account_id
    )
    INSERT INTO identity_email_dispatches(event_id, account_id)
    SELECT o.event_id, OLD.account_id
      FROM released a JOIN outbox_events o ON o.aggregate_id = a.id::text
     WHERE o.aggregate_type = 'registration_attempt' AND o.event_type = 'notification.email.requested'
       AND a.erasure_account_id IS NOT NULL AND o.occurred_at >= a.created_at
     FOR KEY SHARE OF o;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION identity_release_legacy_registrations() FROM PUBLIC;
CREATE TRIGGER release_legacy_registrations
AFTER UPDATE OF email ON email_credentials
FOR EACH ROW WHEN (OLD.email IS DISTINCT FROM NEW.email)
EXECUTE FUNCTION identity_release_legacy_registrations();

DO $$
BEGIN
    IF current_database() = 'identity' AND current_schema() = 'public'
        AND current_user = 'identity_migrator' THEN
        -- The runtime may not choose an erasure owner on INSERT or UPDATE.
        REVOKE INSERT ON registration_attempts FROM identity_app;
        GRANT INSERT (id, email, registration_proof_hash, request_fingerprint, locale, pending_password_hash,
                      expires_at, completed_at, abandoned_at, activated_account_id, created_at)
            ON registration_attempts TO identity_app;
        REVOKE ALL ON identity_unattributed_registrations FROM identity_app;
    END IF;
END;
$$;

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
                                          'notification','nutrition','progress','recipe','user']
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
