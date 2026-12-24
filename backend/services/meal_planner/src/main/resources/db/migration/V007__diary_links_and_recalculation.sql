CREATE TABLE diary_reservations (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE,
 attempt_id uuid NOT NULL, plan_id uuid, plan_item_id uuid NOT NULL, state text NOT NULL,
 created_at timestamptz NOT NULL DEFAULT clock_timestamp(), decision jsonb,
 PRIMARY KEY(account_id,attempt_id), CHECK(state IN ('RESERVED','COMMITTED','ABORTED')),
 CHECK(plan_id IS NOT NULL OR state='ABORTED'), CHECK((decision IS NULL)=(state='RESERVED')),
 FOREIGN KEY(account_id,plan_id,plan_item_id) REFERENCES plan_items(account_id,plan_id,plan_item_id)
);
CREATE INDEX diary_pending ON diary_reservations(account_id,plan_id,plan_item_id) WHERE state='RESERVED';
CREATE TRIGGER diary_decision_guard BEFORE UPDATE ON diary_reservations FOR EACH ROW EXECUTE FUNCTION protect_cook_decision();
CREATE TABLE diary_fact_links (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE,
 plan_id uuid NOT NULL, plan_item_id uuid NOT NULL, dish_id uuid NOT NULL, meal_id uuid NOT NULL,
 fact_version bigint NOT NULL CHECK(fact_version>0), eaten_date date NOT NULL, active boolean NOT NULL,
 snapshot jsonb NOT NULL, PRIMARY KEY(account_id,dish_id),
 FOREIGN KEY(account_id,plan_id,plan_item_id) REFERENCES plan_items(account_id,plan_id,plan_item_id)
);
CREATE INDEX diary_protection ON diary_fact_links(account_id,plan_item_id,active);
CREATE TABLE diary_day_versions (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE, local_date date NOT NULL,
 version bigint NOT NULL CHECK(version>0), PRIMARY KEY(account_id,local_date)
);
CREATE TABLE recalculation_previews (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE,
 plan_id uuid NOT NULL, revision bigint NOT NULL, preview_id uuid PRIMARY KEY,
 local_date date NOT NULL, facts_revision bigint NOT NULL, digest text NOT NULL,
 expires_at timestamptz NOT NULL, proposal jsonb NOT NULL,
 FOREIGN KEY(account_id,plan_id,revision) REFERENCES plan_revisions
);
CREATE INDEX preview_account ON recalculation_previews(account_id,plan_id);
GRANT SELECT,INSERT ON diary_reservations,diary_fact_links,diary_day_versions,recalculation_previews TO meal_planner_app;
GRANT UPDATE(state,decision) ON diary_reservations TO meal_planner_app;
GRANT UPDATE(meal_id,fact_version,eaten_date,active,snapshot) ON diary_fact_links TO meal_planner_app;
GRANT UPDATE(version) ON diary_day_versions TO meal_planner_app;
INSERT INTO planner_privileges(relation,rights,mutable) VALUES
 ('diary_reservations','si','{state,decision}'),('diary_fact_links','si','{meal_id,fact_version,eaten_date,active,snapshot}'),
 ('diary_day_versions','si','{version}'),('recalculation_previews','si','{}');
