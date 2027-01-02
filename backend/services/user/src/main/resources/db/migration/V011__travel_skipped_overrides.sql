-- Store the booking and both certified profile references after freeing its slot.
-- The old receipt, conditional decision and calendar journal remain immutable.
CREATE TABLE travel_skipped_overrides (
    user_id uuid NOT NULL REFERENCES profiles ON DELETE CASCADE,
    local_date date NOT NULL,
    override_id uuid NOT NULL,
    revision bigint NOT NULL,
    slot_no smallint NOT NULL,
    before_seq bigint NOT NULL,
    after_seq bigint NOT NULL,
    opened_at timestamptz NOT NULL,
    PRIMARY KEY (user_id, local_date),
    UNIQUE (user_id, override_id),
    CHECK (before_seq < after_seq)
);

CREATE FUNCTION user_calendar_time() RETURNS timestamptz LANGUAGE sql VOLATILE AS 'SELECT clock_timestamp()';
REVOKE ALL ON FUNCTION user_calendar_time() FROM PUBLIC;

-- CalendarPolicy supplies the two actual openings. Recheck the evidence and
-- the skipped date under the slot lock. No generic UPDATE/DELETE grant is needed.
CREATE FUNCTION user_release_skipped_day(p_user uuid, p_date date, p_before bigint, p_after bigint, p_opened timestamptz)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER STRICT AS $$
DECLARE
    booked daily_goal_overrides%ROWTYPE;
    change record;
    current_date_opened date;
    boundary timestamptz;
    active_seq bigint;
    pending_seq bigint;
    pending_zone text;
    pending_at timestamptz;
    candidate timestamptz;
BEGIN
    IF p_before >= p_after OR p_opened > user_calendar_time() THEN RETURN false; END IF;
    SELECT d.* INTO booked FROM daily_goal_overrides d JOIN cheat_month_slots s
      ON (s.user_id,s.calendar_month,s.slot_no,s.override_date)=(d.user_id,d.cheat_month,d.slot_no,d.local_date)
      WHERE d.user_id=p_user AND d.local_date=p_date AND s.state IN ('RESERVED','SPENT')
      FOR UPDATE OF d,s;
    IF NOT FOUND OR NOT EXISTS (SELECT FROM progress_source_accounts WHERE user_id=p_user
        AND captured_seq=latest_seq AND NOT evidence_fault) THEN RETURN false; END IF;

    -- Validate the caller's witness against immutable commits, including
    -- intermediate zones. A zone adopted mid-day never changes its closing
    -- boundary. While waiting westward, a subsequent change can open a day.
    FOR change IN
        SELECT DISTINCT ON (c.first_seq) f.source_seq, c.committed_at,
            f.envelope->'payload'->>'timezone' AS zone
        FROM progress_source_facts f JOIN progress_source_commits c
            ON c.user_id=f.user_id AND f.source_seq BETWEEN c.first_seq AND c.last_seq
        WHERE f.user_id=p_user AND f.envelope->>'event_type'='user.profile.updated'
          AND c.committed_at<=p_opened
        ORDER BY c.first_seq,f.source_seq DESC
    LOOP
        IF active_seq IS NULL THEN
            current_date_opened := (change.committed_at AT TIME ZONE change.zone)::date;
            boundary := (current_date_opened+1)::timestamp AT TIME ZONE change.zone;
            active_seq := change.source_seq;
        ELSE
            candidate := greatest(boundary, pending_at, (current_date_opened+1)::timestamp AT TIME ZONE pending_zone);
            IF candidate < change.committed_at THEN
                -- Skip the unchanged span, stopping immediately before this commit.
                current_date_opened := ((change.committed_at-interval '1 microsecond') AT TIME ZONE pending_zone)::date;
                boundary := (current_date_opened+1)::timestamp AT TIME ZONE pending_zone;
                active_seq := pending_seq;
            END IF;
        END IF;
        IF current_date_opened >= p_date THEN RETURN false; END IF;
        pending_seq := change.source_seq;
        pending_zone := change.zone;
        pending_at := change.committed_at;
    END LOOP;
    IF active_seq IS DISTINCT FROM p_before OR pending_seq IS DISTINCT FROM p_after THEN RETURN false; END IF;
    -- The old zone can have many unchanged days before the last profile revision.
    candidate := greatest(boundary,pending_at,(current_date_opened+1)::timestamp AT TIME ZONE pending_zone);
    IF candidate <> p_opened OR (candidate AT TIME ZONE pending_zone)::date <= p_date THEN RETURN false; END IF;

    INSERT INTO travel_skipped_overrides VALUES
        (p_user,p_date,booked.id,booked.revision,booked.slot_no,p_before,p_after,p_opened);
    DELETE FROM daily_goal_overrides WHERE user_id=p_user AND id=booked.id AND local_date=p_date;
    UPDATE cheat_month_slots SET state='AVAILABLE', override_date=NULL, consumed_at=NULL, version=version+1
        WHERE user_id=p_user AND calendar_month=booked.cheat_month AND slot_no=booked.slot_no
          AND override_date=p_date AND state IN ('RESERVED','SPENT');
    IF NOT FOUND THEN RAISE EXCEPTION 'Lost skipped reservation'; END IF;
    UPDATE planning_constraints SET planning_revision=planning_revision+1 WHERE user_id=p_user;
    RETURN true;
END $$;
DO $$ BEGIN
    EXECUTE format('ALTER FUNCTION user_release_skipped_day(uuid,date,bigint,bigint,timestamptz) SET search_path=pg_catalog,%I,pg_temp', current_schema());
END $$;
REVOKE ALL ON FUNCTION user_release_skipped_day(uuid,date,bigint,bigint,timestamptz) FROM PUBLIC;

ALTER FUNCTION user_apply_runtime_grants() RENAME TO user_apply_pre_travel_grants;
CREATE FUNCTION user_apply_runtime_grants() RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    PERFORM user_apply_pre_travel_grants();
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='user_app') THEN
        GRANT EXECUTE ON FUNCTION user_release_skipped_day(uuid,date,bigint,bigint,timestamptz) TO user_app;
    END IF;
END $$;
REVOKE ALL ON FUNCTION user_apply_runtime_grants() FROM PUBLIC;
SELECT user_apply_runtime_grants();
