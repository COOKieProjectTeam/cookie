-- Run atomically as schema owner after migrations, for a separate non-owner LOGIN.
-- Refuse inherited/default privileges rather than silently sanitizing unrelated roles.
DO $$
BEGIN
 IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname='nutrition_runtime'
     AND (NOT rolcanlogin OR rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls))
 OR EXISTS (SELECT 1 FROM pg_class WHERE relowner='nutrition_runtime'::regrole)
 OR EXISTS (SELECT 1 FROM pg_namespace WHERE nspowner='nutrition_runtime'::regrole)
 OR EXISTS (SELECT 1 FROM pg_database WHERE datname=current_database() AND datdba='nutrition_runtime'::regrole)
 OR has_database_privilege('nutrition_runtime',current_database(),'CREATE')
 OR EXISTS (SELECT 1 FROM pg_auth_members WHERE member='nutrition_runtime'::regrole)
 OR EXISTS (SELECT 1 FROM pg_default_acl d, LATERAL aclexplode(d.defaclacl) a
     WHERE a.grantee IN (0, 'nutrition_runtime'::regrole::oid)) THEN
   RAISE EXCEPTION 'nutrition_runtime requires an unprivileged non-owner role without memberships or PUBLIC/runtime default grants';
 END IF;
END $$;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO nutrition_runtime;
REVOKE ALL ON ALL TABLES IN SCHEMA public FROM nutrition_runtime;
GRANT SELECT, INSERT, DELETE ON meals, saved_dishes, water_entries, day_versions, outbox_events TO nutrition_runtime;
GRANT UPDATE(local_date,version,document) ON meals, water_entries TO nutrition_runtime;
GRANT UPDATE(version,document) ON saved_dishes TO nutrition_runtime;
GRANT UPDATE(version) ON day_versions TO nutrition_runtime;
GRANT UPDATE(available_at,claim_id,claimed_until,published_at,attempts) ON outbox_events TO nutrition_runtime;
GRANT SELECT, INSERT ON account_tombstones, inbox_events, rejected_events TO nutrition_runtime;
GRANT SELECT, DELETE ON progress_source_accounts TO nutrition_runtime;
GRANT INSERT(user_id,latest_seq) ON progress_source_accounts TO nutrition_runtime;
GRANT UPDATE(latest_seq,admission_boundary) ON progress_source_accounts TO nutrition_runtime;
GRANT SELECT, INSERT ON progress_source_facts, progress_commit_markers TO nutrition_runtime;
GRANT SELECT ON progress_source_commits, progress_source_cuts TO nutrition_runtime;
ALTER TABLE progress_source_accounts ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS progress_runtime_read ON progress_source_accounts;
DROP POLICY IF EXISTS progress_runtime_insert ON progress_source_accounts;
DROP POLICY IF EXISTS progress_runtime_update ON progress_source_accounts;
DROP POLICY IF EXISTS progress_runtime_delete ON progress_source_accounts;
-- Reject additional permissive write policies that would OR away the tombstone guards.
DO $$
BEGIN
 IF EXISTS (SELECT 1 FROM pg_policy
            WHERE polrelid='public.progress_source_accounts'::regclass
              AND polpermissive AND polcmd IN ('*','a','d')
              AND polroles && ARRAY[0::oid,'nutrition_runtime'::regrole::oid]) THEN
   RAISE EXCEPTION 'Conflicting progress journal write policy';
 END IF;
END $$;
CREATE POLICY progress_runtime_read ON progress_source_accounts FOR SELECT TO nutrition_runtime USING (true);
CREATE POLICY progress_runtime_insert ON progress_source_accounts FOR INSERT TO nutrition_runtime
 WITH CHECK (NOT EXISTS (SELECT 1 FROM account_tombstones AS t WHERE t.user_id=progress_source_accounts.user_id));
