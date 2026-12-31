#!/bin/sh
# ============================================================
# Idempotent PostgreSQL schema/seed/index bootstrap for existing data volumes.
# ------------------------------------------------------------
# New volume: docker-entrypoint-initdb.d runs docker/postgres/init/01..04 automatically.
# Existing volume (e.g. already contains harness_vector_index from the pgvector-only era):
# run this script to create/upgrade all business truth tables + seeds + vector index
# without dropping any table/row.
#
# Usage (inside postgres container, or any host with psql):
#   POSTGRES_HOST=postgres POSTGRES_PORT=5432 POSTGRES_USER=postgres \
#   POSTGRES_PASSWORD=*** POSTGRES_DB=uct8086_ai \
#   INIT_DIR=/docker-entrypoint-initdb.d sh /path/to/docker/postgres/migrate.sh
#
# Local docker example:
#   docker exec java-harness-postgres sh /docker-entrypoint-initdb.d/../migrate.sh
#   (or docker cp docker/postgres/migrate.sh java-harness-postgres:/tmp/migrate.sh && \
#    docker exec -e INIT_DIR=/docker-entrypoint-initdb.d java-harness-postgres sh /tmp/migrate.sh)
# ============================================================
set -eu

PG_HOST="${POSTGRES_HOST:-${PGHOST:-postgres}}"
PG_PORT="${POSTGRES_PORT:-${PGPORT:-5432}}"
PG_USER="${POSTGRES_USER:-${PGUSER:-postgres}}"
PG_DB="${POSTGRES_DB:-${PGDATABASE:-uct8086_ai}}"
INIT_DIR="${INIT_DIR:-/docker-entrypoint-initdb.d}"

if [ -z "${POSTGRES_PASSWORD:-${PGPASSWORD:-}}" ]; then
    echo "[pg-migrate] ERROR: POSTGRES_PASSWORD/PGPASSWORD is required" >&2
    exit 1
fi
export PGPASSWORD="${POSTGRES_PASSWORD:-${PGPASSWORD:-}}"

run_psql() {
    psql -h "$PG_HOST" -p "$PG_PORT" -U "$PG_USER" -d "$PG_DB" \
        -v ON_ERROR_STOP=1 --no-psqlrc "$@"
}

echo "[pg-migrate] waiting for PostgreSQL ${PG_HOST}:${PG_PORT}/${PG_DB} ..."
attempt=0
until run_psql -tAc "SELECT 1" >/dev/null 2>&1; do
    attempt=$((attempt + 1))
    if [ "$attempt" -ge 60 ]; then
        echo "[pg-migrate] ERROR: PostgreSQL is not reachable after 120s" >&2
        exit 1
    fi
    sleep 2
done

for file in 01-extensions.sql 02-vector-index.sql 03-business-schema.sql 04-seed.sql; do
    if [ ! -f "${INIT_DIR}/${file}" ]; then
        echo "[pg-migrate] ERROR: missing ${INIT_DIR}/${file}" >&2
        exit 1
    fi
    echo "[pg-migrate] applying ${file} (idempotent) ..."
    run_psql -f "${INIT_DIR}/${file}"
done

echo "[pg-migrate] verifying tables/seed/extensions ..."
for table in harness_session harness_message auth_user auth_role auth_user_role \
    harness_memory harness_memory_history cost_usage harness_skill \
    harness_knowledge_document harness_knowledge_chunk harness_knowledge_wiki \
    harness_trace_event eval_run eval_trial harness_mcp_server eval_custom_case \
    eval_canary_event harness_tool_invocation eval_judge_review harness_session_summary \
    harness_vector_index; do
    exists="$(run_psql -tAc "SELECT to_regclass('public.${table}') IS NOT NULL")"
    if [ "$exists" != "t" ]; then
        echo "[pg-migrate] ERROR: table '${table}' is missing after migration" >&2
        exit 1
    fi
done
seed_count="$(run_psql -tAc "SELECT COUNT(*) FROM auth_user u JOIN auth_user_role ur ON ur.user_id=u.id JOIN auth_role r ON r.id=ur.role_id WHERE u.username='mofete' AND r.name='ROLE_EVAL'")"
if [ "$seed_count" != "1" ]; then
    echo "[pg-migrate] ERROR: seed mofete/ROLE_EVAL is missing" >&2
    exit 1
fi
ext_ok="$(run_psql -tAc "SELECT COUNT(*) FROM pg_extension WHERE extname IN ('vector','pg_trgm')")"
if [ "$ext_ok" != "2" ]; then
    echo "[pg-migrate] ERROR: required extensions vector/pg_trgm missing" >&2
    exit 1
fi
echo "[pg-migrate] schema/seed/vector tables are up to date."
