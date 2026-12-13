-- The harness exports both allocated cooks to the Shopping database as JSON.
DO $$
DECLARE
    plan uuid := gen_random_uuid();
    cook uuid := '00000000-0000-0000-0000-000000000002';
    recipe uuid := '00000000-0000-0000-0000-000000000003';
    variant uuid := '00000000-0000-0000-0000-000000000004';
    day_id uuid;
BEGIN
    INSERT INTO plans VALUES(plan,gen_random_uuid(),'2026-01-01','2026-01-03',now(),'fixture');
    INSERT INTO planned_cooks VALUES(cook,plan,'2026-01-01',recipe,2,variant,
        jsonb_build_object('recipeId',recipe,'recipeVersion',2,'variantId',variant,
            'excludedLineIds',jsonb_build_array('00000000-0000-0000-0000-000000000005'::uuid),
            'choiceSelections','[]'::jsonb,'quantitySteps','[]'::jsonb),6,4,4,'SERVING');
    FOR i IN 0..2 LOOP
        day_id := gen_random_uuid();
        INSERT INTO plan_days VALUES(day_id,plan,date '2026-01-01'+i);
        INSERT INTO plan_items VALUES(gen_random_uuid(),day_id,'LUNCH',cook,CASE WHEN i=2 THEN 2 ELSE 1 END,'SERVING',1);
    END LOOP;
    IF NOT EXISTS (SELECT FROM plan_items i JOIN planned_cooks c ON i.planned_cook_id=c.id
         WHERE c.plan_id=plan GROUP BY c.id,c.requested_servings
         HAVING count(DISTINCT meal_plan_day_id)=3 AND sum(i.planned_amount)=c.requested_servings
           AND c.requested_servings=4) THEN RAISE EXCEPTION 'Invalid cook allocation'; END IF;
    INSERT INTO planned_cooks
    SELECT gen_random_uuid(),plan_id,cook_date,recipe_id,recipe_version,variant_id,selection,base_servings,
        1,1,planned_yield_unit FROM planned_cooks WHERE id=cook RETURNING id INTO cook;
    INSERT INTO plan_items VALUES(gen_random_uuid(),day_id,'DINNER',cook,1,'SERVING',2);
END $$;

-- Check an entire 9,999-serving batch at 1,000,000 pieces per serving on one assignment.
-- Roll back the boundary case before exporting the representative 1+1+2 and 1 allocations.
BEGIN;
UPDATE planned_cooks SET requested_servings=9999, planned_yield_amount=9999000000, planned_yield_unit='PIECE'
WHERE requested_servings=1;
UPDATE plan_items i SET planned_amount=c.planned_yield_amount, planned_unit=c.planned_yield_unit
FROM planned_cooks c WHERE i.planned_cook_id=c.id AND c.requested_servings=9999;
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM plan_items WHERE planned_amount=9999000000 AND planned_unit='PIECE')
       THEN RAISE EXCEPTION 'Lost maximum batch assignment'; END IF;
END $$;
ROLLBACK;
