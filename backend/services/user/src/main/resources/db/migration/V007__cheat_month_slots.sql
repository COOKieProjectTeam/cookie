-- Only a schema migration may change the limit. Revalidate both CHECKs on a policy change.
CREATE FUNCTION user_cheat_day_limit() RETURNS integer LANGUAGE sql IMMUTABLE AS 'SELECT 3';
REVOKE ALL ON FUNCTION user_cheat_day_limit() FROM PUBLIC;

-- The previous schema guaranteed at most one date per month. Keep its ID and slot.
ALTER TABLE daily_goal_overrides
    DROP CONSTRAINT daily_goal_overrides_user_id_cheat_month_key,
    ADD COLUMN revision bigint NOT NULL DEFAULT 1 CHECK (revision>0),
    ADD COLUMN slot_no smallint NOT NULL DEFAULT 1 CHECK (slot_no BETWEEN 1 AND user_cheat_day_limit()),
    ADD UNIQUE (user_id,cheat_month,slot_no);

CREATE TABLE override_changes (
    user_id uuid NOT NULL REFERENCES profiles ON DELETE CASCADE,
    change_id uuid NOT NULL,
    operation text NOT NULL,
    command_key uuid NOT NULL,
    old_date date,
    new_date date,
    override_id uuid NOT NULL,
    revision bigint NOT NULL CHECK (revision>0),
    first_seq bigint NOT NULL,
    last_seq bigint NOT NULL,
    valid_before timestamptz NOT NULL,
    decision text NOT NULL DEFAULT 'PENDING' CHECK (decision IN ('PENDING','APPLIED','REJECTED')),
    PRIMARY KEY (user_id,change_id),
    UNIQUE(user_id,operation,command_key),
    UNIQUE(user_id,first_seq),
    CHECK (old_date IS NOT NULL OR new_date IS NOT NULL),
    CHECK (last_seq-first_seq=CASE WHEN old_date IS NOT NULL AND new_date IS NOT NULL AND old_date<>new_date THEN 1 ELSE 0 END)
);

CREATE TABLE cheat_month_slots (
    user_id uuid NOT NULL REFERENCES profiles ON DELETE CASCADE,
    calendar_month date NOT NULL CHECK (extract(day FROM calendar_month)=1),
    slot_no smallint NOT NULL CHECK (slot_no BETWEEN 1 AND user_cheat_day_limit()),
    override_date date,
    state text NOT NULL CHECK (state IN ('AVAILABLE','RESERVED','PENDING_CHANGE','SPENT')),
    version bigint NOT NULL CHECK (version>0),
    pending_change_id uuid,
    consumed_at timestamptz,
    PRIMARY KEY (user_id, calendar_month, slot_no),
    UNIQUE (user_id, override_date),
    UNIQUE (user_id, calendar_month, pending_change_id),
    FOREIGN KEY (user_id,pending_change_id) REFERENCES override_changes DEFERRABLE INITIALLY DEFERRED,
    CHECK ((state='PENDING_CHANGE')=(pending_change_id IS NOT NULL)),
    CHECK ((state='SPENT')=(consumed_at IS NOT NULL)),
    CHECK (state='PENDING_CHANGE' OR (state='AVAILABLE')=(override_date IS NULL)),
    CHECK (date_trunc('month',override_date::timestamp)::date=calendar_month)
);

ALTER TABLE cheat_month_slots ENABLE ROW LEVEL SECURITY;
CREATE POLICY slot_read ON cheat_month_slots FOR SELECT USING (true);
CREATE POLICY slot_insert ON cheat_month_slots FOR INSERT WITH CHECK (state='PENDING_CHANGE');
CREATE POLICY slot_reserve ON cheat_month_slots FOR UPDATE
    USING (state IN ('AVAILABLE','RESERVED')) WITH CHECK (state IN ('PENDING_CHANGE','SPENT'));

INSERT INTO cheat_month_slots(user_id,calendar_month,slot_no,override_date,state,version)
SELECT user_id,cheat_month,slot_no,local_date,'RESERVED',revision FROM daily_goal_overrides;

-- Reject a malformed group at the source, before it could block the capture cursor.
CREATE FUNCTION user_verify_pending_override() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    slots integer;
    facts integer;
