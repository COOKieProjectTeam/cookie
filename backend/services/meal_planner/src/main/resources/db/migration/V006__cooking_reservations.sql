CREATE TABLE cook_start_reservations (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE,
 attempt_id uuid NOT NULL, planned_cook_id uuid NOT NULL, plan_id uuid, session_id uuid,
 state text NOT NULL CHECK(state IN ('RESERVED','COMMITTED','ABORTED')),
 created_at timestamptz NOT NULL DEFAULT clock_timestamp(), decided_at timestamptz,
 PRIMARY KEY(account_id,attempt_id), UNIQUE(account_id,session_id),
 CHECK((state='COMMITTED')=(session_id IS NOT NULL)), CHECK(plan_id IS NOT NULL OR state='ABORTED'),
 CHECK((state='RESERVED')=(decided_at IS NULL)),
 FOREIGN KEY(account_id,plan_id,planned_cook_id) REFERENCES planned_cooks(account_id,plan_id,planned_cook_id)
);
CREATE UNIQUE INDEX one_start ON cook_start_reservations(account_id,planned_cook_id) WHERE state<>'ABORTED';
CREATE TABLE cook_session_facts (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE,
 session_id uuid NOT NULL, version bigint NOT NULL CHECK(version>0),
 status text NOT NULL CHECK(status IN ('IN_PROGRESS','COMPLETED','CANCELLED')),
 actual_yield numeric CHECK(actual_yield>0 AND actual_yield<10000000000),
 completed_at timestamptz, PRIMARY KEY(account_id,session_id),
 FOREIGN KEY(account_id,session_id) REFERENCES cook_start_reservations(account_id,session_id)
);
CREATE FUNCTION protect_cook_decision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF OLD.state<>'RESERVED' OR NEW.state='RESERVED' THEN
   RAISE EXCEPTION 'immutable decision' USING ERRCODE='23514';
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER cook_decision_guard BEFORE UPDATE ON cook_start_reservations FOR EACH ROW EXECUTE FUNCTION protect_cook_decision();
GRANT SELECT,INSERT ON cook_start_reservations,cook_session_facts TO meal_planner_app;
GRANT UPDATE(state,session_id,decided_at) ON cook_start_reservations TO meal_planner_app;
GRANT UPDATE(version,status,actual_yield,completed_at) ON cook_session_facts TO meal_planner_app;
INSERT INTO planner_privileges(relation,rights,mutable) VALUES
 ('cook_start_reservations','si','{state,session_id,decided_at}'),('cook_session_facts','si','{version,status,actual_yield,completed_at}');
