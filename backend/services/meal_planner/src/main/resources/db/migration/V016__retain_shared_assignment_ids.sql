-- An unchanged neighbour keeps its immutable assignment and batch. Record any released
-- amount explicitly so even a partially assigned batch still balances at commit.
ALTER TABLE planned_cooks ADD COLUMN released_amount numeric NOT NULL DEFAULT 0
 CHECK (released_amount>=0 AND released_amount<expected_yield
        AND (planned_unit<>'PIECE' OR released_amount=trunc(released_amount)));
GRANT UPDATE(released_amount) ON planned_cooks TO meal_planner_app;
UPDATE planner_privileges SET mutable=array_append(mutable,'released_amount') WHERE relation='planned_cooks';

-- Use the leading account column of the existing keys even for deferred checks.
CREATE OR REPLACE FUNCTION assert_week() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, public, pg_temp AS $$
DECLARE
 pid uuid := CASE WHEN TG_OP='DELETE' THEN OLD.plan_id ELSE NEW.plan_id END;
 current_plan plans%ROWTYPE;
 owner_id uuid;
BEGIN
 SELECT * INTO current_plan FROM plans WHERE plan_id=pid FOR UPDATE;
 IF NOT FOUND THEN RETURN NULL; END IF;
 owner_id := current_plan.account_id;
 IF (SELECT count(*) FROM plan_days WHERE account_id=owner_id AND plan_id=pid)<>7
 OR (SELECT count(*) FROM active_plan_dates WHERE account_id=owner_id AND plan_id=pid
     AND local_date BETWEEN current_plan.start_date AND current_plan.end_date)
    <> (CASE WHEN current_plan.status='ARCHIVED' THEN 0 ELSE 7 END)
 THEN RAISE EXCEPTION 'incomplete calendar' USING ERRCODE='23514'; END IF;
 IF EXISTS (SELECT FROM planned_cooks c LEFT JOIN plan_items i
     ON i.account_id=c.account_id AND i.plan_id=c.plan_id AND i.planned_cook_id=c.planned_cook_id AND i.active
     WHERE c.account_id=owner_id AND c.plan_id=pid GROUP BY c.planned_cook_id HAVING
     coalesce(sum(i.planned_amount),0)>c.expected_yield OR
     (c.status='PLANNED' AND (count(i.plan_item_id)=0 OR
          coalesce(sum(i.planned_amount),0)+c.released_amount<>c.expected_yield)) OR
     (c.status IN ('SUPERSEDED','REMOVED') AND count(i.plan_item_id)>0))
 THEN RAISE EXCEPTION 'invalid allocation' USING ERRCODE='23514'; END IF;
 IF current_plan.revision=1 AND EXISTS (SELECT FROM planned_cooks WHERE account_id=owner_id AND plan_id=pid
     GROUP BY recipe_id HAVING count(*)>1)
 THEN RAISE EXCEPTION 'independent automatic duplicate' USING ERRCODE='23514'; END IF;
 RETURN NULL;
END $$;
