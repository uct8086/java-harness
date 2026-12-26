#!/bin/sh
# ============================================================
# Idempotent schema migration for the java-harness MySQL database.
# - Fresh data volume: docker/mysql/init/init.sql already creates the full
#   schema (including harness_session.state_json); this script only verifies it.
# - Existing data volume (old schema): adds missing columns using the SQL files
#   in docker/mysql/init/ (migration_add_user_id.sql, migration_add_internal.sql,
#   migration_add_session_state.sql), safe to run on every `docker compose up`.
# - Knowledge/RAG v2 tables: the three harness_knowledge_* tables are created via
#   migration_add_knowledge_v2.sql (CREATE TABLE IF NOT EXISTS, idempotent) when missing.
# - Trace table: harness_trace_event is created via migration_add_trace_v1.sql when missing.
# - Eval tables: eval_run / eval_trial are created via migration_add_eval_v1.sql when missing.
# - MCP config table: harness_mcp_server is created via migration_add_mcp_v1.sql when missing.
# - Eval V2 seed: ROLE_EVAL + eval user mofete is ensured via migration_add_eval_v2.sql
#   (idempotent INSERT ... ON DUPLICATE KEY UPDATE) when the user or role link is missing.
# - Eval B1 custom cases: eval_custom_case is created via migration_add_eval_v3.sql when missing.
# - Eval B2 canary events: eval_canary_event is created via migration_add_eval_v4.sql when missing.
# - Tool invocation journal: harness_tool_invocation is created via migration_add_tool_invocation_v1.sql when missing.
# - Eval P2 A/B experiments: eval_run.experiment_id/experiment_name/variant_name + idx_eval_run_experiment
#   are added via migration_add_eval_v5.sql when missing (idempotent information_schema checks).
# - Eval P2 Judge review: eval_judge_review is created via migration_add_eval_v6.sql when missing.
# - Context compression summary: harness_session_summary is created via
#   migration_add_context_summary_v1.sql when missing (idempotent CREATE TABLE IF NOT EXISTS).
# ============================================================
set -eu

MYSQL_HOST="${MYSQL_HOST:-mysql}"
MYSQL_PORT="${MYSQL_PORT:-3306}"
MYSQL_DATABASE="${MYSQL_DATABASE:-uct8086_ai}"
MYSQL_USER="${MYSQL_USER:-root}"
MYSQL_PASSWORD="${MYSQL_PASSWORD:-}"
MIGRATIONS_DIR="${MIGRATIONS_DIR:-/migrations}"

if [ -n "$MYSQL_PASSWORD" ]; then
    export MYSQL_PWD="$MYSQL_PASSWORD"
fi

run_mysql() {
    mysql --protocol=TCP --default-character-set=utf8mb4 \
        -h "$MYSQL_HOST" -P "$MYSQL_PORT" -u "$MYSQL_USER" "$@"
}

echo "[migrate] waiting for MySQL ${MYSQL_HOST}:${MYSQL_PORT} ..."
attempt=0
until run_mysql -e "SELECT 1" >/dev/null 2>&1; do
    attempt=$((attempt + 1))
    if [ "$attempt" -ge 60 ]; then
        echo "[migrate] ERROR: MySQL is not reachable after 120s" >&2
        exit 1
    fi
    sleep 2
done

column_exists() {
    table="$1"
    column="$2"
    count=$(run_mysql -N -B -e "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='${MYSQL_DATABASE}' AND TABLE_NAME='${table}' AND COLUMN_NAME='${column}'" | tr -d '[:space:]')
    [ "$count" = "1" ]
}

table_exists() {
    table="$1"
    count=$(run_mysql -N -B -e "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='${MYSQL_DATABASE}' AND TABLE_NAME='${table}'" | tr -d '[:space:]')
    [ "$count" = "1" ]
}

index_exists() {
    table="$1"
    index_name="$2"
    count=$(run_mysql -N -B -e "SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='${MYSQL_DATABASE}' AND TABLE_NAME='${table}' AND INDEX_NAME='${index_name}'" | tr -d '[:space:]')
    [ "$count" = "1" ]
}

eval_seed_exists() {
    count=$(run_mysql -N -B -e "SELECT COUNT(*) FROM \`${MYSQL_DATABASE}\`.\`auth_user\` u JOIN \`${MYSQL_DATABASE}\`.\`auth_user_role\` ur ON ur.user_id = u.id JOIN \`${MYSQL_DATABASE}\`.\`auth_role\` r ON r.id = ur.role_id WHERE u.username = 'mofete' AND r.name = 'ROLE_EVAL'" | tr -d '[:space:]')
    [ "$count" = "1" ]
}

