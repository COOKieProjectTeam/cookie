\getenv runtime PLANNER_RUNTIME
\getenv migrator PLANNER_MIGRATOR
CREATE ROLE meal_planner_owner NOLOGIN;
CREATE ROLE meal_planner_migrator LOGIN PASSWORD :'migrator' IN ROLE meal_planner_owner;
CREATE ROLE meal_planner_app LOGIN PASSWORD :'runtime';
CREATE ROLE meal_planner_recovery NOLOGIN;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
ALTER SCHEMA public OWNER TO meal_planner_owner;
ALTER ROLE meal_planner_migrator IN DATABASE meal_planner SET role = 'meal_planner_owner';
