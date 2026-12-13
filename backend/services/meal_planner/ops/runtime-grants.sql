-- Run after Flyway as provisioning administrator.
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO meal_planner_app;
DO $$
BEGIN
 IF NOT public.meal_planner_privileges_ok('meal_planner_app') THEN
   RAISE EXCEPTION 'Unexpected meal_planner_app grants';
 END IF;
END $$;

-- Grant membership to an operator only while reconciling verified deletion history.
GRANT USAGE ON SCHEMA public TO meal_planner_recovery;
GRANT SELECT, UPDATE(generation, verified_through, checked_at, blocked)
 ON public.meal_planner_delivery_guard TO meal_planner_recovery;
GRANT SELECT ON public.message_quarantine TO meal_planner_recovery;
