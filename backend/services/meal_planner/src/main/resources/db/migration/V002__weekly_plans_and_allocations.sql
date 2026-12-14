CREATE TABLE plans (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE, plan_id uuid PRIMARY KEY,
 cycle_id uuid NOT NULL, week_index integer NOT NULL CHECK(week_index>=0),
 start_date date NOT NULL, end_date date NOT NULL CHECK(end_date=start_date+6),
 status text NOT NULL CHECK(status IN ('DRAFT','APPROVED','ARCHIVED')),
 revision bigint NOT NULL CHECK(revision>0), created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 context_digest text NOT NULL, recipe_revision text NOT NULL,
 UNIQUE(account_id,plan_id), UNIQUE(account_id,plan_id,start_date),
 FOREIGN KEY (account_id,cycle_id) REFERENCES planning_cycles(account_id,cycle_id)
);
CREATE UNIQUE INDEX one_current_week ON plans(account_id,cycle_id,week_index) WHERE status<>'ARCHIVED';
CREATE TABLE plan_revisions (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE,
 plan_id uuid NOT NULL, revision bigint NOT NULL CHECK(revision>0),
 reason text NOT NULL, algorithm text NOT NULL, created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(account_id,plan_id,revision), FOREIGN KEY(account_id,plan_id) REFERENCES plans(account_id,plan_id)
);
ALTER TABLE plans ADD CONSTRAINT current_revision FOREIGN KEY(account_id,plan_id,revision)
 REFERENCES plan_revisions DEFERRABLE INITIALLY DEFERRED;
CREATE TABLE plan_days (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE,
 plan_id uuid NOT NULL, day_id uuid PRIMARY KEY, start_date date NOT NULL, local_date date NOT NULL,
 day_index integer NOT NULL CHECK(day_index BETWEEN 0 AND 6), CHECK(local_date=start_date+day_index),
 kind text NOT NULL CHECK(kind IN ('ORDINARY','CHEAT_DAY','TRAVEL_SKIPPED')),
 targets jsonb, UNIQUE(account_id,plan_id,day_id), UNIQUE(account_id,plan_id,local_date),
 UNIQUE(account_id,plan_id,day_id,local_date), FOREIGN KEY(account_id,plan_id,start_date) REFERENCES plans(account_id,plan_id,start_date)
);
CREATE TABLE active_plan_dates (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE, local_date date NOT NULL,
 plan_id uuid NOT NULL, day_id uuid NOT NULL, PRIMARY KEY(account_id,local_date),
 FOREIGN KEY(account_id,plan_id,day_id,local_date) REFERENCES plan_days(account_id,plan_id,day_id,local_date)
);
CREATE TABLE planned_cooks (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE, plan_id uuid NOT NULL,
 planned_cook_id uuid PRIMARY KEY, purchase_family_id uuid NOT NULL, recipe_id uuid NOT NULL,
 recipe_version bigint NOT NULL CHECK(recipe_version>0), selection jsonb NOT NULL,
 selection_digest text NOT NULL, review_digest text NOT NULL, snapshot jsonb NOT NULL,
 base_servings numeric NOT NULL CHECK(base_servings BETWEEN 1 AND 9999 AND base_servings=trunc(base_servings)),
 requested_servings numeric NOT NULL CHECK(requested_servings BETWEEN 1 AND 9999 AND requested_servings=trunc(requested_servings)),
 serving_size numeric NOT NULL CHECK(serving_size>0 AND serving_size<=1000000 AND serving_size=trunc(serving_size)),
 planned_unit text NOT NULL CHECK(planned_unit IN ('PIECE','SERVING')),
 expected_yield numeric NOT NULL CHECK(expected_yield=requested_servings*serving_size),
 CHECK(planned_unit<>'SERVING' OR serving_size=1),
 status text NOT NULL CHECK(status IN ('PLANNED','IN_PROGRESS','COMPLETED','CANCELLED','SUPERSEDED','REMOVED')),
 version bigint NOT NULL DEFAULT 1 CHECK(version>0),
 UNIQUE(account_id,plan_id,planned_cook_id), UNIQUE(account_id,plan_id,planned_cook_id,serving_size,planned_unit),
 FOREIGN KEY(account_id,plan_id) REFERENCES plans(account_id,plan_id)
);
CREATE INDEX plan_recipe ON planned_cooks(account_id,plan_id,recipe_id);
CREATE TABLE plan_items (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE, plan_id uuid NOT NULL,
 plan_item_id uuid PRIMARY KEY, day_id uuid NOT NULL, planned_cook_id uuid NOT NULL,
 meal_type text NOT NULL CHECK(meal_type IN ('BREAKFAST','LUNCH','DINNER','SNACK')),
 position integer NOT NULL CHECK(position BETWEEN 0 AND 3), serving_size numeric NOT NULL, planned_unit text NOT NULL,
 serving_count numeric NOT NULL CHECK(serving_count IN (0.5,1,1.5,2)),
 planned_amount numeric NOT NULL CHECK(planned_amount=serving_size*serving_count AND planned_amount>0),
 CHECK(planned_unit<>'PIECE' OR planned_amount=trunc(planned_amount)),
 nutrition jsonb NOT NULL, active boolean NOT NULL DEFAULT true, version bigint NOT NULL DEFAULT 1 CHECK(version>0),
 UNIQUE(account_id,plan_id,plan_item_id), FOREIGN KEY(account_id,plan_id,day_id) REFERENCES plan_days(account_id,plan_id,day_id),
 FOREIGN KEY(account_id,plan_id,planned_cook_id,serving_size,planned_unit)
   REFERENCES planned_cooks(account_id,plan_id,planned_cook_id,serving_size,planned_unit)
);
CREATE UNIQUE INDEX active_position ON plan_items(account_id,plan_id,day_id,position) WHERE active;
CREATE UNIQUE INDEX active_type ON plan_items(account_id,plan_id,day_id,meal_type) WHERE active;
CREATE INDEX item_cook ON plan_items(account_id,planned_cook_id);
CREATE TABLE plan_week_settings (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE, plan_id uuid NOT NULL,
 version bigint NOT NULL CHECK(version>0), settings jsonb NOT NULL,
 PRIMARY KEY(account_id,plan_id), FOREIGN KEY(account_id,plan_id) REFERENCES plans(account_id,plan_id)
);