BEGIN
    SELECT count(*) INTO slots FROM cheat_month_slots
      WHERE user_id=NEW.user_id AND pending_change_id=NEW.change_id
        AND (override_date=NEW.old_date OR
            (override_date IS NULL AND calendar_month=date_trunc('month',NEW.new_date::timestamp)::date
             AND calendar_month IS DISTINCT FROM date_trunc('month',NEW.old_date::timestamp)::date));
    SELECT count(*) INTO facts FROM progress_source_facts
      WHERE user_id=NEW.user_id AND source_seq BETWEEN NEW.first_seq AND NEW.last_seq
        AND xmin=pg_current_xact_id()::xid AND envelope->>'event_type'='user.goal_override.changed'
        AND envelope->>'event_version'='3' AND envelope->'payload'->>'changeId'=NEW.change_id::text
        AND ltrim(envelope->'payload'->>'validBefore','+')::timestamptz=NEW.valid_before
        AND (envelope->'payload'->>'localDate')::date=CASE WHEN source_seq=NEW.last_seq
            THEN coalesce(NEW.new_date,NEW.old_date) ELSE NEW.old_date END;
    IF slots <> (CASE WHEN NEW.old_date IS NOT NULL AND NEW.new_date IS NOT NULL AND
       date_trunc('month',NEW.old_date::timestamp)<>date_trunc('month',NEW.new_date::timestamp) THEN 2 ELSE 1 END)
       OR (NEW.old_date IS NOT NULL AND NOT EXISTS (SELECT FROM daily_goal_overrides
            WHERE user_id=NEW.user_id AND id=NEW.override_id AND local_date=NEW.old_date))
       OR EXISTS (SELECT FROM daily_goal_overrides WHERE user_id=NEW.user_id AND local_date=NEW.new_date)
       OR facts <> NEW.last_seq-NEW.first_seq+1 OR facts <> (SELECT count(*) FROM progress_source_facts
            WHERE user_id=NEW.user_id AND xmin=pg_current_xact_id()::xid)
    THEN RAISE EXCEPTION 'Missing conditional override evidence'; END IF;
    RETURN NEW;
END $$;
CREATE CONSTRAINT TRIGGER verify_pending_override AFTER INSERT ON override_changes
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION user_verify_pending_override();

-- Only the WAL capture role inserts a commit certificate. Never decide from the
-- timestamp of the HTTP request, the transaction start, or the capture poll.
CREATE FUNCTION user_resolve_override() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER AS $$
DECLARE
    change override_changes%ROWTYPE;
    accepted boolean;
    target_slot smallint;
BEGIN
    SELECT * INTO change FROM override_changes WHERE user_id=NEW.user_id AND first_seq=NEW.first_seq;
    IF NOT FOUND THEN RETURN NEW; END IF;
    IF change.last_seq<>NEW.last_seq OR change.decision<>'PENDING' THEN
        RAISE EXCEPTION 'Invalid conditional commit group';
    END IF;
    accepted := NEW.committed_at < change.valid_before;
    IF accepted THEN
        DELETE FROM daily_goal_overrides WHERE user_id=NEW.user_id AND local_date=change.old_date;
        IF change.new_date IS NOT NULL THEN
            SELECT slot_no INTO STRICT target_slot FROM cheat_month_slots
              WHERE user_id=NEW.user_id AND pending_change_id=change.change_id
              AND calendar_month=date_trunc('month',change.new_date::timestamp)::date;
            INSERT INTO daily_goal_overrides(id,user_id,local_date,type,unlimited_calories,revision,slot_no)
            VALUES (change.override_id,NEW.user_id,change.new_date,'CHEAT_DAY',true,change.revision,target_slot);
        END IF;
    END IF;
    UPDATE override_changes SET decision=CASE WHEN accepted THEN 'APPLIED' ELSE 'REJECTED' END
      WHERE user_id=NEW.user_id AND change_id=change.change_id;
    UPDATE cheat_month_slots s
       SET pending_change_id=NULL, version=s.version+1, override_date=available.local_date,
           state=CASE WHEN available.local_date IS NULL THEN 'AVAILABLE' ELSE 'RESERVED' END
      FROM (SELECT p.calendar_month,p.slot_no,d.local_date FROM cheat_month_slots p
            LEFT JOIN daily_goal_overrides d ON d.user_id=p.user_id AND d.cheat_month=p.calendar_month AND d.slot_no=p.slot_no
            WHERE p.user_id=NEW.user_id AND p.pending_change_id=change.change_id) available
      WHERE s.user_id=NEW.user_id AND s.calendar_month=available.calendar_month AND s.slot_no=available.slot_no;
    RETURN NEW;
END $$;
DO $$ BEGIN
    EXECUTE format('ALTER FUNCTION user_resolve_override() SET search_path=pg_catalog,%I,pg_temp', current_schema());
END $$;
REVOKE ALL ON FUNCTION user_resolve_override() FROM PUBLIC;
CREATE TRIGGER resolve_override AFTER INSERT ON progress_source_commits
    FOR EACH ROW EXECUTE FUNCTION user_resolve_override();

ALTER FUNCTION user_apply_runtime_grants() RENAME TO user_apply_scope_grants;
CREATE FUNCTION user_apply_runtime_grants() RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    PERFORM user_apply_scope_grants();
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='user_app') THEN RETURN; END IF;
    REVOKE ALL ON daily_goal_overrides FROM user_app;
    GRANT EXECUTE ON FUNCTION user_cheat_day_limit() TO user_app;
    GRANT SELECT ON daily_goal_overrides,override_changes,cheat_month_slots TO user_app;
    GRANT INSERT(user_id,change_id,operation,command_key,old_date,new_date,override_id,revision,first_seq,last_seq,valid_before)
        ON override_changes TO user_app;
    GRANT INSERT(user_id,calendar_month,slot_no,state,version,pending_change_id),
          UPDATE(state,version,pending_change_id,consumed_at) ON cheat_month_slots TO user_app;
END $$;
REVOKE ALL ON FUNCTION user_apply_runtime_grants() FROM PUBLIC;
SELECT user_apply_runtime_grants();
