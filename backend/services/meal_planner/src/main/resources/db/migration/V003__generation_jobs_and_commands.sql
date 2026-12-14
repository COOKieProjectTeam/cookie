CREATE TABLE generation_jobs (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE, job_id uuid PRIMARY KEY,
 cycle_id uuid NOT NULL, week_index integer NOT NULL CHECK(week_index>=0), week_start date NOT NULL,
 kind text NOT NULL CHECK(kind IN ('INITIAL','NEXT_WEEK','RECOVERY','REGENERATE')),
 state text NOT NULL DEFAULT 'PENDING' CHECK(state IN ('PENDING','RUNNING','COMPLETED','FAILED')),
 phase text NOT NULL DEFAULT 'CONTEXT' CHECK(phase IN ('CONTEXT','CANDIDATES','SEARCH','RESOLVE','VALIDATE','PUBLISH')),
 grant_id uuid NOT NULL, grant_revision bigint NOT NULL CHECK(grant_revision>0),
 algorithm_version text NOT NULL, seed bigint NOT NULL,
 source_plan_id uuid, source_revision bigint CHECK(source_revision>0),
 attempt_number integer NOT NULL DEFAULT 0, fencing_token bigint NOT NULL DEFAULT 0,
 lease_until timestamptz, heartbeat_at timestamptz, next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 created_at timestamptz NOT NULL DEFAULT clock_timestamp(), completed_at timestamptz, error_code text,
 retryable boolean NOT NULL DEFAULT false, result_plan_id uuid, result_revision bigint, notify_ready boolean NOT NULL DEFAULT false,
 UNIQUE(account_id,job_id),
 FOREIGN KEY(account_id,cycle_id) REFERENCES planning_cycles(account_id,cycle_id),
 FOREIGN KEY(account_id,source_plan_id,source_revision) REFERENCES plan_revisions,
 FOREIGN KEY(account_id,result_plan_id,result_revision) REFERENCES plan_revisions,
 CHECK((source_plan_id IS NULL)=(source_revision IS NULL)),
 CHECK((source_plan_id IS NOT NULL)=(kind='REGENERATE')),
 CHECK((state='RUNNING')=(lease_until IS NOT NULL)),
 CHECK((state='COMPLETED')=(result_plan_id IS NOT NULL)),
 CHECK((result_plan_id IS NULL)=(result_revision IS NULL))
);
CREATE INDEX account_jobs ON generation_jobs(account_id,week_start,created_at);
CREATE UNIQUE INDEX one_pending_week ON generation_jobs(account_id,cycle_id,week_index) WHERE state IN ('PENDING','RUNNING');
CREATE INDEX runnable ON generation_jobs(next_attempt_at,created_at) WHERE state='PENDING';
CREATE INDEX expired ON generation_jobs(lease_until) WHERE state='RUNNING';
CREATE TABLE generation_inputs (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE, job_id uuid NOT NULL,
 fencing_token bigint NOT NULL, context_digest text NOT NULL, recipe_revision text NOT NULL,
 schema_version integer NOT NULL, context jsonb NOT NULL, candidates jsonb NOT NULL,
 PRIMARY KEY(account_id,job_id,fencing_token), FOREIGN KEY(account_id,job_id) REFERENCES generation_jobs(account_id,job_id)
);
CREATE TABLE planner_commands (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE,
 idempotency_key uuid NOT NULL CHECK(substring(idempotency_key::text,15,1)='4' AND substring(idempotency_key::text,20,1) IN ('8','9','a','b')),
 operation text NOT NULL, request_hash text NOT NULL, result jsonb NOT NULL,
 created_at timestamptz NOT NULL DEFAULT clock_timestamp(), PRIMARY KEY(account_id,idempotency_key)
);
GRANT SELECT,INSERT ON generation_jobs,generation_inputs,planner_commands TO meal_planner_app;
GRANT UPDATE(state,phase,attempt_number,fencing_token,lease_until,heartbeat_at,next_attempt_at,completed_at,error_code,
 retryable,result_plan_id,result_revision,notify_ready) ON generation_jobs TO meal_planner_app;

-- Effective grants, including inherited rights. Unknown tables fail closed until the manifest is updated.
CREATE TABLE planner_privileges (
 relation name PRIMARY KEY, rights text NOT NULL, mutable text[] NOT NULL DEFAULT '{}'
);
INSERT INTO planner_privileges(relation,rights,mutable) VALUES
 ('planner_privileges','','{}'),('flyway_schema_history','','{}'),
 ('planner_accounts','sid','{state_version}'),('subscription_periods','siu','{}'),('planning_cycles','siu','{}'),
 ('account_tombstones','si','{}'),('inbox_events','si','{}'),('message_quarantine','si','{}'),
 ('meal_planner_delivery_guard','s','{}'),('plans','si','{status,revision}'),('plan_revisions','si','{}'),
 ('plan_days','si','{kind,targets}'),('active_plan_dates','sid','{}'),('planned_cooks','si','{status,version}'),
 ('plan_items','si','{active,version}'),('plan_week_settings','si','{version,settings}'),
 ('generation_jobs','si','{state,phase,attempt_number,fencing_token,lease_until,heartbeat_at,next_attempt_at,completed_at,error_code,retryable,result_plan_id,result_revision,notify_ready}'),
 ('generation_inputs','si','{}'),('planner_commands','si','{}');
CREATE FUNCTION meal_planner_privileges_ok(principal name) RETURNS boolean
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp AS $$
 SELECT principal='meal_planner_app'
 AND NOT has_schema_privilege(principal,'public','CREATE')
 AND NOT EXISTS(SELECT FROM pg_roles WHERE rolname=principal AND
    (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls))
 AND NOT EXISTS(SELECT FROM pg_auth_members WHERE member=principal::regrole)
 AND NOT EXISTS(SELECT FROM planner_privileges WHERE to_regclass('public.'||relation) IS NULL)
 AND NOT EXISTS(
 SELECT FROM pg_class c LEFT JOIN planner_privileges p ON p.relation=c.relname
 WHERE c.relnamespace='public'::regnamespace AND c.relkind IN ('r','p','v','m') AND
  (p.relation IS NULL OR c.relowner=principal::regrole OR
   has_table_privilege(principal,c.oid,'TRUNCATE,TRIGGER,REFERENCES,MAINTAIN') OR
   has_table_privilege(principal,c.oid,'SELECT')<>(position('s' IN p.rights)>0) OR
   has_table_privilege(principal,c.oid,'INSERT')<>(position('i' IN p.rights)>0) OR
   has_table_privilege(principal,c.oid,'DELETE')<>(position('d' IN p.rights)>0) OR
   has_table_privilege(principal,c.oid,'UPDATE')<>(position('u' IN p.rights)>0) OR
   EXISTS(SELECT FROM pg_attribute a WHERE a.attrelid=c.oid AND a.attnum>0 AND NOT a.attisdropped AND (
    has_column_privilege(principal,c.oid,a.attnum,'SELECT')<>(position('s' IN p.rights)>0) OR
    has_column_privilege(principal,c.oid,a.attnum,'INSERT')<>(position('i' IN p.rights)>0) OR
    has_column_privilege(principal,c.oid,a.attnum,'REFERENCES') OR
    has_column_privilege(principal,c.oid,a.attnum,'UPDATE')<>(position('u' IN p.rights)>0 OR a.attname=ANY(p.mutable))
   )))
 );
$$;
REVOKE ALL ON FUNCTION meal_planner_privileges_ok(name) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION meal_planner_privileges_ok(name) TO meal_planner_app;
