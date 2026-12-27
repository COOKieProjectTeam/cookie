-- Only the owner can delete arbitrary rows. Runtime maintenance cannot bring
-- the cutoff forward, pass an unlimited batch, or remove pending publications.
CREATE FUNCTION prune_identity_outbox(p_before timestamptz, p_limit integer)
RETURNS integer
LANGUAGE sql SECURITY DEFINER STRICT
SET search_path = pg_catalog, "${flyway:defaultSchema}", pg_temp AS $$
    WITH expired AS (
        SELECT event_id
        FROM outbox_events
        WHERE published_at IS NOT NULL AND (
            published_at < LEAST(p_before, statement_timestamp() - interval '168 hours')
            OR (event_type = 'account.deletion.requested' AND replay_queued_at IS NOT NULL
                AND occurred_at < LEAST(p_before, statement_timestamp() - interval '168 hours'))
        )
        ORDER BY published_at, event_id
        LIMIT LEAST(GREATEST(p_limit, 0), 10000)
        FOR UPDATE SKIP LOCKED
    ), removed AS (
        DELETE FROM outbox_events o
        USING expired e
        WHERE o.event_id = e.event_id AND o.published_at IS NOT NULL
        RETURNING o.event_id
    )
    SELECT count(*)::integer FROM removed
$$;
REVOKE ALL ON FUNCTION prune_identity_outbox(timestamptz, integer) FROM PUBLIC;

-- Runtime reports broker acknowledgements. A claimed row can be published
-- only at the database clock, and only a published deletion can be requeued.
CREATE FUNCTION check_identity_outbox_transition() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF NEW.published_at IS NOT NULL AND OLD.published_at IS NULL
       AND OLD.claim_id IS NOT NULL AND NEW.claim_id IS NULL
       AND NEW.published_at = GREATEST(statement_timestamp(), OLD.occurred_at)
       AND NEW.replay_queued_at IS NOT DISTINCT FROM OLD.replay_queued_at THEN
        RETURN NEW;
    END IF;
    IF OLD.event_type = 'account.deletion.requested' AND OLD.published_at IS NOT NULL
       AND NEW.published_at IS NULL AND NEW.replay_queued_at = statement_timestamp() THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'invalid runtime outbox transition' USING ERRCODE = '42501';
END;
$$;
REVOKE ALL ON FUNCTION check_identity_outbox_transition() FROM PUBLIC;

DO $$
BEGIN
    IF current_database() = 'identity' AND current_schema() = 'public'
        AND current_user = 'identity_migrator' THEN
        CREATE TRIGGER check_identity_outbox_transition
        BEFORE UPDATE OF published_at, replay_queued_at ON outbox_events
        FOR EACH ROW WHEN (current_user = 'identity_app')
        EXECUTE FUNCTION check_identity_outbox_transition();
        REVOKE DELETE ON outbox_events FROM identity_app;
        GRANT EXECUTE ON FUNCTION prune_identity_outbox(timestamptz, integer) TO identity_app;
    END IF;
END;
$$;