apply_migration() {
    file="$1"
    echo "[migrate] applying ${file} ..."
    run_mysql "$MYSQL_DATABASE" < "${MIGRATIONS_DIR}/${file}"
}

if ! table_exists harness_session; then
    echo "[migrate] ERROR: table 'harness_session' not found in database '${MYSQL_DATABASE}'." >&2
    echo "[migrate] Check that docker/mysql/init/init.sql was mounted at /docker-entrypoint-initdb.d/01-init.sql" >&2
    echo "[migrate] (it only runs on a fresh data volume)." >&2
    exit 1
fi

# 1) user_id columns (migration_add_user_id.sql)
need_session_user_id=0
need_message_user_id=0
if ! column_exists harness_session user_id; then need_session_user_id=1; fi
if ! column_exists harness_message user_id; then need_message_user_id=1; fi

if [ "$need_session_user_id" = "1" ] && [ "$need_message_user_id" = "1" ]; then
    apply_migration migration_add_user_id.sql
elif [ "$need_session_user_id" = "1" ]; then
    echo "[migrate] adding harness_session.user_id ..."
    run_mysql "$MYSQL_DATABASE" -e "ALTER TABLE \`harness_session\` ADD COLUMN \`user_id\` BIGINT NOT NULL DEFAULT 0 COMMENT '所属用户ID' AFTER \`id\`, ADD KEY \`idx_user_id\` (\`user_id\`);"
elif [ "$need_message_user_id" = "1" ]; then
    echo "[migrate] adding harness_message.user_id ..."
    run_mysql "$MYSQL_DATABASE" -e "ALTER TABLE \`harness_message\` ADD COLUMN \`user_id\` BIGINT NOT NULL DEFAULT 0 COMMENT '所属用户ID' AFTER \`id\`, ADD KEY \`idx_user_id\` (\`user_id\`);"
fi

# 2) internal column (must exist before state_json: state_json is added AFTER internal)
if ! column_exists harness_session internal; then
    apply_migration migration_add_internal.sql
else
    echo "[migrate] skip migration_add_internal.sql (column already exists)"
fi

# 3) state_json column (multi-turn conversation state)
if ! column_exists harness_session state_json; then
    apply_migration migration_add_session_state.sql
else
    echo "[migrate] skip migration_add_session_state.sql (column already exists)"
fi

if ! column_exists harness_session state_json; then
    echo "[migrate] ERROR: harness_session.state_json is still missing after migration" >&2
    exit 1
fi

# 4) knowledge/RAG v2 tables (migration_add_knowledge_v2.sql, idempotent CREATE TABLE IF NOT EXISTS)
need_knowledge_migration=0
for table in harness_knowledge_document harness_knowledge_chunk harness_knowledge_wiki; do
    if ! table_exists "$table"; then
        need_knowledge_migration=1
    fi
done

if [ "$need_knowledge_migration" = "1" ]; then
    apply_migration migration_add_knowledge_v2.sql
else
    echo "[migrate] skip migration_add_knowledge_v2.sql (knowledge tables already exist)"
fi

for table in harness_knowledge_document harness_knowledge_chunk harness_knowledge_wiki; do
    if ! table_exists "$table"; then
        echo "[migrate] ERROR: table '${table}' is still missing after migration" >&2
        exit 1
    fi
done

# 5) trace/observability table (migration_add_trace_v1.sql, idempotent CREATE TABLE IF NOT EXISTS)
if ! table_exists harness_trace_event; then
    apply_migration migration_add_trace_v1.sql
else
    echo "[migrate] skip migration_add_trace_v1.sql (harness_trace_event already exists)"
fi

if ! table_exists harness_trace_event; then
    echo "[migrate] ERROR: table 'harness_trace_event' is still missing after migration" >&2
    exit 1
fi

# 6) agent evaluation tables (migration_add_eval_v1.sql, idempotent CREATE TABLE IF NOT EXISTS)
need_eval_migration=0
for table in eval_run eval_trial; do
    if ! table_exists "$table"; then
        need_eval_migration=1
    fi
done

if [ "$need_eval_migration" = "1" ]; then
    apply_migration migration_add_eval_v1.sql
else
    echo "[migrate] skip migration_add_eval_v1.sql (eval_run/eval_trial already exist)"
fi

for table in eval_run eval_trial; do
    if ! table_exists "$table"; then
        echo "[migrate] ERROR: table '${table}' is still missing after migration" >&2
        exit 1
    fi
done

# 7) MCP server config table (migration_add_mcp_v1.sql, idempotent CREATE TABLE IF NOT EXISTS)
if ! table_exists harness_mcp_server; then
    apply_migration migration_add_mcp_v1.sql
