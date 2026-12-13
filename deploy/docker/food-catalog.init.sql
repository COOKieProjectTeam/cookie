\set ON_ERROR_STOP 1
SELECT 'CREATE ROLE food_catalog_runtime LOGIN PASSWORD ''catalog-local'''
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname='food_catalog_runtime') \gexec
SELECT 'CREATE ROLE food_catalog_maintenance NOLOGIN'
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname='food_catalog_maintenance') \gexec
\i /ops/runtime-grants.sql
