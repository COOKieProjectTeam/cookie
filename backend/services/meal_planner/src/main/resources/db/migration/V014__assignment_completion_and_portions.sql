-- An explicit skip belongs to an assignment, independently of any cooking session.
ALTER TABLE plan_items ADD COLUMN skipped_at timestamptz;
GRANT UPDATE(skipped_at) ON plan_items TO meal_planner_app;
UPDATE planner_privileges SET mutable=array_append(mutable,'skipped_at') WHERE relation='plan_items';

ALTER TABLE plan_items DROP CONSTRAINT plan_items_serving_count_check,
 ADD CONSTRAINT plan_items_serving_count_check CHECK (
    serving_count BETWEEN 0.5 AND 9999 AND serving_count*2=trunc(serving_count*2)
 );

-- The allocation key is a count of half servings. Legacy snapshots retain their old bounds.
CREATE FUNCTION check_plan_portion() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public, pg_temp AS $$
DECLARE
 card jsonb;
BEGIN
 SELECT snapshot->'candidate' INTO STRICT card FROM planned_cooks
 WHERE account_id=NEW.account_id AND plan_id=NEW.plan_id AND planned_cook_id=NEW.planned_cook_id;
 IF (CASE WHEN jsonb_typeof(card->'portionPolicy')='object' THEN
      NOT coalesce((card->'allocations') ? ((NEW.serving_count*2)::integer)::text, false)
    ELSE NEW.serving_count>2 END)
 THEN RAISE EXCEPTION 'invalid plan portion' USING ERRCODE='23514'; END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER plan_portion BEFORE INSERT ON plan_items FOR EACH ROW EXECUTE FUNCTION check_plan_portion();
REVOKE ALL ON FUNCTION check_plan_portion() FROM PUBLIC;
