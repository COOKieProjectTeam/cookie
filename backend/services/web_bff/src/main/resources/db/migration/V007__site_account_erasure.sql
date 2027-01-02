-- Only the site's broker credential consumes account.deletion.requested.
-- An unacknowledged reply must lose its pending login link together with its session.
DELETE FROM web_bff.login_intents i
WHERE session_hash IS NOT NULL AND NOT EXISTS (
    SELECT FROM web_bff.sessions s WHERE s.session_hash = i.session_hash
);
ALTER TABLE web_bff.login_intents ADD CONSTRAINT login_delivery_session
    FOREIGN KEY (session_hash) REFERENCES web_bff.sessions(session_hash) ON DELETE CASCADE;

CREATE TABLE web_bff.account_tombstones (
    account_id uuid PRIMARY KEY,
    deletion_request_id uuid NOT NULL UNIQUE,
    deleted_at timestamptz NOT NULL
);
-- One durable consumes one version of the event. Never persist the request body.
CREATE TABLE web_bff.inbox_events (
    event_id uuid PRIMARY KEY,
    processed_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE TABLE web_bff.message_quarantine (
    stream_sequence bigint NOT NULL,
    message_hash bytea NOT NULL CHECK (octet_length(message_hash) = 32),
    reason text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (stream_sequence, message_hash)
);
DO $$
BEGIN
    IF EXISTS (SELECT FROM web_bff.store_binding WHERE realm = 'site') THEN
        GRANT SELECT, INSERT ON web_bff.account_tombstones, web_bff.inbox_events,
            web_bff.message_quarantine TO web_bff_app;
    END IF;
END;
$$;

-- Writers and the event handler take the same transaction lock before inserting
-- account-bound rows. After a wait the separate lookup must see the latest commit.
CREATE FUNCTION web_bff.guard_account_write() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF TG_OP = 'UPDATE' AND NEW.account_id IS DISTINCT FROM OLD.account_id THEN
        IF TG_TABLE_NAME <> 'deletion_receipts' OR NEW.account_id IS NOT NULL THEN
            RAISE EXCEPTION 'Cannot reassign a Web BFF account';
        END IF;
    END IF;
    IF NEW.account_id IS NULL OR EXISTS (SELECT FROM web_bff.store_binding WHERE realm = 'admin') THEN
        RETURN NEW;
    END IF;
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Account writes require READ COMMITTED';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('web_bff:account:' || NEW.account_id::text, 0));
    IF EXISTS (SELECT FROM web_bff.account_tombstones WHERE account_id = NEW.account_id) THEN
        RETURN NULL;
    END IF;
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION web_bff.guard_account_write() FROM PUBLIC;

CREATE TRIGGER guard_session_account BEFORE INSERT OR UPDATE OF account_id ON web_bff.sessions
    FOR EACH ROW EXECUTE FUNCTION web_bff.guard_account_write();
CREATE TRIGGER guard_receipt_account BEFORE INSERT OR UPDATE OF account_id ON web_bff.deletion_receipts
    FOR EACH ROW EXECUTE FUNCTION web_bff.guard_account_write();
