-- Run with psql against a disposable database initialized from shopping.dbml.
\set ON_ERROR_STOP on

BEGIN;
INSERT INTO cart_import_jobs
    (id, user_id, client_generated_id, request_hash, from_date, to_date, status, created_at)
VALUES
    ('00000000-0000-0000-0000-000000000001', gen_random_uuid(), gen_random_uuid(), 'fixture',
     DATE '2026-01-01', DATE '2026-01-02', 'PENDING', now());

INSERT INTO cart_import_job_plans VALUES
    ('00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000099',8);
INSERT INTO cart_import_job_cooks
    (job_id, plan_id, purchase_family_id, planned_cook_id, recipe_id, recipe_version, variant_id, selection, purchase_snapshot, servings)
VALUES
    ('00000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000099', gen_random_uuid(),
     '00000000-0000-0000-0000-000000000002',
     '00000000-0000-0000-0000-000000000003', 2, '00000000-0000-0000-0000-000000000004',
     '{  "recipeId": "00000000-0000-0000-0000-000000000003",  "recipeVersion": 2,  "variantId": "00000000-0000-0000-0000-000000000004",  "excludedLineIds": [    "00000000-0000-0000-0000-000000000005"  ],  "choiceSelections": [],  "quantitySteps": []}', '{"lines":[{"numerator":"120","denominator":1}]}', 4);
COMMIT;

-- A fresh worker connection must be able to read the full accepted input.
\connect -
SET plpgsql.check_asserts = on;
DO $$
DECLARE
    cook cart_import_job_cooks%ROWTYPE;
BEGIN
    SELECT * INTO STRICT cook FROM cart_import_job_cooks
    WHERE job_id = '00000000-0000-0000-0000-000000000001';
    ASSERT cook.planned_cook_id = '00000000-0000-0000-0000-000000000002'
       AND cook.recipe_id = '00000000-0000-0000-0000-000000000003'
       AND cook.recipe_version = 2
       AND cook.variant_id = '00000000-0000-0000-0000-000000000004'
       AND cook.selection = '{  "recipeId": "00000000-0000-0000-0000-000000000003",  "recipeVersion": 2,  "variantId": "00000000-0000-0000-0000-000000000004",  "excludedLineIds": [    "00000000-0000-0000-0000-000000000005"  ],  "choiceSelections": [],  "quantitySteps": []}'::jsonb
       AND cook.servings = 4 AND jsonb_array_length(cook.purchase_snapshot->'lines')=1, 'incomplete import input after reconnect';
END $$;

-- Both the materialized cart and the queued cook must enforce the same domain.
CREATE FUNCTION pg_temp.queue_cook(job uuid, amount numeric) RETURNS void LANGUAGE sql AS $$
    INSERT INTO cart_import_job_cooks
        (job_id, plan_id, purchase_family_id, planned_cook_id, recipe_id, recipe_version, variant_id, selection, purchase_snapshot, servings)
    VALUES (job, '00000000-0000-0000-0000-000000000099', gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), 1, gen_random_uuid(), '{}', '{}', amount);
$$;

DO $$
DECLARE
    cart uuid := gen_random_uuid();
    item uuid := gen_random_uuid();
    amount numeric;
    job uuid := '00000000-0000-0000-0000-000000000001';
BEGIN
    INSERT INTO carts (id, user_id, created_at, updated_at) VALUES (cart, gen_random_uuid(), now(), now());
    INSERT INTO cart_recipe_items
        (id, cart_id, recipe_id, recipe_version, variant_id, selection, available_group_ids,
         recipe_title_snapshot, servings, created_at, updated_at)
    VALUES (item, cart, gen_random_uuid(), 1, gen_random_uuid(), '[]', '[]', 'fixture', 1, now(), now());

    FOREACH amount IN ARRAY ARRAY[1, 4, 9999] LOOP
        UPDATE cart_recipe_items SET servings = amount WHERE id = item;
        PERFORM pg_temp.queue_cook(job, amount);
    END LOOP;

    FOREACH amount IN ARRAY ARRAY[0.001, 0.09, 1.50, 1.001, 9999.991, 10000] LOOP
        BEGIN
            UPDATE cart_recipe_items SET servings = amount WHERE id = item;
            RAISE EXCEPTION 'cart accepted % servings', amount;
        EXCEPTION WHEN check_violation THEN NULL;
        END;
        BEGIN
            PERFORM pg_temp.queue_cook(job, amount);
            RAISE EXCEPTION 'queued cook accepted % servings', amount;
        EXCEPTION WHEN check_violation THEN NULL;
        END;
    END LOOP;
END $$;


