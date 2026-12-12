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
    OR has_any_column_privilege(r,'account_tombstones','UPDATE')
    OR has_table_privilege(r,'editorial_audit','UPDATE,DELETE,TRUNCATE')
    OR has_table_privilege(r,'inbox_events','UPDATE,DELETE,TRUNCATE')
    OR (r='recipe_app' AND has_any_column_privilege(r,'operator_principals','SELECT'))
    OR (r<>'recipe_provisioner' AND has_any_column_privilege(r,'operator_principals','UPDATE'))
    OR EXISTS(SELECT FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(d.defaclacl) a
       WHERE d.defaclobjtype='r' AND a.grantee IN (0,r::regrole::oid))
    OR EXISTS(SELECT FROM pg_auth_members WHERE member=r::regrole)
  THEN RAISE EXCEPTION 'Unsafe runtime privileges for %',r; END IF;
 END LOOP;
END $$;
