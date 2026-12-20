-- Run atomically as schema owner after migrations, for a separate non-owner LOGIN.
-- Refuse inherited/default privileges rather than silently sanitizing unrelated roles.
DO $$
BEGIN
 IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname='food_catalog_runtime'
     AND (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls))
 OR EXISTS (SELECT 1 FROM pg_class WHERE relowner='food_catalog_runtime'::regrole)
 OR EXISTS (SELECT 1 FROM pg_namespace WHERE nspowner='food_catalog_runtime'::regrole)
 OR EXISTS (SELECT 1 FROM pg_database WHERE datname=current_database() AND datdba='food_catalog_runtime'::regrole)
 OR EXISTS (SELECT 1 FROM pg_auth_members WHERE member='food_catalog_runtime'::regrole)
 OR EXISTS (SELECT 1 FROM pg_default_acl d, LATERAL aclexplode(d.defaclacl) a
     WHERE a.grantee IN (0, 'food_catalog_runtime'::regrole::oid)) THEN
   RAISE EXCEPTION 'food_catalog_runtime requires an unprivileged non-owner role without memberships or PUBLIC/runtime default grants';
 END IF;
END $$;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO food_catalog_runtime;
REVOKE ALL ON ALL TABLES IN SCHEMA public FROM food_catalog_runtime;
REVOKE ALL ON SCHEMA public FROM food_catalog_runtime;
GRANT USAGE ON SCHEMA public TO food_catalog_runtime, food_catalog_maintenance;
GRANT SELECT, INSERT ON account_tombstones,inbox_events,message_quarantine TO food_catalog_runtime;
GRANT SELECT, DELETE ON inbox_events,message_quarantine TO food_catalog_maintenance;
DO $$
DECLARE t text; ts text;
BEGIN
 EXECUTE format('REVOKE CREATE,TEMP ON DATABASE %I FROM PUBLIC,food_catalog_runtime',current_database());
 FOREACH t IN ARRAY ARRAY['inbox_events','message_quarantine'] LOOP
   ts := CASE t WHEN 'inbox_events' THEN 'processed_at' ELSE 'recorded_at' END;
   EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY',t);
   EXECUTE format('DROP POLICY IF EXISTS runtime ON %I',t);
   EXECUTE format('CREATE POLICY runtime ON %I TO food_catalog_runtime USING (true) WITH CHECK (true)',t);
   EXECUTE format('DROP POLICY IF EXISTS cleanup ON %I',t);
   EXECUTE format('CREATE POLICY cleanup ON %I TO food_catalog_maintenance USING (%I < now()-interval ''30 days'')',t,ts);
 END LOOP;
END $$;

DO $$
DECLARE relation record; permission text;
BEGIN
 IF has_schema_privilege('food_catalog_runtime','public','CREATE') THEN
   RAISE EXCEPTION 'food_catalog_runtime must not own or create in the service schema';
 END IF;
 FOR relation IN SELECT oid,relname FROM pg_class WHERE relnamespace='public'::regnamespace AND relkind IN ('r','p') LOOP
   FOREACH permission IN ARRAY ARRAY['SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER'] LOOP
     IF (has_table_privilege('food_catalog_runtime',relation.oid,permission)
       OR CASE WHEN permission IN ('SELECT','INSERT','UPDATE','REFERENCES')
          THEN has_any_column_privilege('food_catalog_runtime',relation.oid,permission) ELSE false END)
 THEN
       IF relation.relname IN ('account_tombstones','inbox_events','message_quarantine')
           AND permission IN ('SELECT','INSERT') THEN CONTINUE; END IF;
       RAISE EXCEPTION 'Unsafe runtime privilege % on %',permission,relation.relname;
     END IF;
   END LOOP;
 END LOOP;
END $$;
