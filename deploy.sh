#!/usr/bin/env bash
# One-click deploy for java-harness (Docker Compose): checks, builds, starts and waits for health.
# Works on Linux, macOS and Git Bash (Windows). Idempotent: safe to re-run for updates.
# See docs/deployment.md for details.
set -euo pipefail

cd "$(dirname "$0")"

NO_BUILD=0
TIMEOUT_SECONDS=300
BUNDLED_MYSQL=0

usage() {
    cat <<'EOF'
Usage: bash deploy.sh [--no-build] [--bundled-mysql] [--timeout SECONDS]
  --no-build         Use existing images (skip building)
  --bundled-mysql    Start bundled MySQL + mysql-migrate containers
                     (docker-compose.bundled-mysql.yml) instead of host MySQL
  --timeout SECONDS  Timeout for health wait (default: 300)
  -h, --help         Show this help
EOF
}

while [ $# -gt 0 ]; do
    case "$1" in
        --no-build) NO_BUILD=1; shift ;;
        --bundled-mysql) BUNDLED_MYSQL=1; shift ;;
        --timeout)
            [ $# -ge 2 ] || { echo "[deploy] ERROR: --timeout requires a value" >&2; exit 1; }
            TIMEOUT_SECONDS="$2"
            shift 2
            ;;
        -h|--help) usage; exit 0 ;;
        *) echo "[deploy] ERROR: unknown option: $1" >&2; usage >&2; exit 1 ;;
    esac
done

log() { printf '[deploy] %s\n' "$*"; }
fail() { printf '[deploy] ERROR: %s\n' "$*" >&2; exit 1; }

# ---------- 1. Prerequisite checks ----------
command -v docker >/dev/null 2>&1 || fail "Docker CLI not found. Install Docker Engine or Docker Desktop first."
docker compose version >/dev/null 2>&1 || fail "Docker Compose v2 is required ('docker compose version' failed)."
docker info >/dev/null 2>&1 || fail "Docker daemon is not reachable. Start Docker Desktop / dockerd, then re-run this script."

# ---------- 2. .env bootstrap + LLM key check ----------
[ -f .env.example ] || fail ".env.example not found in $(pwd)"
if [ ! -f .env ]; then
    cp .env.example .env
    log "Created .env from .env.example"
fi

trim() {
    printf '%s' "$1" | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//'
}

get_env_value() {
    # get_env_value <name>: value of NAME in .env (empty if missing)
    sed -n "s/^[[:space:]]*$1=//p" .env | tail -n 1 | tr -d '\r'
}

set_env_value() {
    # set_env_value <name> <value>: replace or append NAME=value in .env
    name="$1"
    value="$2"
    tmp="$(mktemp "${TMPDIR:-/tmp}/java-harness-env.XXXXXX")"
    awk -v n="$name" -v v="$value" '
        BEGIN { done = 0 }
        $0 ~ "^[[:space:]]*" n "=" { print n "=" v; done = 1; next }
        { print }
        END { if (!done) print n "=" v }
    ' .env > "$tmp"
    mv "$tmp" .env
}

api_key="$(trim "$(get_env_value SPRING_AI_OPENAI_API_KEY)")"
if [ -z "$api_key" ] && [ -z "${SPRING_AI_OPENAI_API_KEY:-}" ]; then
    log "SPRING_AI_OPENAI_API_KEY is not configured in .env (or shell environment)."
    if [ -t 0 ]; then
        printf '[deploy] Enter SPRING_AI_OPENAI_API_KEY (DeepSeek API key, blank to abort): '
        IFS= read -r entered_key || entered_key=""
        entered_key="$(trim "$entered_key")"
        if [ -z "$entered_key" ]; then
            fail "Set SPRING_AI_OPENAI_API_KEY in .env (e.g. sk-...) and re-run this script."
        fi
        set_env_value SPRING_AI_OPENAI_API_KEY "$entered_key"
        log "Saved SPRING_AI_OPENAI_API_KEY to .env"
    else
        fail "SPRING_AI_OPENAI_API_KEY is empty. Edit .env (SPRING_AI_OPENAI_API_KEY=sk-...) and re-run."
    fi
elif [ -z "$api_key" ] && [ -n "${SPRING_AI_OPENAI_API_KEY:-}" ]; then
    log "Using SPRING_AI_OPENAI_API_KEY from shell environment."
fi

frontend_port="${FRONTEND_PORT:-$(trim "$(get_env_value FRONTEND_PORT)")}"
[ -n "$frontend_port" ] || frontend_port=8081
backend_port="${BACKEND_PORT:-$(trim "$(get_env_value BACKEND_PORT)")}"
[ -n "$backend_port" ] || backend_port=9081

mysql_host="${MYSQL_HOST:-$(trim "$(get_env_value MYSQL_HOST)")}"
[ -n "$mysql_host" ] || mysql_host="host.docker.internal"
mysql_port="${MYSQL_PORT:-$(trim "$(get_env_value MYSQL_PORT)")}"
[ -n "$mysql_port" ] || mysql_port=3306

