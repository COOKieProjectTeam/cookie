CREATE TABLE plan_changes (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE,
 plan_id uuid NOT NULL, change_id uuid PRIMARY KEY, revision bigint NOT NULL, operation text NOT NULL,
 created_at timestamptz NOT NULL DEFAULT clock_timestamp(), before_days jsonb NOT NULL,
 UNIQUE(account_id,plan_id,change_id), UNIQUE(account_id,plan_id,revision),
 FOREIGN KEY(account_id,plan_id,revision) REFERENCES plan_revisions
);
CREATE TABLE plan_item_history (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE,
 plan_id uuid NOT NULL, change_id uuid NOT NULL, ordinal integer NOT NULL,
 before_id uuid, after_id uuid, CHECK(before_id IS NOT NULL OR after_id IS NOT NULL),
 PRIMARY KEY(account_id,plan_id,change_id,ordinal),
 FOREIGN KEY(account_id,plan_id,change_id) REFERENCES plan_changes(account_id,plan_id,change_id),
 FOREIGN KEY(account_id,plan_id,before_id) REFERENCES plan_items(account_id,plan_id,plan_item_id),
 FOREIGN KEY(account_id,plan_id,after_id) REFERENCES plan_items(account_id,plan_id,plan_item_id)
);
CREATE TABLE planned_cook_lineage (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE,
 plan_id uuid NOT NULL, predecessor uuid NOT NULL, successor uuid NOT NULL, reason text NOT NULL,
 CHECK(predecessor<>successor), PRIMARY KEY(account_id,plan_id,successor),
 FOREIGN KEY(account_id,plan_id,predecessor) REFERENCES planned_cooks(account_id,plan_id,planned_cook_id),
 FOREIGN KEY(account_id,plan_id,successor) REFERENCES planned_cooks(account_id,plan_id,planned_cook_id)
);
CREATE FUNCTION assert_lineage() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF NOT EXISTS (SELECT 1 FROM planned_cooks old_cook JOIN planned_cooks new_cook
   USING(account_id,plan_id,purchase_family_id) WHERE old_cook.planned_cook_id=NEW.predecessor
   AND old_cook.status IN ('SUPERSEDED','REMOVED','CANCELLED')
   AND new_cook.planned_cook_id=NEW.successor AND new_cook.status='PLANNED')
 THEN RAISE EXCEPTION 'invalid successor' USING ERRCODE='23514'; END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER lineage_check BEFORE INSERT ON planned_cook_lineage FOR EACH ROW EXECUTE FUNCTION assert_lineage();
CREATE FUNCTION no_cook_revival() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF OLD.status IN ('REMOVED','CANCELLED','SUPERSEDED') OR NEW.version<>OLD.version+1 OR
    (OLD.status<>'PLANNED' AND NEW.status IN ('PLANNED','REMOVED','SUPERSEDED'))
 THEN RAISE EXCEPTION 'invalid cook transition' USING ERRCODE='23514'; END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER cook_guard BEFORE UPDATE ON planned_cooks FOR EACH ROW EXECUTE FUNCTION no_cook_revival();
CREATE TABLE alternative_history (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE,
 plan_id uuid NOT NULL, day_id uuid NOT NULL, position integer NOT NULL CHECK(position BETWEEN 0 AND 3),
 recipes uuid[] NOT NULL CHECK(cardinality(recipes)<=5),
 PRIMARY KEY(account_id,plan_id,day_id,position),
 FOREIGN KEY(account_id,plan_id,day_id) REFERENCES plan_days(account_id,plan_id,day_id)
);
GRANT SELECT,INSERT ON plan_changes,plan_item_history,planned_cook_lineage,alternative_history TO meal_planner_app;
GRANT UPDATE(recipes) ON alternative_history TO meal_planner_app;
INSERT INTO planner_privileges(relation,rights,mutable) VALUES
 ('plan_changes','si','{}'), ('plan_item_history','si','{}'), ('planned_cook_lineage','si','{}'),
 ('alternative_history','si','{recipes}');
