\set ON_ERROR_STOP 1
BEGIN;
SELECT 'CREATE ROLE nutrition_runtime LOGIN PASSWORD ''runtime-local'''
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname='nutrition_runtime') \gexec
SELECT 'CREATE ROLE nutrition_progress_capture LOGIN PASSWORD ''capture-local'''
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname='nutrition_progress_capture') \gexec
SELECT 'CREATE ROLE nutrition_progress_replication LOGIN REPLICATION PASSWORD ''replication-local'''
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname='nutrition_progress_replication') \gexec
\i /ops/runtime-grants.sql
COMMIT;
\i /ops/progress-capture.sql