-- Optional Planner export supplied by recipe-dbml-test. Exercise the storage boundary only.
\if :{?planner_cooks}
BEGIN;
CREATE TEMP TABLE allocated AS
SELECT * FROM jsonb_to_recordset(:'planner_cooks'::jsonb) AS a(
    id uuid, plan_id uuid, family uuid, revision bigint, recipe_id uuid, recipe_version bigint, variant_id uuid, selection jsonb, requested_servings integer
);
INSERT INTO cart_import_jobs(id,user_id,client_generated_id,request_hash,from_date,to_date,status,created_at)
VALUES (gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),'plan-export','2026-01-01','2026-01-09','PENDING',now());
INSERT INTO cart_import_job_plans
SELECT DISTINCT j.id,a.plan_id,a.revision FROM allocated a CROSS JOIN cart_import_jobs j WHERE request_hash='plan-export';
INSERT INTO cart_import_job_cooks
SELECT j.job_id,a.plan_id,a.family,a.id,a.recipe_id,a.recipe_version,a.variant_id,a.selection,
       '{"lines":[{"group":"base","grams":120},{"group":"filling","grams":160},{"group":"sauce","grams":50}]}',
       a.requested_servings
FROM allocated a JOIN cart_import_job_plans j ON j.plan_id=a.plan_id;
COMMIT;

-- A repeated acceptance must not enqueue the same client job or change the stored input.
\connect -
SET plpgsql.check_asserts = on;
DO $$
DECLARE
    job cart_import_jobs%ROWTYPE;
    first_cook cart_import_job_cooks%ROWTYPE;
    cart uuid := gen_random_uuid();
BEGIN
    SELECT * INTO STRICT job FROM cart_import_jobs WHERE request_hash='plan-export';
    INSERT INTO cart_import_jobs(id,user_id,client_generated_id,request_hash,from_date,to_date,status,created_at)
    VALUES(gen_random_uuid(),job.user_id,job.client_generated_id,job.request_hash,
           job.from_date,job.to_date,'PENDING',now()) ON CONFLICT (user_id,client_generated_id) DO NOTHING;
    ASSERT NOT FOUND;
    ASSERT (SELECT count(*)=2 AND sum(plan_revision)=3 FROM cart_import_job_plans WHERE job_id=job.id);
    ASSERT (SELECT count(*)=2 AND count(DISTINCT planned_cook_id)=2 AND count(DISTINCT recipe_id)=1
        AND sum(servings)=5 FROM cart_import_job_cooks WHERE job_id=job.id);
    SELECT * INTO STRICT first_cook FROM cart_import_job_cooks WHERE job_id=job.id AND servings=4;
    ASSERT first_cook.selection = (SELECT selection FROM cart_import_job_cooks
        WHERE job_id='00000000-0000-0000-0000-000000000001' AND planned_cook_id=first_cook.planned_cook_id);
    INSERT INTO carts VALUES(cart,job.user_id,now(),now());
    INSERT INTO cart_recipe_items
    SELECT gen_random_uuid(),cart,recipe_id,recipe_version,variant_id,selection,planned_cook_id,purchase_family_id,
        '[]','pinned',servings,now(),now() FROM cart_import_job_cooks WHERE job_id=job.id;
    -- A second request with an overlapping date or a successor cannot overwrite that family.
    INSERT INTO cart_recipe_items
    SELECT gen_random_uuid(),cart,recipe_id,recipe_version,variant_id,selection,planned_cook_id,purchase_family_id,
        '[]','duplicate',servings,now(),now() FROM cart_import_job_cooks WHERE job_id=job.id
    ON CONFLICT (cart_id,planned_cook_id) DO NOTHING;
    ASSERT NOT FOUND;
    INSERT INTO cart_recipe_items VALUES(gen_random_uuid(),cart,first_cook.recipe_id,first_cook.recipe_version,
        first_cook.variant_id,first_cook.selection,gen_random_uuid(),first_cook.purchase_family_id,
        '[]','replacement',3,now(),now()) ON CONFLICT (cart_id,purchase_family_id) DO NOTHING;
    ASSERT NOT FOUND;
    UPDATE cart_recipe_items SET available_group_ids='["filling"]'
        WHERE cart_id=cart AND planned_cook_id=first_cook.planned_cook_id;
    ASSERT (SELECT sum((line->>'grams')::int)=170 FROM cart_recipe_items i
        CROSS JOIN jsonb_array_elements(first_cook.purchase_snapshot->'lines') line
        WHERE i.cart_id=cart AND i.planned_cook_id=first_cook.planned_cook_id
          AND NOT jsonb_exists(i.available_group_ids,line->>'group'));
    ASSERT (SELECT count(*)=2 AND sum(servings)=5 AND bool_and(recipe_version=2) FROM cart_recipe_items WHERE cart_id=cart);
    ASSERT (SELECT jsonb_array_length(purchase_snapshot->'lines')=3 FROM cart_import_job_cooks
        WHERE job_id=job.id AND planned_cook_id=first_cook.planned_cook_id);
END $$;
\endif