CREATE POLICY progress_runtime_update ON progress_source_accounts FOR UPDATE TO nutrition_runtime USING (true) WITH CHECK (true);
CREATE POLICY progress_runtime_delete ON progress_source_accounts FOR DELETE TO nutrition_runtime
 USING (EXISTS (SELECT 1 FROM account_tombstones AS t WHERE t.user_id=progress_source_accounts.user_id));
DO $$
DECLARE relation record; permission text; allowed_columns text[];
BEGIN
 IF has_schema_privilege('nutrition_runtime','public','CREATE') THEN
   RAISE EXCEPTION 'nutrition_runtime must not own or create in the service schema';
 END IF;
 FOR relation IN SELECT oid,relname FROM pg_class WHERE relnamespace='public'::regnamespace AND relkind IN ('r','p') LOOP
   -- PUBLIC would also authorize other schema users, including the WAL capture role.
   IF EXISTS (SELECT 1 FROM pg_class c, LATERAL aclexplode(c.relacl) acl
              WHERE c.oid=relation.oid AND acl.grantee=0)
      OR EXISTS (SELECT 1 FROM pg_attribute att, LATERAL aclexplode(att.attacl) acl
                 WHERE att.attrelid=relation.oid AND NOT att.attisdropped AND acl.grantee=0) THEN
     RAISE EXCEPTION 'Unexpected PUBLIC access to %',relation.relname;
   END IF;
   FOREACH permission IN ARRAY ARRAY['SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER','MAINTAIN'] LOOP
     IF (has_table_privilege('nutrition_runtime',relation.oid,permission)
       OR CASE WHEN permission IN ('SELECT','INSERT','UPDATE','REFERENCES')
          THEN has_any_column_privilege('nutrition_runtime',relation.oid,permission) ELSE false END)
       AND NOT (relation.relname IN ('meals','saved_dishes','water_entries','day_versions','outbox_events') AND permission IN ('SELECT','INSERT','DELETE'))
       AND NOT (relation.relname IN ('account_tombstones','inbox_events','rejected_events') AND permission IN ('SELECT','INSERT')) THEN
       IF relation.relname = 'progress_source_accounts' AND permission IN ('SELECT','DELETE') THEN CONTINUE; END IF;
       IF permission IN ('INSERT','UPDATE') THEN
         allowed_columns := CASE
           WHEN relation.relname='progress_source_accounts' AND permission='INSERT' THEN ARRAY['user_id','latest_seq']
           WHEN permission='INSERT' THEN ARRAY[]::text[]
           WHEN relation.relname='progress_source_accounts' THEN ARRAY['latest_seq','admission_boundary']
           WHEN relation.relname IN ('meals','water_entries') THEN ARRAY['local_date','version','document']
           WHEN relation.relname='saved_dishes' THEN ARRAY['version','document']
           WHEN relation.relname='day_versions' THEN ARRAY['version']
           WHEN relation.relname='outbox_events' THEN ARRAY['available_at','claim_id','claimed_until','published_at','attempts']
           ELSE ARRAY[]::text[]
         END;
         IF NOT has_table_privilege('nutrition_runtime',relation.oid,permission)
           AND NOT EXISTS (SELECT 1 FROM pg_attribute att
             WHERE att.attrelid=relation.oid AND att.attnum>0 AND NOT att.attisdropped
               AND NOT (att.attname = ANY(allowed_columns))
               AND has_column_privilege('nutrition_runtime',relation.oid,att.attnum,permission))
         THEN CONTINUE; END IF;
       END IF;
       IF relation.relname IN ('progress_source_facts','progress_commit_markers') AND permission IN ('SELECT','INSERT')
          OR relation.relname IN ('progress_source_commits','progress_source_cuts') AND permission='SELECT' THEN CONTINUE; END IF;
       RAISE EXCEPTION 'Unsafe effective runtime privilege % on %',permission,relation.relname;
     END IF;
   END LOOP;
 END LOOP;
END $$;
