-- Run after Flyway as provisioning administrator.
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO meal_planner_app;
DO $$
BEGIN
 IF NOT public.meal_planner_privileges_ok('meal_planner_app') THEN
   RAISE EXCEPTION 'Unexpected meal_planner_app grants';
 END IF;
END $$;
