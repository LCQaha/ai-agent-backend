#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
docker volume create "${BEAUTY_PG_VOLUME:-beauty-pgdata}" >/dev/null
db=(docker compose -f compose.yml)
"${db[@]}" up -d --wait postgres
# The application creates the kb_* tables and triggers. Only the administrator enables pgvector.
# The password travels over stdin/environment inside the container and never enters a process argument.
"${db[@]}" exec -T -u postgres postgres sh -ec '
  export APP_PASSWORD="$(cat /run/secrets/KB_DB_PASSWORD)"
  exec psql -X -U postgres -d rag_db -v ON_ERROR_STOP=1
' <<'SQL'
\getenv app_password APP_PASSWORD
BEGIN;
SELECT pg_advisory_xact_lock(610244, 10);
CREATE EXTENSION IF NOT EXISTS vector;
SELECT format('CREATE ROLE kb_uploader LOGIN PASSWORD %L', :'app_password')
  WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'kb_uploader') \gexec
GRANT CONNECT ON DATABASE rag_db TO kb_uploader;
GRANT USAGE, CREATE ON SCHEMA public TO kb_uploader;
COMMIT;
SQL
"${db[@]}" exec -T -u postgres postgres sh -ec '
  export PGPASSWORD="$(cat /run/secrets/KB_DB_PASSWORD)"
  exec psql -X -h 127.0.0.1 -U kb_uploader -d rag_db -v ON_ERROR_STOP=1 -c "SELECT vector_dims(ARRAY[1,2,3]::vector);"
'
