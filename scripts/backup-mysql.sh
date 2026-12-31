#!/usr/bin/env bash
# ============================================================
# Read-only backup/export of the legacy MySQL business database.
# ------------------------------------------------------------
# - Never drops/writes the source MySQL database or data.
# - Uses a consistent snapshot (--single-transaction) and writes a
#   timestamped .sql dump under backups/ (gitignored).
# - Requires MYSQL_PASSWORD (or MYSQL_PWD) to be provided through the
#   environment; credentials are never hardcoded or printed.
#
# Usage:
#   MYSQL_HOST=host.docker.internal MYSQL_PORT=3306 \
#   MYSQL_USER=root MYSQL_PASSWORD=*** MYSQL_DATABASE=uct8086_ai \
#   bash scripts/backup-mysql.sh [output.sql]
# ============================================================
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MYSQL_HOST="${MYSQL_HOST:-host.docker.internal}"
MYSQL_PORT="${MYSQL_PORT:-3306}"
MYSQL_USER="${MYSQL_USER:-root}"
MYSQL_DATABASE="${MYSQL_DATABASE:-uct8086_ai}"
MYSQL_PASSWORD="${MYSQL_PASSWORD:-${MYSQL_PWD:-}}"
MYSQL_IMAGE="${MYSQL_IMAGE:-mysql:8.0}"

if [ -z "$MYSQL_PASSWORD" ]; then
    echo "[backup-mysql] ERROR: MYSQL_PASSWORD (or MYSQL_PWD) is required" >&2
    exit 1
fi

STAMP="$(date +%Y%m%dT%H%M%SZ)"
OUT="${1:-${ROOT}/backups/mysql-${MYSQL_DATABASE}-${STAMP}.sql}"
mkdir -p "$(dirname "$OUT")"

DUMP_ARGS=(
    --single-transaction
    --no-tablespaces
    --routines
    --triggers
    --hex-blob
    --default-character-set=utf8mb4
    --set-gtid-purged=OFF
    --databases "$MYSQL_DATABASE"
)

echo "[backup-mysql] backing up ${MYSQL_DATABASE} from ${MYSQL_HOST}:${MYSQL_PORT} -> ${OUT}"
if command -v mysqldump >/dev/null 2>&1; then
    MYSQL_PWD="$MYSQL_PASSWORD" mysqldump \
        --protocol=TCP -h "$MYSQL_HOST" -P "$MYSQL_PORT" -u "$MYSQL_USER" \
        "${DUMP_ARGS[@]}" > "$OUT"
else
    docker run --rm \
        --add-host=host.docker.internal:host-gateway \
        -e "MYSQL_PWD=$MYSQL_PASSWORD" \
        "$MYSQL_IMAGE" \
        mysqldump --protocol=TCP -h "$MYSQL_HOST" -P "$MYSQL_PORT" -u "$MYSQL_USER" \
        "${DUMP_ARGS[@]}" > "$OUT"
fi

if [ ! -s "$OUT" ]; then
    echo "[backup-mysql] ERROR: backup file is empty: ${OUT}" >&2
    exit 1
fi
SIZE="$(wc -c < "$OUT" | tr -d '[:space:]')"
if command -v sha256sum >/dev/null 2>&1; then
    SHA="$(sha256sum "$OUT" | awk '{print $1}')"
elif command -v shasum >/dev/null 2>&1; then
    SHA="$(shasum -a 256 "$OUT" | awk '{print $1}')"
else
    SHA="(sha256 tool unavailable)"
fi
echo "[backup-mysql] OK bytes=${SIZE} sha256=${SHA}"
echo "[backup-mysql] source MySQL data was NOT modified or deleted."
