REVOKE CREATE ON SCHEMA public FROM PUBLIC;
CREATE TABLE planner_accounts (
 account_id uuid PRIMARY KEY,
 state_version bigint NOT NULL DEFAULT 1 CHECK(state_version>0),
 created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE TABLE subscription_periods (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE,
 period_id uuid NOT NULL, valid_from timestamptz NOT NULL, valid_until timestamptz NOT NULL,
 revision bigint NOT NULL CHECK(revision>0), status text NOT NULL CHECK(status IN ('ACTIVE','CLOSED')),
 PRIMARY KEY(account_id,period_id), CHECK(valid_from<valid_until)
);
CREATE TABLE planning_cycles (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE, cycle_id uuid PRIMARY KEY,
 period_id uuid NOT NULL, anchor_date date, zone_id text NOT NULL,
 status text NOT NULL CHECK(status IN ('WAITING_FOR_INPUT','ACTIVE','CLOSED')),
 version bigint NOT NULL DEFAULT 1 CHECK(version>0), next_due_at timestamptz,
 UNIQUE(account_id,cycle_id), FOREIGN KEY(account_id,period_id) REFERENCES subscription_periods,
 CHECK(status<>'ACTIVE' OR anchor_date IS NOT NULL)
);
CREATE UNIQUE INDEX one_open_cycle ON planning_cycles(account_id) WHERE status<>'CLOSED';
CREATE INDEX due_cycles ON planning_cycles(next_due_at) WHERE status<>'CLOSED';
CREATE TABLE account_tombstones (
 account_id uuid PRIMARY KEY, deletion_request_id uuid NOT NULL, deleted_at timestamptz NOT NULL
);
CREATE TABLE inbox_events (
 consumer_name text NOT NULL, event_id uuid NOT NULL, event_type text NOT NULL,
 processed_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY(consumer_name,event_id)
);
CREATE TABLE message_quarantine (
 stream text NOT NULL DEFAULT 'COOKIE_EVENTS', stream_sequence bigint NOT NULL, subject text NOT NULL,
 message_hash text NOT NULL, reason text NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY(stream,stream_sequence,subject,message_hash)
);

GRANT SELECT,INSERT ON account_tombstones,inbox_events,message_quarantine TO meal_planner_app;


-- A runtime instance may latch a loss of history but may never clear it.
CREATE TABLE meal_planner_delivery_guard (
 singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton),
 generation text, checked_at timestamptz,
 verified_through bigint NOT NULL DEFAULT 0, blocked boolean NOT NULL DEFAULT false
);
INSERT INTO meal_planner_delivery_guard DEFAULT VALUES;
GRANT SELECT ON meal_planner_delivery_guard TO meal_planner_app;


-- Only an empty, acknowledged durable can prove the whole sampled prefix was consumed.
-- Never advance past pending deliveries, even when the ACK floor continues to move.
CREATE FUNCTION observe_meal_planner_delivery(epoch text, first_seq bigint, last_seq bigint, sampled timestamptz, drained boolean)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp AS $$
DECLARE safe boolean;
BEGIN
 PERFORM pg_advisory_xact_lock(91,3);
 UPDATE public.meal_planner_delivery_guard SET
   blocked = blocked OR epoch IS NULL OR first_seq > verified_through+1 OR
      (generation IS NOT NULL AND generation <> epoch) OR
      (last_seq < verified_through AND (checked_at IS NULL OR sampled > checked_at)),
   generation = coalesce(generation,epoch),
   checked_at = CASE WHEN drained AND sampled<=clock_timestamp()+interval '5 seconds'
      THEN greatest(checked_at,sampled) ELSE checked_at END,
   verified_through = CASE WHEN drained AND (checked_at IS NULL OR sampled >= checked_at)
      AND sampled<=clock_timestamp()+interval '5 seconds'
      THEN greatest(verified_through,last_seq) ELSE verified_through END
 RETURNING NOT blocked INTO STRICT safe;
 RETURN safe;
END $$;
REVOKE ALL ON FUNCTION observe_meal_planner_delivery(text,bigint,bigint,timestamptz,boolean) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION observe_meal_planner_delivery(text,bigint,bigint,timestamptz,boolean) TO meal_planner_app;

GRANT SELECT,INSERT,DELETE ON planner_accounts TO meal_planner_app;
GRANT UPDATE(state_version) ON planner_accounts TO meal_planner_app;
ALTER TABLE planner_accounts ENABLE ROW LEVEL SECURITY;
CREATE POLICY planner_account_read ON planner_accounts FOR SELECT USING (true);
CREATE POLICY planner_account_insert ON planner_accounts FOR INSERT WITH CHECK
 (NOT EXISTS (SELECT FROM account_tombstones a WHERE a.account_id=planner_accounts.account_id));
CREATE POLICY planner_account_change ON planner_accounts FOR UPDATE USING (true);
CREATE POLICY planner_account_erase ON planner_accounts FOR DELETE USING
 (EXISTS (SELECT FROM account_tombstones a WHERE a.account_id=planner_accounts.account_id));
CREATE FUNCTION meal_planner_erased(account uuid) RETURNS boolean LANGUAGE sql AS $$
 SELECT NOT EXISTS (SELECT FROM public.planner_accounts WHERE account_id=account);
$$;
REVOKE ALL ON FUNCTION meal_planner_erased(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION meal_planner_erased(uuid) TO meal_planner_app;
GRANT SELECT,INSERT,UPDATE ON subscription_periods,planning_cycles TO meal_planner_app;
