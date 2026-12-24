#!/usr/bin/env bash
# PostgreSQL connection settings, including credentials, come from libpq.
set -euo pipefail
if [[ $# != 1 || ( $1 != true && $1 != false ) ]]; then
  echo 'usage: set-domain-policy.sh true|false' >&2
  exit 2
fi
psql -X --no-password --set=ON_ERROR_STOP=1 --set=restricted="$1" <<'SQL'
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '10s';
UPDATE public.identity_runtime_config
SET russian_domains_only = :'restricted'::boolean
WHERE singleton
RETURNING russian_domains_only AS applied
\gset
COMMIT;
\echo russian_domains_only = :applied
SQL