else
    echo "[migrate] skip migration_add_mcp_v1.sql (harness_mcp_server already exists)"
fi

if ! table_exists harness_mcp_server; then
    echo "[migrate] ERROR: table 'harness_mcp_server' is still missing after migration" >&2
    exit 1
fi

# 8) eval V2 seed: ROLE_EVAL + mofete user (migration_add_eval_v2.sql, idempotent seed)
if ! eval_seed_exists; then
    apply_migration migration_add_eval_v2.sql
else
    echo "[migrate] skip migration_add_eval_v2.sql (ROLE_EVAL / mofete already present)"
fi

if ! eval_seed_exists; then
    echo "[migrate] ERROR: eval user 'mofete' with ROLE_EVAL is still missing after migration" >&2
    exit 1
fi

# 9) eval B1 custom cases table (migration_add_eval_v3.sql, idempotent CREATE TABLE IF NOT EXISTS)
if ! table_exists eval_custom_case; then
    apply_migration migration_add_eval_v3.sql
else
    echo "[migrate] skip migration_add_eval_v3.sql (eval_custom_case already exists)"
fi

if ! table_exists eval_custom_case; then
    echo "[migrate] ERROR: table 'eval_custom_case' is still missing after migration" >&2
    exit 1
fi

# 10) eval B2 canary events table (migration_add_eval_v4.sql, idempotent CREATE TABLE IF NOT EXISTS)
if ! table_exists eval_canary_event; then
    apply_migration migration_add_eval_v4.sql
else
    echo "[migrate] skip migration_add_eval_v4.sql (eval_canary_event already exists)"
fi

if ! table_exists eval_canary_event; then
    echo "[migrate] ERROR: table 'eval_canary_event' is still missing after migration" >&2
    exit 1
fi

# 11) tool invocation journal table (migration_add_tool_invocation_v1.sql, idempotent CREATE TABLE IF NOT EXISTS)
if ! table_exists harness_tool_invocation; then
    apply_migration migration_add_tool_invocation_v1.sql
else
    echo "[migrate] skip migration_add_tool_invocation_v1.sql (harness_tool_invocation already exists)"
fi

if ! table_exists harness_tool_invocation; then
    echo "[migrate] ERROR: table 'harness_tool_invocation' is still missing after migration" >&2
    exit 1
fi

# 12) eval P2 A/B experiments columns on eval_run (migration_add_eval_v5.sql, idempotent)
need_eval_v5_migration=0
for column in experiment_id experiment_name variant_name; do
    if ! column_exists eval_run "$column"; then
        need_eval_v5_migration=1
    fi
done
if ! index_exists eval_run idx_eval_run_experiment; then
    need_eval_v5_migration=1
fi

if [ "$need_eval_v5_migration" = "1" ]; then
    apply_migration migration_add_eval_v5.sql
else
    echo "[migrate] skip migration_add_eval_v5.sql (eval_run experiment columns + index already exist)"
fi

for column in experiment_id experiment_name variant_name; do
    if ! column_exists eval_run "$column"; then
        echo "[migrate] ERROR: column 'eval_run.${column}' is still missing after migration" >&2
        exit 1
    fi
done
if ! index_exists eval_run idx_eval_run_experiment; then
    echo "[migrate] ERROR: index 'eval_run.idx_eval_run_experiment' is still missing after migration" >&2
    exit 1
fi

# 13) eval P2 Judge human review table (migration_add_eval_v6.sql, idempotent CREATE TABLE IF NOT EXISTS)
if ! table_exists eval_judge_review; then
    apply_migration migration_add_eval_v6.sql
else
    echo "[migrate] skip migration_add_eval_v6.sql (eval_judge_review already exists)"
fi

if ! table_exists eval_judge_review; then
    echo "[migrate] ERROR: table 'eval_judge_review' is still missing after migration" >&2
    exit 1
fi

# 14) session context compression summary table (migration_add_context_summary_v1.sql, idempotent)
if ! table_exists harness_session_summary; then
    apply_migration migration_add_context_summary_v1.sql
else
    echo "[migrate] skip migration_add_context_summary_v1.sql (harness_session_summary already exists)"
fi

if ! table_exists harness_session_summary; then
    echo "[migrate] ERROR: table 'harness_session_summary' is still missing after migration" >&2
    exit 1
fi

echo "[migrate] schema is up to date (harness_session.state_json + knowledge tables + harness_trace_event + eval tables + harness_mcp_server + eval_custom_case + eval_canary_event + harness_tool_invocation + eval_run A/B experiment columns + eval_judge_review + harness_session_summary + ROLE_EVAL/mofete seed present)."
