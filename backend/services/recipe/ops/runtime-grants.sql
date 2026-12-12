-- Run as schema owner after Flyway. Fail on effective privilege drift.
DO $$
DECLARE r text;
BEGIN
 FOREACH r IN ARRAY ARRAY['recipe_app','recipe_operator','recipe_provisioner'] LOOP
  IF EXISTS(SELECT FROM pg_roles WHERE rolname=r AND
    (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls))
    OR has_schema_privilege(r,'public','CREATE')
    OR has_database_privilege(r,current_database(),'CREATE')
    OR has_table_privilege(r,'flyway_schema_history','INSERT,UPDATE,DELETE,TRUNCATE')
    OR has_table_privilege(r,'account_tombstones','UPDATE,DELETE,TRUNCATE')
    OR EXISTS(SELECT FROM pg_auth_members WHERE member=r::regrole)
  THEN RAISE EXCEPTION 'Unsafe runtime privileges for %',r; END IF;
 END LOOP;
END $$;
