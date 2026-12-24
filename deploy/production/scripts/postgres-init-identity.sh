#!/bin/sh
set -eu

if ! grep -q . /run/secrets/postgres-identity-password ||
   ! grep -q . /run/secrets/postgres-identity-migration-password; then
  echo "Identity database passwords must not be empty" >&2
  exit 1
fi

psql --no-psqlrc \
  --username "${POSTGRES_USER}" \
  --dbname "${POSTGRES_DB}" \
  --set=ON_ERROR_STOP=1 <<'SQL'
\set identity_password `cat /run/secrets/postgres-identity-password`
\set migration_password `cat /run/secrets/postgres-identity-migration-password`
BEGIN;

CREATE ROLE identity_migrator
  LOGIN PASSWORD :'migration_password'
  NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION;
CREATE ROLE identity_app
  LOGIN PASSWORD :'identity_password'
  NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION;

ALTER DATABASE identity OWNER TO identity_migrator;
ALTER SCHEMA public OWNER TO identity_migrator;
REVOKE ALL ON DATABASE identity FROM PUBLIC;
REVOKE ALL ON SCHEMA public FROM PUBLIC;

-- V008 grants only the table and column privileges needed by the runtime.
GRANT CONNECT ON DATABASE identity TO identity_app;
GRANT USAGE ON SCHEMA public TO identity_app;

COMMIT;
SQL
