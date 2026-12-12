-- Run with psql against a disposable database initialized from shopping.dbml.
\set ON_ERROR_STOP on

BEGIN;
INSERT INTO cart_import_jobs
    (id, user_id, client_generated_id, request_hash, meal_plan_id, from_date, to_date, status, created_at)
VALUES
    ('00000000-0000-0000-0000-000000000001', gen_random_uuid(), gen_random_uuid(), 'fixture',
     gen_random_uuid(), DATE '2026-01-01', DATE '2026-01-02', 'PENDING', now());

INSERT INTO cart_import_job_cooks
    (job_id, planned_cook_id, recipe_id, recipe_version, variant_id, selection, purchase_snapshot, servings)
VALUES
    ('00000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000002',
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
        (job_id, planned_cook_id, recipe_id, recipe_version, variant_id, selection, purchase_snapshot, servings)
    VALUES (job, gen_random_uuid(), gen_random_uuid(), 1, gen_random_uuid(), '{}', '{}', amount);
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