log_host_dir="${LOG_HOST_DIR:-$(trim "$(get_env_value LOG_HOST_DIR)")}"
[ -n "$log_host_dir" ] || log_host_dir="./logs"
case "$log_host_dir" in
    /*) log_path="$log_host_dir" ;;
    *) log_path="$(pwd)/$log_host_dir" ;;
esac
mkdir -p "$log_path"
# The backend container runs as uid/gid 10001; on Linux try to fix host log dir ownership, else print a chown hint.
case "$(uname -s)" in
    Linux*)
        if [ "$(id -u)" -eq 0 ]; then
            chown -R 10001:10001 "$log_path" 2>/dev/null || true
        elif [ "$(id -u)" -ne 10001 ]; then
            owner="$(stat -c '%u' "$log_path" 2>/dev/null || true)"
            if [ "$owner" != "10001" ]; then
                if command -v sudo >/dev/null 2>&1 && sudo -n chown -R 10001:10001 "$log_path" 2>/dev/null; then
                    :
                else
                    # Cannot chown without root: let container uid 10001 write into the directory.
                    chmod o+wx "$log_path" 2>/dev/null || true
                    log "Granted other-write on host log directory for container uid 10001 (chmod o+wx)."
                fi
            fi
        fi
        ;;
esac
log "Host log directory: $log_path"

# ---------- 3. Compose files + mode ----------
compose=(compose -f docker-compose.yml)
if [ "$BUNDLED_MYSQL" -eq 1 ]; then
    [ -f docker-compose.bundled-mysql.yml ] || fail "docker-compose.bundled-mysql.yml not found in $(pwd)"
    compose+=(-f docker-compose.bundled-mysql.yml)
    log "MySQL mode: bundled container (mysql:3306; host port 127.0.0.1:3307)"
else
    log "MySQL mode: host MySQL at ${mysql_host}:${mysql_port}"
fi

# ---------- 4. Validate compose config ----------
log "Validating docker compose configuration..."
docker "${compose[@]}" config -q || fail "docker compose config failed."

# ---------- 5. Build + start (idempotent) ----------
up_args=(up -d --remove-orphans)
if [ "$NO_BUILD" -eq 1 ]; then
    log "Running: docker ${compose[*]} ${up_args[*]}"
    docker "${compose[@]}" "${up_args[@]}" || fail "docker compose up failed."
else
    up_args+=(--build)
    log "Running: docker ${compose[*]} ${up_args[*]}"
    docker "${compose[@]}" "${up_args[@]}" || fail "docker compose up failed."
fi

# ---------- 6. Wait for health ----------
deadline=$(( $(date +%s) + TIMEOUT_SECONDS ))
last_report=0
log "Waiting for services to become healthy (timeout ${TIMEOUT_SECONDS}s)..."

pairs=(
    "postgres:java-harness-postgres"
    "redis:java-harness-redis"
    "backend:java-harness-backend"
    "frontend:java-harness-frontend"
)
if [ "$BUNDLED_MYSQL" -eq 1 ]; then
    pairs=("mysql:java-harness-mysql" "${pairs[@]}")
fi

while :; do
    all_ok=1
    status=""

    if [ "$BUNDLED_MYSQL" -eq 1 ]; then
        migrate_state="$(docker inspect -f '{{.State.Status}} {{.State.ExitCode}}' java-harness-mysql-migrate 2>/dev/null || true)"
        case "$migrate_state" in
            "exited 0")
                status="${status}mysql-migrate=ok "
                ;;
            "exited "*)
                echo "[deploy] ERROR: mysql-migrate failed (state: $migrate_state)" >&2
                docker "${compose[@]}" logs --tail=80 mysql-migrate || true
                exit 1
                ;;
            *)
                [ -n "$migrate_state" ] || migrate_state="missing"
                all_ok=0
                status="${status}mysql-migrate=${migrate_state} "
                ;;
        esac
    fi

    for pair in "${pairs[@]}"; do
        svc="${pair%%:*}"
        cname="${pair##*:}"
        health="$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$cname" 2>/dev/null || true)"
        [ -n "$health" ] || health="missing"
        case "$health" in
            healthy)
                status="${status}${svc}=healthy "
                ;;
            unhealthy)
                echo "[deploy] ERROR: ${svc} is unhealthy." >&2
                docker "${compose[@]}" ps || true
                docker "${compose[@]}" logs --tail=80 "$svc" || true
                exit 1
                ;;
            *)
                all_ok=0
                status="${status}${svc}=${health} "
                ;;
        esac
    done

    if [ "$all_ok" -eq 1 ]; then
        log "All containers are healthy."
        break
    fi

    now=$(date +%s)
    if [ "$now" -ge "$deadline" ]; then
        echo "[deploy] ERROR: Timed out waiting for services. Current status: ${status}" >&2
        docker "${compose[@]}" ps || true
        docker "${compose[@]}" logs --tail=80 backend || true
        exit 1
    fi
    if [ $((now - last_report)) -ge 15 ]; then
        log "Waiting... ${status}"
        last_report=$now
    fi
    sleep 3
done

# ---------- 7. Summary ----------
compose_cmd="docker compose"
if [ "$BUNDLED_MYSQL" -eq 1 ]; then
    compose_cmd="docker compose -f docker-compose.yml -f docker-compose.bundled-mysql.yml"
fi
printf '\n%s\n' "Deployment completed successfully."
printf '  Frontend (UI):   http://localhost:%s\n' "$frontend_port"
printf '  Backend health:  http://127.0.0.1:%s/actuator/health\n' "$backend_port"
printf '  Default login:   admin / admin123 (change it after first login)\n'
printf '  Logs (host):     %s/uct8086-ai.log\n' "$log_path"
printf '  Logs (docker):   %s logs -f backend\n' "$compose_cmd"
printf '  Stop:            %s down\n' "$compose_cmd"
if [ "$BUNDLED_MYSQL" -eq 1 ]; then
    printf '  Reset data:      %s down -v   (deletes bundled MySQL/PostgreSQL/Redis volumes)\n' "$compose_cmd"
else
    printf '  Reset data:      %s down -v   (deletes PostgreSQL/Redis volumes; host MySQL untouched)\n' "$compose_cmd"
fi
printf '  Docs:            docs/deployment.md\n'
