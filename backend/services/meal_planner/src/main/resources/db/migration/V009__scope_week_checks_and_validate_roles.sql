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
     (c.status='PLANNED' AND coalesce(sum(i.planned_amount),0)<>c.expected_yield) OR
     (c.status IN ('SUPERSEDED','REMOVED') AND count(i.plan_item_id)>0))
 THEN RAISE EXCEPTION 'invalid allocation' USING ERRCODE='23514'; END IF;
 IF current_plan.revision=1 AND EXISTS (SELECT FROM planned_cooks WHERE account_id=owner_id AND plan_id=pid
     GROUP BY recipe_id HAVING count(*)>1)
 THEN RAISE EXCEPTION 'independent automatic duplicate' USING ERRCODE='23514'; END IF;
 RETURN NULL;
END $$;

-- Reassert the intended policies before recording their signature, including WITH CHECK and roles.
ALTER POLICY planner_account_insert ON planner_accounts TO PUBLIC WITH CHECK
 (NOT EXISTS (SELECT FROM account_tombstones a WHERE a.account_id=planner_accounts.account_id));
ALTER POLICY planner_account_erase ON planner_accounts TO PUBLIC USING
 (EXISTS (SELECT FROM account_tombstones a WHERE a.account_id=planner_accounts.account_id));
ALTER POLICY planner_account_read ON planner_accounts TO PUBLIC USING (true);
ALTER POLICY planner_account_change ON planner_accounts TO PUBLIC USING (true) WITH CHECK (true);
CREATE FUNCTION planner_policy_signature() RETURNS text LANGUAGE sql STABLE
 SET search_path = pg_catalog, public, pg_temp AS $$
 SELECT md5(string_agg(jsonb_build_array(polname,polcmd,polroles,polpermissive,
       pg_get_expr(polqual,polrelid),pg_get_expr(polwithcheck,polrelid))::text,',' ORDER BY polname))
 FROM pg_policy WHERE polrelid='public.planner_accounts'::regclass
$$;
REVOKE ALL ON FUNCTION planner_policy_signature() FROM PUBLIC;
DO $$
BEGIN
 EXECUTE format('CREATE FUNCTION planner_expected_policy() RETURNS text LANGUAGE sql IMMUTABLE AS %L',
     'SELECT '||quote_literal(planner_policy_signature())||'::text');
END $$;
REVOKE ALL ON FUNCTION planner_expected_policy() FROM PUBLIC;

CREATE OR REPLACE FUNCTION meal_planner_privileges_ok(principal name) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp AS $$
 SELECT public.meal_planner_table_grants_ok(principal)
 AND NOT has_database_privilege(principal,current_database(),'CREATE')
 AND has_function_privilege(principal,'public.observe_meal_planner_delivery(text,bigint,bigint,timestamptz,boolean)','EXECUTE')
 AND has_function_privilege(principal,'public.meal_planner_erased(uuid)','EXECUTE')
 AND NOT has_function_privilege(principal,'public.meal_planner_table_grants_ok(name)','EXECUTE')
 AND NOT EXISTS (SELECT FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(d.defaclacl) a
    WHERE d.defaclobjtype='r' AND d.defaclnamespace IN (0,'public'::regnamespace)
      AND a.grantee IN (0,principal::regrole::oid))
 AND EXISTS (SELECT FROM pg_class WHERE oid='public.planner_accounts'::regclass
             AND relrowsecurity AND NOT relforcerowsecurity)
 AND (SELECT count(*)=4 FROM pg_policy WHERE polrelid='public.planner_accounts'::regclass)
 AND public.planner_policy_signature()=public.planner_expected_policy()
 AND EXISTS(SELECT FROM pg_proc WHERE oid='public.meal_planner_erased(uuid)'::regprocedure
            AND prosecdef AND proowner=(SELECT relowner FROM pg_class WHERE oid='public.planner_accounts'::regclass));
$$;
