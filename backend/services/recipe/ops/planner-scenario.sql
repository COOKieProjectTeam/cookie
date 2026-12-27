-- A revised week with two independent manual preparations of the same card.
DO $$
DECLARE
    a uuid := gen_random_uuid();
    period uuid := gen_random_uuid();
    cycle uuid := gen_random_uuid();
    plan uuid := gen_random_uuid();
    next_plan uuid := gen_random_uuid();
    cook uuid := '00000000-0000-0000-0000-000000000002';
    second uuid := gen_random_uuid();
    recipe uuid := '00000000-0000-0000-0000-000000000003';
    variant uuid := '00000000-0000-0000-0000-000000000004';
    day uuid;
    portion numeric;
    chosen jsonb := jsonb_build_object('recipeId',recipe,'recipeVersion',2,'variantId',variant,
            'excludedLineIds',jsonb_build_array('00000000-0000-0000-0000-000000000005'::uuid),
            'choiceSelections','[]'::jsonb,'quantitySteps','[]'::jsonb);
BEGIN
    INSERT INTO planner_accounts VALUES(a,1,now());
    INSERT INTO subscription_periods VALUES(a,period,now(),now()+interval '30 days',1,'ACTIVE');
    INSERT INTO planning_cycles VALUES(a,cycle,period,'2026-01-01','UTC','ACTIVE',1,NULL);
    INSERT INTO plans VALUES(a,plan,cycle,0,'2026-01-01','2026-01-07','PUBLISHED',2,now(),'ctx','recipes');
    INSERT INTO plan_revisions VALUES(a,plan,1,'GENERATE','fixture',now()),(a,plan,2,'EDIT','fixture',now());
    INSERT INTO plans VALUES(a,next_plan,cycle,1,'2026-01-08','2026-01-14','PUBLISHED',1,now(),'ctx','recipes');
    INSERT INTO plan_revisions VALUES(a,next_plan,1,'GENERATE','fixture',now());
    INSERT INTO planned_cooks VALUES
      (a,plan,cook,cook,recipe,2,chosen,'a','b','{}',6,4,1,'SERVING',4,'PLANNED',1),
      (a,next_plan,second,second,recipe,2,chosen,'a','b','{}',6,1,1,'SERVING',1,'PLANNED',1);
    FOR i IN 0..6 LOOP
        day := gen_random_uuid();
        INSERT INTO plan_days VALUES(a,plan,day,'2026-01-01',date '2026-01-01'+i,i,'ORDINARY',NULL);
        INSERT INTO active_plan_dates VALUES(a,date '2026-01-01'+i,plan,day);
        IF i<3 THEN
            portion := CASE WHEN i=2 THEN 2 ELSE 1 END;
            INSERT INTO plan_items VALUES(a,plan,gen_random_uuid(),day,cook,'LUNCH',0,1,'SERVING',portion,portion,'{}',true,1);
        END IF;
        day := gen_random_uuid();
        INSERT INTO plan_days VALUES(a,next_plan,day,'2026-01-08',date '2026-01-08'+i,i,'ORDINARY',NULL);
        INSERT INTO active_plan_dates VALUES(a,date '2026-01-08'+i,next_plan,day);
        IF i=0 THEN
            INSERT INTO plan_items VALUES(a,next_plan,gen_random_uuid(),day,second,'DINNER',1,1,'SERVING',1,1,'{}',true,1);
        END IF;
    END LOOP;
    IF NOT EXISTS (SELECT FROM plan_items WHERE planned_cook_id=cook
       GROUP BY planned_cook_id HAVING count(DISTINCT day_id)=3 AND sum(planned_amount)=4)
       THEN RAISE EXCEPTION 'Invalid cook allocation'; END IF;
    BEGIN
        UPDATE planned_cooks SET requested_servings=1.5,expected_yield=1.5 WHERE planned_cook_id=second;
        RAISE EXCEPTION 'Fractional cook was accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
END $$;