CREATE FUNCTION assert_week() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
 pid uuid := CASE WHEN TG_OP='DELETE' THEN OLD.plan_id ELSE NEW.plan_id END;
 current_plan plans%ROWTYPE;
BEGIN
 SELECT * INTO current_plan FROM plans WHERE plan_id=pid FOR UPDATE;
 IF NOT FOUND THEN RETURN NULL; END IF;
 IF (SELECT count(*) FROM plan_days WHERE plan_id=pid)<>7
 OR (SELECT count(*) FROM active_plan_dates WHERE plan_id=pid)<>(CASE WHEN current_plan.status='ARCHIVED' THEN 0 ELSE 7 END)
 THEN RAISE EXCEPTION 'incomplete calendar' USING ERRCODE='23514'; END IF;
 IF EXISTS (SELECT FROM planned_cooks c LEFT JOIN plan_items i ON i.planned_cook_id=c.planned_cook_id AND i.active
  WHERE c.plan_id=pid GROUP BY c.planned_cook_id HAVING
    coalesce(sum(i.planned_amount),0)>c.expected_yield OR
    (c.status='PLANNED' AND coalesce(sum(i.planned_amount),0)<>c.expected_yield) OR
    (c.status IN ('SUPERSEDED','REMOVED') AND count(i.plan_item_id)>0))
 THEN RAISE EXCEPTION 'invalid allocation' USING ERRCODE='23514'; END IF;
 IF current_plan.revision=1 AND EXISTS (SELECT FROM planned_cooks WHERE plan_id=pid GROUP BY recipe_id HAVING count(*)>1)
 THEN RAISE EXCEPTION 'independent automatic duplicate' USING ERRCODE='23514'; END IF;
 RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER plan_complete AFTER INSERT OR UPDATE ON plans DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION assert_week();
CREATE CONSTRAINT TRIGGER dates_complete AFTER INSERT OR DELETE ON active_plan_dates DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION assert_week();
CREATE CONSTRAINT TRIGGER cooks_complete AFTER INSERT OR UPDATE ON planned_cooks DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION assert_week();
CREATE CONSTRAINT TRIGGER items_complete AFTER INSERT OR UPDATE ON plan_items DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION assert_week();

CREATE FUNCTION protect_plan_status() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF (OLD.status='APPROVED' AND NEW.status='DRAFT') OR (OLD.status='ARCHIVED' AND NEW.status<>'ARCHIVED')
    OR NEW.revision<>OLD.revision+1 THEN RAISE EXCEPTION 'invalid plan transition' USING ERRCODE='23514'; END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER status_guard BEFORE UPDATE ON plans FOR EACH ROW EXECUTE FUNCTION protect_plan_status();
GRANT SELECT,INSERT ON plans,plan_revisions,plan_days,planned_cooks,plan_items,plan_week_settings TO meal_planner_app;
GRANT SELECT,INSERT,DELETE ON active_plan_dates TO meal_planner_app;
GRANT UPDATE(status,revision) ON plans TO meal_planner_app;
GRANT UPDATE(kind,targets) ON plan_days TO meal_planner_app;
GRANT UPDATE(status,version) ON planned_cooks TO meal_planner_app;
GRANT UPDATE(active,version) ON plan_items TO meal_planner_app;
GRANT UPDATE(version,settings) ON plan_week_settings TO meal_planner_app;
