-- Stop v1 ingress and drain the two publishers before cutover. Preserve old decisions for
-- reconciliation (including genuinely unknown outcomes) outside the runtime role's grants.
CREATE TABLE legacy_assignment_decisions (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE,
 source text NOT NULL CHECK (source IN ('recipe','nutrition')),
 attempt_id uuid NOT NULL, snapshot jsonb NOT NULL,
 PRIMARY KEY (account_id,source,attempt_id)
);
INSERT INTO legacy_assignment_decisions
 SELECT account_id,'recipe',attempt_id,to_jsonb(r) FROM cook_start_reservations r
 UNION ALL SELECT account_id,'nutrition',attempt_id,to_jsonb(d) FROM diary_reservations d;

ALTER TABLE cook_session_facts ADD COLUMN plan_id uuid, ADD COLUMN planned_cook_id uuid;
UPDATE cook_session_facts f SET plan_id=r.plan_id,planned_cook_id=r.planned_cook_id
 FROM cook_start_reservations r WHERE r.account_id=f.account_id AND r.session_id=f.session_id;
ALTER TABLE cook_session_facts
 DROP CONSTRAINT cook_session_facts_account_id_session_id_fkey,
 ALTER COLUMN plan_id SET NOT NULL, ALTER COLUMN planned_cook_id SET NOT NULL,
 ADD FOREIGN KEY (account_id,plan_id,planned_cook_id) REFERENCES planned_cooks(account_id,plan_id,planned_cook_id),
 ADD UNIQUE (account_id,planned_cook_id);

DROP TABLE cook_start_reservations,diary_reservations;
DROP FUNCTION protect_cook_decision();
DELETE FROM planner_privileges WHERE relation IN ('cook_start_reservations','diary_reservations');
INSERT INTO planner_privileges(relation,rights) VALUES ('legacy_assignment_decisions','');
