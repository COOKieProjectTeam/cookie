-- Keep the session observed on reserve, including a deliberate NULL before a cook starts.
ALTER TABLE diary_reservations ADD COLUMN reserved_session_id uuid;
ALTER FUNCTION meal_planner_erased(uuid) SECURITY DEFINER;
ALTER FUNCTION meal_planner_erased(uuid) SET search_path = pg_catalog, public, pg_temp;
ALTER FUNCTION meal_planner_erased(uuid) SET row_security = off;

ALTER FUNCTION meal_planner_privileges_ok(name) RENAME TO meal_planner_table_grants_ok;
REVOKE EXECUTE ON FUNCTION meal_planner_table_grants_ok(name) FROM meal_planner_app;
CREATE FUNCTION meal_planner_privileges_ok(principal name) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp AS $$
 SELECT public.meal_planner_table_grants_ok(principal)
 AND EXISTS (SELECT FROM pg_class WHERE oid='public.planner_accounts'::regclass
             AND relrowsecurity AND NOT relforcerowsecurity)
 AND (SELECT count(*)=4 AND count(*) FILTER(WHERE polname='planner_account_read'
       AND polcmd='r' AND pg_get_expr(polqual,polrelid)='true')=1
       AND count(*) FILTER(WHERE polname='planner_account_erase' AND polcmd='d'
         AND pg_get_expr(polqual,polrelid) LIKE '%account_tombstones%')=1
      FROM pg_policy WHERE polrelid='public.planner_accounts'::regclass)
 AND EXISTS(SELECT FROM pg_proc WHERE oid='public.meal_planner_erased(uuid)'::regprocedure
            AND prosecdef AND proowner=(SELECT relowner FROM pg_class WHERE oid='public.planner_accounts'::regclass));
$$;
REVOKE ALL ON FUNCTION meal_planner_privileges_ok(name) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION meal_planner_privileges_ok(name) TO meal_planner_app;
