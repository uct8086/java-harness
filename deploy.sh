#!/usr/bin/env bash
# One-click deploy for java-harness (Docker Compose): checks, snapshots, builds, starts,
# waits for health, optional eval gate, release approval gate, versioned state and
# automatic / manual image-level rollback.
# Works on Linux, macOS and Git Bash (Windows). Idempotent: safe to re-run for updates.
# See docs/deployment.md (section 6.6) for release approval, state files and rollback limits.
set -euo pipefail

cd "$(dirname "$0")"

SCRIPT_VERSION="deploy-v2"
NO_BUILD=0
TIMEOUT_SECONDS=300
BUNDLED_MYSQL=0
EVAL_GATE=0
EVAL_SUITE="conversation-understanding"
EVAL_EPOCHS=3
EVAL_BASE_URL="${EVAL_BASE_URL:-http://localhost:9081/api}"
EVAL_IGNORE_REGRESSION=0
EVAL_TIMEOUT=1800
EVAL_REPORT_DIR="eval-reports"

REQUIRE_APPROVAL=0
APPROVED_BY="${DEPLOY_APPROVED_BY:-}"
APPROVAL_ID="${DEPLOY_APPROVAL_ID:-${RELEASE_APPROVAL_ID:-}}"
DRY_RUN=0
ROLLBACK=0
NO_AUTO_ROLLBACK=0

DEPLOY_FAKE="${DEPLOY_FAKE:-0}"
STATE_DIR="${DEPLOY_STATE_DIR:-.deploy-state}"
STATE_FILE="$STATE_DIR/state.json"
BACKEND_CONTAINER="java-harness-backend"
FRONTEND_CONTAINER="java-harness-frontend"
BACKEND_IMAGE_DEFAULT="java-harness-backend:latest"
FRONTEND_IMAGE_DEFAULT="java-harness-frontend:latest"
BACKEND_ROLLBACK_REPO="java-harness-backend"
FRONTEND_ROLLBACK_REPO="java-harness-frontend"
TS="${DEPLOY_TIMESTAMP:-$(date -u +%Y%m%dT%H%M%SZ)}"

usage() {
    cat <<'EOF'
Usage: bash deploy.sh [options]
  --no-build                     Use existing images (skip building)
  --bundled-mysql                Start bundled MySQL + mysql-migrate containers
                                 (docker-compose.bundled-mysql.yml) instead of host MySQL
  --timeout SECONDS              Timeout for health wait (default: 300)
  --eval-gate                    After health checks pass, run scripts/eval-gate.sh
                                 (default off; on failure deploy fails and auto-rolls back)
  --eval-suite ID                Eval gate suite (default: conversation-understanding)
  --eval-epochs N                Eval gate epochs per case (default: 3)
  --eval-base-url URL            Eval gate API base URL (default: $EVAL_BASE_URL or
                                 http://localhost:9081/api)
  --eval-ignore-regression       Do not fail the deploy on baseline regression
  --eval-timeout SECONDS         Eval gate overall timeout (default: 1800)
  --eval-report-dir DIR          Eval JSON report directory (default: eval-reports)

Release safety:
  --require-approval             Require a non-empty approver name or approval id
                                 (otherwise refuse to deploy before touching containers)
  --approved-by NAME             Approver name (or env DEPLOY_APPROVED_BY)
  --approval-id ID               Approval ticket/id (or env DEPLOY_APPROVAL_ID /
                                 RELEASE_APPROVAL_ID)
  --no-auto-rollback             Do not automatically restore previous images on failure
  --dry-run                      Print planned snapshot/approval/deploy/rollback steps
                                 without modifying containers, images or state files
  --rollback                     Restore the most recent rollback snapshot image pair
                                 (previous known-good); image-level only, DB is untouched
  -h, --help                     Show this help

Environment:
  DEPLOY_STATE_DIR               State/log directory (default: .deploy-state, gitignored)
  DEPLOY_TIMESTAMP               Optional deterministic timestamp for rollback/version tags
  DEPLOY_FAKE=1                  Test hook: skip Docker daemon / API-key / log-dir checks
                                 (use with a fake docker in PATH; never for real deploys)

Eval gate credentials: EVAL_USERNAME / EVAL_PASSWORD from shell environment (or .env),
falling back to the eval-gate script defaults (mofete / mofete123).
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
        --eval-gate) EVAL_GATE=1; shift ;;
        --eval-suite)
            [ $# -ge 2 ] || { echo "[deploy] ERROR: --eval-suite requires a value" >&2; exit 1; }
            EVAL_SUITE="$2"; shift 2 ;;
        --eval-epochs)
            [ $# -ge 2 ] || { echo "[deploy] ERROR: --eval-epochs requires a value" >&2; exit 1; }
            EVAL_EPOCHS="$2"; shift 2 ;;
        --eval-base-url)
            [ $# -ge 2 ] || { echo "[deploy] ERROR: --eval-base-url requires a value" >&2; exit 1; }
            EVAL_BASE_URL="$2"; shift 2 ;;
        --eval-ignore-regression) EVAL_IGNORE_REGRESSION=1; shift ;;
        --eval-timeout)
            [ $# -ge 2 ] || { echo "[deploy] ERROR: --eval-timeout requires a value" >&2; exit 1; }
            EVAL_TIMEOUT="$2"; shift 2 ;;
        --eval-report-dir)
            [ $# -ge 2 ] || { echo "[deploy] ERROR: --eval-report-dir requires a value" >&2; exit 1; }
            EVAL_REPORT_DIR="$2"; shift 2 ;;
        --require-approval) REQUIRE_APPROVAL=1; shift ;;
        --approved-by)
            [ $# -ge 2 ] || { echo "[deploy] ERROR: --approved-by requires a value" >&2; exit 1; }
            APPROVED_BY="$2"; shift 2 ;;
        --approval-id)
            [ $# -ge 2 ] || { echo "[deploy] ERROR: --approval-id requires a value" >&2; exit 1; }
            APPROVAL_ID="$2"; shift 2 ;;
        --no-auto-rollback) NO_AUTO_ROLLBACK=1; shift ;;
        --dry-run) DRY_RUN=1; shift ;;
        --rollback) ROLLBACK=1; shift ;;
        -h|--help) usage; exit 0 ;;
        *) echo "[deploy] ERROR: unknown option: $1" >&2; usage >&2; exit 1 ;;
    esac
done

log() { printf '[deploy] %s\n' "$*"; }
warn() { printf '[deploy] WARN: %s\n' "$*" >&2; }
fail() { printf '[deploy] ERROR: %s\n' "$*" >&2; exit 1; }
trim() { printf '%s' "$1" | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//'; }
now_utc() { date -u +%Y-%m-%dT%H:%M:%SZ; }
json_bool() {
    case "$1" in 1|true|TRUE) printf 'true' ;; *) printf 'false' ;; esac
}
json_bool_or_null() {
    case "$1" in 1|true|TRUE) printf 'true' ;; 0|false|FALSE) printf 'false' ;; *) printf 'null' ;; esac
}

# ---------- 0. Release approval + argument combination validation ----------
APPROVED_BY="$(trim "$APPROVED_BY")"
APPROVAL_ID="$(trim "$APPROVAL_ID")"
validate_approval_field() {
    name="$1"
    value="$2"
    if [ -n "$value" ] && [ "${#value}" -gt 200 ]; then
        fail "${name} is too long (max 200 characters)"
    fi
    if [ -n "$value" ] && printf '%s' "$value" | grep -q '[[:cntrl:]]'; then
        fail "${name} must not contain control characters or newlines"
    fi
}
validate_approval_field "--approved-by" "$APPROVED_BY"
validate_approval_field "--approval-id" "$APPROVAL_ID"
if [ "$REQUIRE_APPROVAL" -eq 1 ] && [ -z "$APPROVED_BY" ] && [ -z "$APPROVAL_ID" ]; then
    fail "--require-approval requires a non-empty approver or approval id (--approved-by <name>, --approval-id <id>, or env DEPLOY_APPROVAL_ID / RELEASE_APPROVAL_ID)"
fi
if [ "$ROLLBACK" -eq 1 ] && [ "$EVAL_GATE" -eq 1 ]; then
    fail "--rollback cannot be combined with --eval-gate (rollback never runs the eval gate)"
fi

# ---------- State variables (JSON state is written atomically after outcomes) ----------
KG_DEPLOYED_AT=""; KG_GIT_COMMIT=""; KG_GIT_COMMIT_SHORT=""; KG_GIT_DIRTY=""
KG_BACKEND_IMAGE_TAG=""; KG_BACKEND_IMAGE_ID=""; KG_BACKEND_VERSION_TAG=""
KG_FRONTEND_IMAGE_TAG=""; KG_FRONTEND_IMAGE_ID=""; KG_FRONTEND_VERSION_TAG=""
KG_APPROVAL_REQUIRED="0"; KG_APPROVED_BY=""; KG_APPROVAL_ID=""
KG_EVAL_GATE_ENABLED="0"; KG_EVAL_GATE_PASSED=""; KG_EVAL_GATE_SUITE=""

PREV_DEPLOYED_AT=""; PREV_GIT_COMMIT=""; PREV_GIT_COMMIT_SHORT=""; PREV_GIT_DIRTY=""
PREV_BACKEND_IMAGE_TAG=""; PREV_BACKEND_IMAGE_ID=""; PREV_BACKEND_VERSION_TAG=""
PREV_FRONTEND_IMAGE_TAG=""; PREV_FRONTEND_IMAGE_ID=""; PREV_FRONTEND_VERSION_TAG=""
PREV_APPROVAL_REQUIRED="0"; PREV_APPROVED_BY=""; PREV_APPROVAL_ID=""
PREV_EVAL_GATE_ENABLED="0"; PREV_EVAL_GATE_PASSED=""; PREV_EVAL_GATE_SUITE=""

SNAP_CAPTURED_AT=""; SNAP_GIT_COMMIT=""; SNAP_GIT_COMMIT_SHORT=""
SNAP_BACKEND_TAG=""; SNAP_BACKEND_IMAGE_ID=""
SNAP_FRONTEND_TAG=""; SNAP_FRONTEND_IMAGE_ID=""
SNAP_AVAILABLE=0
OLD_SNAP_CAPTURED_AT=""; OLD_SNAP_GIT_COMMIT=""; OLD_SNAP_GIT_COMMIT_SHORT=""
OLD_SNAP_BACKEND_TAG=""; OLD_SNAP_BACKEND_IMAGE_ID=""
OLD_SNAP_FRONTEND_TAG=""; OLD_SNAP_FRONTEND_IMAGE_ID=""

ATTEMPT_STARTED_AT=""; ATTEMPT_FINISHED_AT=""; ATTEMPT_MODE=""; ATTEMPT_STATUS=""
ATTEMPT_GIT_COMMIT=""; ATTEMPT_GIT_COMMIT_SHORT=""
ATTEMPT_FAILURE_STAGE=""; ATTEMPT_FAILURE_REASON=""; ATTEMPT_FAILURE_LOG=""
ATTEMPT_APPROVAL_REQUIRED="0"; ATTEMPT_APPROVED_BY=""; ATTEMPT_APPROVAL_ID=""
ATTEMPT_EVAL_GATE_ENABLED="0"; ATTEMPT_EVAL_GATE_PASSED=""; ATTEMPT_EVAL_GATE_EXIT_CODE=""
ATTEMPT_ROLLED_BACK="0"; ATTEMPT_ROLLBACK_SUCCESS="0"; ATTEMPT_ROLLBACK_MESSAGE=""

EVAL_GATE_PASSED=""; EVAL_GATE_EXIT_CODE=""

get_env_value() {
    # get_env_value <name>: value of NAME in .env (empty if missing)
    [ -f .env ] || return 0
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

json_escape() {
    printf '%s' "$1" | tr -d '\r\n' | sed -e 's/\\/\\\\/g' -e 's/"/\\"/g'
}

json_get() {
    # json_get <key> [file]: read a string value by unique key from state JSON
    key="$1"
    file="${2:-$STATE_FILE}"
    [ -f "$file" ] || return 0
    sed -n "s/.*\"${key}\"[[:space:]]*:[[:space:]]*\"\\([^\"]*\\)\".*/\\1/p" "$file" | head -n 1
}

json_get_bool() {
    # json_get_bool <key> [file]: read a JSON boolean/null as 1/0/empty
    key="$1"
    file="${2:-$STATE_FILE}"
    [ -f "$file" ] || return 0
    value="$(sed -n "s/.*\"${key}\"[[:space:]]*:[[:space:]]*\\(true\\|false\\|null\\).*/\\1/p" "$file" | head -n 1)"
    case "$value" in
        true) printf '1' ;;
        false) printf '0' ;;
        *) printf '' ;;
    esac
}

load_state() {
    [ -f "$STATE_FILE" ] || return 0
    log "Loaded previous deploy state: $STATE_FILE"
    KG_DEPLOYED_AT="$(json_get deployedAt)"
    KG_GIT_COMMIT="$(json_get gitCommit)"
    KG_GIT_COMMIT_SHORT="$(json_get gitCommitShort)"
    KG_GIT_DIRTY="$(json_get gitDirty)"
    KG_BACKEND_IMAGE_TAG="$(json_get backendImageTag)"
    KG_BACKEND_IMAGE_ID="$(json_get backendImageId)"
    KG_BACKEND_VERSION_TAG="$(json_get backendVersionTag)"
    KG_FRONTEND_IMAGE_TAG="$(json_get frontendImageTag)"
    KG_FRONTEND_IMAGE_ID="$(json_get frontendImageId)"
    KG_FRONTEND_VERSION_TAG="$(json_get frontendVersionTag)"
    KG_APPROVAL_REQUIRED="$(json_get_bool approvalRequired)"
    KG_APPROVED_BY="$(json_get approvedBy)"
    KG_APPROVAL_ID="$(json_get approvalId)"
    KG_EVAL_GATE_ENABLED="$(json_get_bool evalGateEnabled)"
    KG_EVAL_GATE_PASSED="$(json_get_bool evalGatePassed)"
    KG_EVAL_GATE_SUITE="$(json_get evalGateSuite)"

    PREV_DEPLOYED_AT="$(json_get prevDeployedAt)"
    PREV_GIT_COMMIT="$(json_get prevGitCommit)"
    PREV_GIT_COMMIT_SHORT="$(json_get prevGitCommitShort)"
    PREV_GIT_DIRTY="$(json_get prevGitDirty)"
    PREV_BACKEND_IMAGE_TAG="$(json_get prevBackendImageTag)"
    PREV_BACKEND_IMAGE_ID="$(json_get prevBackendImageId)"
    PREV_BACKEND_VERSION_TAG="$(json_get prevBackendVersionTag)"
    PREV_FRONTEND_IMAGE_TAG="$(json_get prevFrontendImageTag)"
    PREV_FRONTEND_IMAGE_ID="$(json_get prevFrontendImageId)"
    PREV_FRONTEND_VERSION_TAG="$(json_get prevFrontendVersionTag)"
    PREV_APPROVAL_REQUIRED="$(json_get_bool prevApprovalRequired)"
    PREV_APPROVED_BY="$(json_get prevApprovedBy)"
    PREV_APPROVAL_ID="$(json_get prevApprovalId)"
    PREV_EVAL_GATE_ENABLED="$(json_get_bool prevEvalGateEnabled)"
    PREV_EVAL_GATE_PASSED="$(json_get_bool prevEvalGatePassed)"
    PREV_EVAL_GATE_SUITE="$(json_get prevEvalGateSuite)"

    SNAP_CAPTURED_AT="$(json_get rollbackCapturedAt)"
    SNAP_GIT_COMMIT="$(json_get rollbackGitCommit)"
    SNAP_GIT_COMMIT_SHORT="$(json_get rollbackGitCommitShort)"
    SNAP_BACKEND_TAG="$(json_get rollbackBackendTag)"
    SNAP_BACKEND_IMAGE_ID="$(json_get rollbackBackendImageId)"
    SNAP_FRONTEND_TAG="$(json_get rollbackFrontendTag)"
    SNAP_FRONTEND_IMAGE_ID="$(json_get rollbackFrontendImageId)"
    if [ -n "$SNAP_BACKEND_TAG" ] && [ -n "$SNAP_FRONTEND_TAG" ]; then
        SNAP_AVAILABLE=1
    else
        SNAP_AVAILABLE=0
    fi
    OLD_SNAP_CAPTURED_AT="$SNAP_CAPTURED_AT"
    OLD_SNAP_GIT_COMMIT="$SNAP_GIT_COMMIT"
    OLD_SNAP_GIT_COMMIT_SHORT="$SNAP_GIT_COMMIT_SHORT"
    OLD_SNAP_BACKEND_TAG="$SNAP_BACKEND_TAG"
    OLD_SNAP_BACKEND_IMAGE_ID="$SNAP_BACKEND_IMAGE_ID"
    OLD_SNAP_FRONTEND_TAG="$SNAP_FRONTEND_TAG"
    OLD_SNAP_FRONTEND_IMAGE_ID="$SNAP_FRONTEND_IMAGE_ID"
}

snapshot_values_for_state() {
    # If no fresh snapshot was captured, keep the previously persisted snapshot for the state file.
    if [ "$SNAP_AVAILABLE" -eq 1 ]; then
        return 0
    fi
    SNAP_CAPTURED_AT="$OLD_SNAP_CAPTURED_AT"
    SNAP_GIT_COMMIT="$OLD_SNAP_GIT_COMMIT"
    SNAP_GIT_COMMIT_SHORT="$OLD_SNAP_GIT_COMMIT_SHORT"
    SNAP_BACKEND_TAG="$OLD_SNAP_BACKEND_TAG"
    SNAP_BACKEND_IMAGE_ID="$OLD_SNAP_BACKEND_IMAGE_ID"
    SNAP_FRONTEND_TAG="$OLD_SNAP_FRONTEND_TAG"
    SNAP_FRONTEND_IMAGE_ID="$OLD_SNAP_FRONTEND_IMAGE_ID"
}

write_state() {
    [ "$DRY_RUN" -eq 1 ] && return 0
    mkdir -p "$STATE_DIR"
    tmp_file="${STATE_FILE}.tmp.$$"
    cat > "$tmp_file" <<EOF
{
  "scriptVersion": "$(json_escape "$SCRIPT_VERSION")",
  "updatedAt": "$(json_escape "$(now_utc)")",
  "knownGood": {
    "deployedAt": "$(json_escape "$KG_DEPLOYED_AT")",
    "gitCommit": "$(json_escape "$KG_GIT_COMMIT")",
    "gitCommitShort": "$(json_escape "$KG_GIT_COMMIT_SHORT")",
    "gitDirty": "$(json_escape "$KG_GIT_DIRTY")",
    "backendImageTag": "$(json_escape "$KG_BACKEND_IMAGE_TAG")",
    "backendImageId": "$(json_escape "$KG_BACKEND_IMAGE_ID")",
    "backendVersionTag": "$(json_escape "$KG_BACKEND_VERSION_TAG")",
    "frontendImageTag": "$(json_escape "$KG_FRONTEND_IMAGE_TAG")",
    "frontendImageId": "$(json_escape "$KG_FRONTEND_IMAGE_ID")",
    "frontendVersionTag": "$(json_escape "$KG_FRONTEND_VERSION_TAG")",
    "approvalRequired": $(json_bool "$KG_APPROVAL_REQUIRED"),
    "approvedBy": "$(json_escape "$KG_APPROVED_BY")",
    "approvalId": "$(json_escape "$KG_APPROVAL_ID")",
    "evalGateEnabled": $(json_bool "$KG_EVAL_GATE_ENABLED"),
    "evalGatePassed": $(json_bool_or_null "$KG_EVAL_GATE_PASSED"),
    "evalGateSuite": "$(json_escape "$KG_EVAL_GATE_SUITE")"
  },
  "previousKnownGood": {
    "prevDeployedAt": "$(json_escape "$PREV_DEPLOYED_AT")",
    "prevGitCommit": "$(json_escape "$PREV_GIT_COMMIT")",
    "prevGitCommitShort": "$(json_escape "$PREV_GIT_COMMIT_SHORT")",
    "prevGitDirty": "$(json_escape "$PREV_GIT_DIRTY")",
    "prevBackendImageTag": "$(json_escape "$PREV_BACKEND_IMAGE_TAG")",
    "prevBackendImageId": "$(json_escape "$PREV_BACKEND_IMAGE_ID")",
    "prevBackendVersionTag": "$(json_escape "$PREV_BACKEND_VERSION_TAG")",
    "prevFrontendImageTag": "$(json_escape "$PREV_FRONTEND_IMAGE_TAG")",
    "prevFrontendImageId": "$(json_escape "$PREV_FRONTEND_IMAGE_ID")",
    "prevFrontendVersionTag": "$(json_escape "$PREV_FRONTEND_VERSION_TAG")",
    "prevApprovalRequired": $(json_bool "$PREV_APPROVAL_REQUIRED"),
    "prevApprovedBy": "$(json_escape "$PREV_APPROVED_BY")",
    "prevApprovalId": "$(json_escape "$PREV_APPROVAL_ID")",
    "prevEvalGateEnabled": $(json_bool "$PREV_EVAL_GATE_ENABLED"),
    "prevEvalGatePassed": $(json_bool_or_null "$PREV_EVAL_GATE_PASSED"),
    "prevEvalGateSuite": "$(json_escape "$PREV_EVAL_GATE_SUITE")"
  },
  "lastAttempt": {
    "attemptStartedAt": "$(json_escape "$ATTEMPT_STARTED_AT")",
    "attemptFinishedAt": "$(json_escape "$ATTEMPT_FINISHED_AT")",
    "attemptMode": "$(json_escape "$ATTEMPT_MODE")",
    "attemptStatus": "$(json_escape "$ATTEMPT_STATUS")",
    "attemptGitCommit": "$(json_escape "$ATTEMPT_GIT_COMMIT")",
    "attemptGitCommitShort": "$(json_escape "$ATTEMPT_GIT_COMMIT_SHORT")",
    "attemptFailureStage": "$(json_escape "$ATTEMPT_FAILURE_STAGE")",
    "attemptFailureReason": "$(json_escape "$ATTEMPT_FAILURE_REASON")",
    "attemptFailureLog": "$(json_escape "$ATTEMPT_FAILURE_LOG")",
    "attemptApprovalRequired": $(json_bool "$ATTEMPT_APPROVAL_REQUIRED"),
    "attemptApprovedBy": "$(json_escape "$ATTEMPT_APPROVED_BY")",
    "attemptApprovalId": "$(json_escape "$ATTEMPT_APPROVAL_ID")",
    "attemptEvalGateEnabled": $(json_bool "$ATTEMPT_EVAL_GATE_ENABLED"),
    "attemptEvalGatePassed": $(json_bool_or_null "$ATTEMPT_EVAL_GATE_PASSED"),
    "attemptEvalGateExitCode": "$(json_escape "$ATTEMPT_EVAL_GATE_EXIT_CODE")",
    "attemptRolledBack": $(json_bool "$ATTEMPT_ROLLED_BACK"),
    "attemptRollbackSuccess": $(json_bool "$ATTEMPT_ROLLBACK_SUCCESS"),
    "attemptRollbackMessage": "$(json_escape "$ATTEMPT_ROLLBACK_MESSAGE")"
  },
  "rollbackSnapshot": {
    "rollbackCapturedAt": "$(json_escape "$SNAP_CAPTURED_AT")",
    "rollbackGitCommit": "$(json_escape "$SNAP_GIT_COMMIT")",
    "rollbackGitCommitShort": "$(json_escape "$SNAP_GIT_COMMIT_SHORT")",
    "rollbackBackendTag": "$(json_escape "$SNAP_BACKEND_TAG")",
    "rollbackBackendImageId": "$(json_escape "$SNAP_BACKEND_IMAGE_ID")",
    "rollbackFrontendTag": "$(json_escape "$SNAP_FRONTEND_TAG")",
    "rollbackFrontendImageId": "$(json_escape "$SNAP_FRONTEND_IMAGE_ID")"
  }
}
EOF
    mv "$tmp_file" "$STATE_FILE"
    ATTEMPT_FINISHED_AT="${ATTEMPT_FINISHED_AT:-$(now_utc)}"
}

# ---------- 1. Prerequisite checks ----------
command -v docker >/dev/null 2>&1 || fail "Docker CLI not found. Install Docker Engine or Docker Desktop first."
docker compose version >/dev/null 2>&1 || fail "Docker Compose v2 is required ('docker compose version' failed)."
if [ "$DRY_RUN" -eq 1 ] || [ "$DEPLOY_FAKE" = "1" ]; then
    log "dry-run/fake mode: skipping Docker daemon reachability check"
else
    docker info >/dev/null 2>&1 || fail "Docker daemon is not reachable. Start Docker Desktop / dockerd, then re-run this script."
fi

# ---------- 2. .env bootstrap + LLM key check ----------
if [ "$DRY_RUN" -eq 1 ] || [ "$DEPLOY_FAKE" = "1" ]; then
    log "dry-run/fake mode: skipping .env bootstrap and API key presence requirement"
else
    [ -f .env.example ] || fail ".env.example not found in $(pwd)"
    if [ ! -f .env ]; then
        cp .env.example .env
        log "Created .env from .env.example"
    fi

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
if [ "$DRY_RUN" -eq 1 ] || [ "$DEPLOY_FAKE" = "1" ]; then
    log "dry-run/fake mode: skipping host log directory creation/chown ($log_path)"
else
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
fi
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

# ---------- 4.5 Git + previous state ----------
git_commit="$(git rev-parse HEAD 2>/dev/null || true)"
git_short="$(git rev-parse --short HEAD 2>/dev/null || true)"
git_dirty="false"
if [ -n "$git_commit" ]; then
    if [ -n "$(git status --porcelain 2>/dev/null || true)" ]; then
        git_dirty="true"
    fi
else
    git_commit="unknown"
    git_short="unknown"
    git_dirty="unknown"
fi
load_state

# ---------- Helpers: snapshot / health / gate / rollback ----------
capture_snapshot() {
    SNAP_CAPTURED_AT="$TS"
    SNAP_GIT_COMMIT="${KG_GIT_COMMIT:-$git_commit}"
    SNAP_GIT_COMMIT_SHORT="${KG_GIT_COMMIT_SHORT:-$git_short}"
    SNAP_BACKEND_TAG=""
    SNAP_BACKEND_IMAGE_ID=""
    SNAP_FRONTEND_TAG=""
    SNAP_FRONTEND_IMAGE_ID=""
    SNAP_AVAILABLE=0

    local b_image_id f_image_id
    b_image_id="$(docker inspect -f '{{.Image}}' "$BACKEND_CONTAINER" 2>/dev/null || true)"
    f_image_id="$(docker inspect -f '{{.Image}}' "$FRONTEND_CONTAINER" 2>/dev/null || true)"
    if [ -z "$b_image_id" ]; then
        b_image_id="$(docker image inspect -f '{{.Id}}' "$BACKEND_IMAGE_DEFAULT" 2>/dev/null || true)"
    fi
    if [ -z "$f_image_id" ]; then
        f_image_id="$(docker image inspect -f '{{.Id}}' "$FRONTEND_IMAGE_DEFAULT" 2>/dev/null || true)"
    fi
    if [ -z "$b_image_id" ] && [ -n "$KG_BACKEND_IMAGE_ID" ]; then
        b_image_id="$KG_BACKEND_IMAGE_ID"
    fi
    if [ -z "$f_image_id" ] && [ -n "$KG_FRONTEND_IMAGE_ID" ]; then
        f_image_id="$KG_FRONTEND_IMAGE_ID"
    fi

    if [ -z "$b_image_id" ] || [ -z "$f_image_id" ]; then
        log "First deployment or previous image not found: skipping rollback snapshot (no rollback image will be available)."
        return 0
    fi

    SNAP_BACKEND_TAG="${BACKEND_ROLLBACK_REPO}:rollback-${TS}"
    SNAP_FRONTEND_TAG="${FRONTEND_ROLLBACK_REPO}:rollback-${TS}"
    SNAP_BACKEND_IMAGE_ID="$b_image_id"
    SNAP_FRONTEND_IMAGE_ID="$f_image_id"

    if [ "$DRY_RUN" -eq 1 ]; then
        log "dry-run: would snapshot backend image ${b_image_id} as ${SNAP_BACKEND_TAG}"
        log "dry-run: would snapshot frontend image ${f_image_id} as ${SNAP_FRONTEND_TAG}"
        SNAP_AVAILABLE=1
        return 0
    fi

    if docker tag "$b_image_id" "$SNAP_BACKEND_TAG" 2>/dev/null; then
        log "Snapshot: backend image ${b_image_id} -> ${SNAP_BACKEND_TAG}"
    else
        warn "failed to tag previous backend image as ${SNAP_BACKEND_TAG}; auto-rollback will be unavailable"
        SNAP_BACKEND_TAG=""
        SNAP_BACKEND_IMAGE_ID=""
    fi
    if docker tag "$f_image_id" "$SNAP_FRONTEND_TAG" 2>/dev/null; then
        log "Snapshot: frontend image ${f_image_id} -> ${SNAP_FRONTEND_TAG}"
    else
        warn "failed to tag previous frontend image as ${SNAP_FRONTEND_TAG}; auto-rollback will be unavailable"
        SNAP_FRONTEND_TAG=""
        SNAP_FRONTEND_IMAGE_ID=""
    fi
    if [ -n "$SNAP_BACKEND_TAG" ] && [ -n "$SNAP_FRONTEND_TAG" ]; then
        SNAP_AVAILABLE=1
    fi
}

HEALTH_FAILURE_REASON=""
wait_for_health() {
    # wait_for_health <timeoutSeconds>; returns 0 healthy, 1 failed/timeout (sets HEALTH_FAILURE_REASON)
    timeout="$1"
    deadline=$(( $(date +%s) + timeout ))
    last_report=0
    HEALTH_FAILURE_REASON=""
    log "Waiting for services to become healthy (timeout ${timeout}s)..."

    pairs=(
        "postgres:java-harness-postgres"
        "redis:java-harness-redis"
        "backend:java-harness-backend"
        "frontend:java-harness-frontend"
    )
    if [ "$BUNDLED_MYSQL" -eq 1 ]; then
        pairs=("mysql:java-harness-mysql" "${pairs[@]}")
    fi
    poll_seconds=3
    if [ "$DEPLOY_FAKE" = "1" ]; then
        poll_seconds=0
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
                    HEALTH_FAILURE_REASON="mysql-migrate failed (state: $migrate_state)"
                    echo "[deploy] ERROR: ${HEALTH_FAILURE_REASON}" >&2
                    docker "${compose[@]}" logs --tail=80 mysql-migrate || true
                    return 1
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
                    HEALTH_FAILURE_REASON="${svc} is unhealthy"
                    echo "[deploy] ERROR: ${HEALTH_FAILURE_REASON}" >&2
                    docker "${compose[@]}" ps || true
                    docker "${compose[@]}" logs --tail=80 "$svc" || true
                    return 1
                    ;;
                *)
                    all_ok=0
                    status="${status}${svc}=${health} "
                    ;;
            esac
        done

        if [ "$all_ok" -eq 1 ]; then
            log "All containers are healthy."
            return 0
        fi

        now=$(date +%s)
        if [ "$now" -ge "$deadline" ]; then
            HEALTH_FAILURE_REASON="Timed out waiting for services. Current status: ${status}"
            echo "[deploy] ERROR: ${HEALTH_FAILURE_REASON}" >&2
            docker "${compose[@]}" ps || true
            docker "${compose[@]}" logs --tail=80 backend || true
            return 1
        fi
        if [ $((now - last_report)) -ge 15 ]; then
            log "Waiting... ${status}"
            last_report=$now
        fi
        sleep "$poll_seconds"
    done
}

run_eval_gate() {
    [ -f scripts/eval-gate.sh ] || { log "ERROR: scripts/eval-gate.sh not found in $(pwd)"; return 1; }
    log "Running evaluation gate (suite ${EVAL_SUITE}, epochs ${EVAL_EPOCHS})..."
    eval_gate_args=(
        --base-url "$EVAL_BASE_URL"
        --suite "$EVAL_SUITE"
        --epochs "$EVAL_EPOCHS"
        --timeout-seconds "$EVAL_TIMEOUT"
        --report-dir "$EVAL_REPORT_DIR"
    )
    if [ "$EVAL_IGNORE_REGRESSION" -eq 1 ]; then
        eval_gate_args+=(--ignore-regression)
    fi
    eval_username="${EVAL_USERNAME:-$(trim "$(get_env_value EVAL_USERNAME)")}"
    eval_password="${EVAL_PASSWORD:-$(trim "$(get_env_value EVAL_PASSWORD)")}"
    set +e
    if [ -n "$eval_username" ] || [ -n "$eval_password" ]; then
        EVAL_USERNAME="$eval_username" EVAL_PASSWORD="$eval_password" \
            bash scripts/eval-gate.sh "${eval_gate_args[@]}"
    else
        bash scripts/eval-gate.sh "${eval_gate_args[@]}"
    fi
    gate_rc=$?
    set -e
    EVAL_GATE_EXIT_CODE="$gate_rc"
    if [ "$gate_rc" -ne 0 ]; then
        EVAL_GATE_PASSED="0"
        if [ "$gate_rc" -eq 2 ]; then
            printf '[deploy] ERROR: eval gate failed (timeout, exit 2)\n' >&2
        else
            printf '[deploy] ERROR: eval gate failed (exit %s)\n' "$gate_rc" >&2
        fi
        return 1
    fi
    EVAL_GATE_PASSED="1"
    log "Evaluation gate passed."
    return 0
}

perform_rollback() {
    # perform_rollback <auto|manual>; restores SNAP_* rollback images and waits for health.
    mode="$1"
    if [ -z "$SNAP_BACKEND_TAG" ] || [ -z "$SNAP_FRONTEND_TAG" ]; then
        log "ERROR: rollback snapshot unavailable (no previous backend/frontend image recorded)."
        return 1
    fi
    if ! docker image inspect "$SNAP_BACKEND_TAG" >/dev/null 2>&1; then
        log "ERROR: rollback image not found: ${SNAP_BACKEND_TAG}"
        return 1
    fi
    if ! docker image inspect "$SNAP_FRONTEND_TAG" >/dev/null 2>&1; then
        log "ERROR: rollback image not found: ${SNAP_FRONTEND_TAG}"
        return 1
    fi
    log "Rolling back (${mode}) to previous images: backend=${SNAP_BACKEND_TAG} frontend=${SNAP_FRONTEND_TAG}"
    log "NOTE: rollback is image-level only. Database volumes, data changes and DB migrations are NOT rolled back; review migrations manually."
    if ! docker tag "$SNAP_BACKEND_TAG" "$BACKEND_IMAGE_DEFAULT"; then
        log "ERROR: docker tag failed for ${SNAP_BACKEND_TAG}"
        return 1
    fi
    if ! docker tag "$SNAP_FRONTEND_TAG" "$FRONTEND_IMAGE_DEFAULT"; then
        log "ERROR: docker tag failed for ${SNAP_FRONTEND_TAG}"
        return 1
    fi
    log "Running: docker ${compose[*]} up -d --no-build --remove-orphans (rollback)"
    if ! docker "${compose[@]}" up -d --no-build --remove-orphans; then
        log "ERROR: docker compose up (rollback) failed."
        return 1
    fi
    if ! wait_for_health "$TIMEOUT_SECONDS"; then
        log "ERROR: rollback health check failed: ${HEALTH_FAILURE_REASON}"
        return 1
    fi
    log "Rollback health check passed."
    return 0
}

preserve_failure_logs() {
    stage="$1"
    reason="$2"
    [ "$DRY_RUN" -eq 1 ] && return 0
    mkdir -p "$STATE_DIR/logs"
    failure_log="$STATE_DIR/logs/${TS}-failed-${stage}.log"
    {
        echo "[deploy] failure stage=${stage} reason=${reason}"
        echo "--- container status/exit codes ---"
        docker inspect -f '{{.Name}} status={{.State.Status}} exit={{.State.ExitCode}} health={{if .State.Health}}{{.State.Health.Status}}{{else}}n/a{{end}}' "$BACKEND_CONTAINER" 2>&1 || true
        docker inspect -f '{{.Name}} status={{.State.Status}} exit={{.State.ExitCode}} health={{if .State.Health}}{{.State.Health.Status}}{{else}}n/a{{end}}' "$FRONTEND_CONTAINER" 2>&1 || true
        echo "--- docker compose ps ---"
        docker "${compose[@]}" ps 2>&1 || true
        echo "--- backend logs ---"
        docker "${compose[@]}" logs --tail=120 backend 2>&1 || true
        echo "--- frontend logs ---"
        docker "${compose[@]}" logs --tail=120 frontend 2>&1 || true
    } > "$failure_log" 2>&1 || true
    ATTEMPT_FAILURE_LOG="$failure_log"
    log "Preserved failed container status/exit codes/logs: ${failure_log}"
}

handle_deploy_failure() {
    stage="$1"
    reason="$2"
    ATTEMPT_STARTED_AT="${ATTEMPT_STARTED_AT:-$NOW_UTC}"
    ATTEMPT_FINISHED_AT="$(now_utc)"
    ATTEMPT_MODE="deploy"
    ATTEMPT_STATUS="failed"
    ATTEMPT_GIT_COMMIT="$git_commit"
    ATTEMPT_GIT_COMMIT_SHORT="$git_short"
    ATTEMPT_FAILURE_STAGE="$stage"
    ATTEMPT_FAILURE_REASON="$reason"
    ATTEMPT_APPROVAL_REQUIRED="$REQUIRE_APPROVAL"
    ATTEMPT_APPROVED_BY="$APPROVED_BY"
    ATTEMPT_APPROVAL_ID="$APPROVAL_ID"
    ATTEMPT_EVAL_GATE_ENABLED="$EVAL_GATE"
    ATTEMPT_EVAL_GATE_PASSED="${EVAL_GATE_PASSED:-}"
    ATTEMPT_EVAL_GATE_EXIT_CODE="${EVAL_GATE_EXIT_CODE:-}"
    ATTEMPT_ROLLED_BACK=0
    ATTEMPT_ROLLBACK_SUCCESS=0
    ATTEMPT_ROLLBACK_MESSAGE=""
    ATTEMPT_FAILURE_LOG=""

    preserve_failure_logs "$stage" "$reason"

    if [ "$NO_AUTO_ROLLBACK" -eq 1 ]; then
        ATTEMPT_ROLLBACK_MESSAGE="auto-rollback disabled by --no-auto-rollback; new containers may still be running"
        warn "Auto-rollback disabled (--no-auto-rollback); containers left as-is."
    elif [ "$SNAP_AVAILABLE" -eq 1 ]; then
        ATTEMPT_ROLLED_BACK=1
        log "Deployment failed at ${stage}; attempting automatic rollback to previous known-good images..."
        if perform_rollback "auto"; then
            ATTEMPT_ROLLBACK_SUCCESS=1
            ATTEMPT_STATUS="rolled-back"
            ATTEMPT_ROLLBACK_MESSAGE="rolled back to previous known-good images (${SNAP_BACKEND_TAG}, ${SNAP_FRONTEND_TAG}); health check passed; image-level rollback only (DB/data/migrations NOT rolled back)"
            printf '[deploy] ERROR: deployment failed (%s); ROLLED BACK to previous known-good images and rollback health check passed; exiting non-zero.\n' "$reason" >&2
        else
            ATTEMPT_ROLLBACK_SUCCESS=0
            ATTEMPT_STATUS="rollback-failed"
            ATTEMPT_ROLLBACK_MESSAGE="automatic rollback attempted but failed; services may be unhealthy and require manual intervention"
            printf '[deploy] ERROR: deployment failed (%s) AND automatic rollback failed; run --rollback manually and inspect logs.\n' "$reason" >&2
        fi
    else
        ATTEMPT_ROLLBACK_MESSAGE="no rollback snapshot available (first deploy or snapshot failed)"
        log "ERROR: no rollback snapshot available; cannot auto-rollback."
    fi

    snapshot_values_for_state
    write_state
}

NOW_UTC="$(now_utc)"

# ---------- 5. Manual rollback entry (--rollback) ----------
if [ "$ROLLBACK" -eq 1 ]; then
    if [ -z "$SNAP_BACKEND_TAG" ] || [ -z "$SNAP_FRONTEND_TAG" ]; then
        fail "No rollback snapshot found in ${STATE_FILE}; cannot --rollback. Deploy once with an existing known-good image first."
    fi
    log "Manual rollback requested: backend=${SNAP_BACKEND_TAG} frontend=${SNAP_FRONTEND_TAG}"
    log "NOTE: rollback is image-level only; database volumes/data/migrations are NOT rolled back."
    if [ "$DRY_RUN" -eq 1 ]; then
        if [ -n "$APPROVED_BY" ] || [ -n "$APPROVAL_ID" ]; then
            log "dry-run: approval required=${REQUIRE_APPROVAL} approvedBy=${APPROVED_BY:-<none>} approvalId=${APPROVAL_ID:-<none>}"
        fi
        docker image inspect "$SNAP_BACKEND_TAG" >/dev/null 2>&1 || fail "rollback image not found: ${SNAP_BACKEND_TAG}"
        docker image inspect "$SNAP_FRONTEND_TAG" >/dev/null 2>&1 || fail "rollback image not found: ${SNAP_FRONTEND_TAG}"
        log "dry-run: would run: docker tag ${SNAP_BACKEND_TAG} ${BACKEND_IMAGE_DEFAULT}"
        log "dry-run: would run: docker tag ${SNAP_FRONTEND_TAG} ${FRONTEND_IMAGE_DEFAULT}"
        log "dry-run: would run: docker ${compose[*]} up -d --no-build --remove-orphans"
        log "dry-run: would wait for health (timeout ${TIMEOUT_SECONDS}s)"
        log "dry-run: would update ${STATE_FILE} (lastAttempt mode=rollback)"
        log "dry-run complete: no containers, images, or state files were modified."
        exit 0
    fi

    ATTEMPT_STARTED_AT="$(now_utc)"
    ATTEMPT_MODE="rollback"
    ATTEMPT_STATUS="in-progress"
    ATTEMPT_GIT_COMMIT="$git_commit"
    ATTEMPT_GIT_COMMIT_SHORT="$git_short"
    ATTEMPT_FAILURE_STAGE=""
    ATTEMPT_FAILURE_REASON=""
    ATTEMPT_FAILURE_LOG=""
    ATTEMPT_APPROVAL_REQUIRED="$REQUIRE_APPROVAL"
    ATTEMPT_APPROVED_BY="$APPROVED_BY"
    ATTEMPT_APPROVAL_ID="$APPROVAL_ID"
    ATTEMPT_EVAL_GATE_ENABLED=0
    ATTEMPT_EVAL_GATE_PASSED=""
    ATTEMPT_EVAL_GATE_EXIT_CODE=""
    ATTEMPT_ROLLED_BACK=1
    ATTEMPT_ROLLBACK_SUCCESS=0
    ATTEMPT_ROLLBACK_MESSAGE=""

    if perform_rollback "manual"; then
        ATTEMPT_FINISHED_AT="$(now_utc)"
        ATTEMPT_STATUS="rolled-back"
        ATTEMPT_ROLLBACK_SUCCESS=1
        ATTEMPT_ROLLBACK_MESSAGE="manual rollback restored previous known-good images (${SNAP_BACKEND_TAG}, ${SNAP_FRONTEND_TAG}); health check passed; image-level rollback only (DB/data/migrations NOT rolled back)"

        # Swap previousKnownGood -> knownGood; old knownGood becomes previousKnownGood.
        RESTORE_DEPLOYED_AT="$PREV_DEPLOYED_AT"
        RESTORE_GIT_COMMIT="$PREV_GIT_COMMIT"
        RESTORE_GIT_COMMIT_SHORT="$PREV_GIT_COMMIT_SHORT"
        RESTORE_GIT_DIRTY="$PREV_GIT_DIRTY"
        RESTORE_BACKEND_IMAGE_TAG="$PREV_BACKEND_IMAGE_TAG"
        RESTORE_BACKEND_IMAGE_ID="$PREV_BACKEND_IMAGE_ID"
        RESTORE_BACKEND_VERSION_TAG="$PREV_BACKEND_VERSION_TAG"
        RESTORE_FRONTEND_IMAGE_TAG="$PREV_FRONTEND_IMAGE_TAG"
        RESTORE_FRONTEND_IMAGE_ID="$PREV_FRONTEND_IMAGE_ID"
        RESTORE_FRONTEND_VERSION_TAG="$PREV_FRONTEND_VERSION_TAG"
        RESTORE_APPROVAL_REQUIRED="$PREV_APPROVAL_REQUIRED"
        RESTORE_APPROVED_BY="$PREV_APPROVED_BY"
        RESTORE_APPROVAL_ID="$PREV_APPROVAL_ID"
        RESTORE_EVAL_GATE_ENABLED="$PREV_EVAL_GATE_ENABLED"
        RESTORE_EVAL_GATE_PASSED="$PREV_EVAL_GATE_PASSED"
        RESTORE_EVAL_GATE_SUITE="$PREV_EVAL_GATE_SUITE"

        PREV_DEPLOYED_AT="$KG_DEPLOYED_AT"
        PREV_GIT_COMMIT="$KG_GIT_COMMIT"
        PREV_GIT_COMMIT_SHORT="$KG_GIT_COMMIT_SHORT"
        PREV_GIT_DIRTY="$KG_GIT_DIRTY"
        PREV_BACKEND_IMAGE_TAG="$KG_BACKEND_IMAGE_TAG"
        PREV_BACKEND_IMAGE_ID="$KG_BACKEND_IMAGE_ID"
        PREV_BACKEND_VERSION_TAG="$KG_BACKEND_VERSION_TAG"
        PREV_FRONTEND_IMAGE_TAG="$KG_FRONTEND_IMAGE_TAG"
        PREV_FRONTEND_IMAGE_ID="$KG_FRONTEND_IMAGE_ID"
        PREV_FRONTEND_VERSION_TAG="$KG_FRONTEND_VERSION_TAG"
        PREV_APPROVAL_REQUIRED="$KG_APPROVAL_REQUIRED"
        PREV_APPROVED_BY="$KG_APPROVED_BY"
        PREV_APPROVAL_ID="$KG_APPROVAL_ID"
        PREV_EVAL_GATE_ENABLED="$KG_EVAL_GATE_ENABLED"
        PREV_EVAL_GATE_PASSED="$KG_EVAL_GATE_PASSED"
        PREV_EVAL_GATE_SUITE="$KG_EVAL_GATE_SUITE"

        if [ -n "$RESTORE_DEPLOYED_AT$RESTORE_GIT_COMMIT$RESTORE_BACKEND_IMAGE_ID" ]; then
            KG_DEPLOYED_AT="$RESTORE_DEPLOYED_AT"
            KG_GIT_COMMIT="$RESTORE_GIT_COMMIT"
            KG_GIT_COMMIT_SHORT="$RESTORE_GIT_COMMIT_SHORT"
            KG_GIT_DIRTY="$RESTORE_GIT_DIRTY"
            KG_BACKEND_IMAGE_TAG="$RESTORE_BACKEND_IMAGE_TAG"
            KG_BACKEND_IMAGE_ID="$RESTORE_BACKEND_IMAGE_ID"
            KG_BACKEND_VERSION_TAG="$RESTORE_BACKEND_VERSION_TAG"
            KG_FRONTEND_IMAGE_TAG="$RESTORE_FRONTEND_IMAGE_TAG"
            KG_FRONTEND_IMAGE_ID="$RESTORE_FRONTEND_IMAGE_ID"
            KG_FRONTEND_VERSION_TAG="$RESTORE_FRONTEND_VERSION_TAG"
            KG_APPROVAL_REQUIRED="$RESTORE_APPROVAL_REQUIRED"
            KG_APPROVED_BY="$RESTORE_APPROVED_BY"
            KG_APPROVAL_ID="$RESTORE_APPROVAL_ID"
            KG_EVAL_GATE_ENABLED="$RESTORE_EVAL_GATE_ENABLED"
            KG_EVAL_GATE_PASSED="$RESTORE_EVAL_GATE_PASSED"
            KG_EVAL_GATE_SUITE="$RESTORE_EVAL_GATE_SUITE"
        else
            KG_DEPLOYED_AT="${SNAP_CAPTURED_AT:-$(now_utc)}"
            KG_GIT_COMMIT="$SNAP_GIT_COMMIT"
            KG_GIT_COMMIT_SHORT="$SNAP_GIT_COMMIT_SHORT"
            KG_GIT_DIRTY="unknown"
            KG_BACKEND_IMAGE_TAG="$BACKEND_IMAGE_DEFAULT"
            KG_BACKEND_IMAGE_ID="$SNAP_BACKEND_IMAGE_ID"
            KG_BACKEND_VERSION_TAG=""
            KG_FRONTEND_IMAGE_TAG="$FRONTEND_IMAGE_DEFAULT"
            KG_FRONTEND_IMAGE_ID="$SNAP_FRONTEND_IMAGE_ID"
            KG_FRONTEND_VERSION_TAG=""
            KG_APPROVAL_REQUIRED="$REQUIRE_APPROVAL"
            KG_APPROVED_BY="$APPROVED_BY"
            KG_APPROVAL_ID="$APPROVAL_ID"
            KG_EVAL_GATE_ENABLED=0
            KG_EVAL_GATE_PASSED=""
            KG_EVAL_GATE_SUITE=""
        fi
        write_state
        printf '\n%s\n' "Rollback completed successfully (image-level only; database was not rolled back)."
        printf '  Restored images: backend=%s frontend=%s\n' "$SNAP_BACKEND_TAG" "$SNAP_FRONTEND_TAG"
        printf '  Deploy state:    %s\n' "$STATE_FILE"
        printf '  Frontend (UI):   http://localhost:%s\n' "$frontend_port"
        printf '  Backend health:  http://127.0.0.1:%s/actuator/health\n' "$backend_port"
        exit 0
    else
        ATTEMPT_FINISHED_AT="$(now_utc)"
        ATTEMPT_STATUS="rollback-failed"
        ATTEMPT_ROLLBACK_SUCCESS=0
        ATTEMPT_ROLLBACK_MESSAGE="manual rollback failed; services may be unhealthy; inspect logs and retry when Docker is healthy"
        write_state
        printf '[deploy] ERROR: manual rollback failed; services may be unhealthy. Inspect logs and retry.\n' >&2
        exit 1
    fi
fi

# ---------- 6. Dry-run: print plan without modifying anything ----------
if [ "$DRY_RUN" -eq 1 ]; then
    log "=== DRY RUN: no containers, images, or state files will be modified ==="
    log "scriptVersion=${SCRIPT_VERSION} timestamp=${TS}"
    log "approval: required=${REQUIRE_APPROVAL} approvedBy=${APPROVED_BY:-<none>} approvalId=${APPROVAL_ID:-<none>}"
    log "git: commit=${git_commit} short=${git_short} dirty=${git_dirty}"
    capture_snapshot
    if [ "$SNAP_AVAILABLE" -eq 1 ]; then
        log "rollback snapshot plan: backend=${SNAP_BACKEND_TAG} frontend=${SNAP_FRONTEND_TAG}"
        log "auto-rollback on failure: $([ "$NO_AUTO_ROLLBACK" -eq 1 ] && printf 'disabled (--no-auto-rollback)' || printf 'enabled (uses snapshot above)')"
    else
        log "rollback snapshot plan: none (first deployment or previous image not found)"
        log "auto-rollback on failure: unavailable (no snapshot)"
    fi
    if [ "$NO_BUILD" -eq 1 ]; then
        log "dry-run: would run: docker ${compose[*]} up -d --remove-orphans"
    else
        log "dry-run: would run: docker ${compose[*]} up -d --remove-orphans --build"
    fi
    log "dry-run: would wait for health (timeout ${TIMEOUT_SECONDS}s)"
    if [ "$EVAL_GATE" -eq 1 ]; then
        log "dry-run: would run eval gate (suite=${EVAL_SUITE}, epochs=${EVAL_EPOCHS}, base-url=${EVAL_BASE_URL}, report-dir=${EVAL_REPORT_DIR}); on failure auto-rollback=$([ "$NO_AUTO_ROLLBACK" -eq 1 ] && printf 'disabled' || printf 'enabled')"
    else
        log "dry-run: eval gate disabled"
    fi
    log "dry-run: would tag successful images with version suffix '${git_short}' (or timestamp if git unavailable)"
    log "dry-run: would write deploy state to ${STATE_FILE} (knownGood updated only on success; failure records lastAttempt)"
    log "dry-run: manual rollback entry would restore ${SNAP_BACKEND_TAG:-<none>} / ${SNAP_FRONTEND_TAG:-<none>} with image-level rollback only"
    log "dry-run complete: no containers, images, or state files were modified."
    exit 0
fi

# ---------- 7. Real/fake deploy: snapshot then build + start ----------
NOW_UTC="$(now_utc)"
ATTEMPT_STARTED_AT="$NOW_UTC"
capture_snapshot
if [ "$REQUIRE_APPROVAL" -eq 1 ]; then
    log "Approval gate satisfied: approvedBy=${APPROVED_BY:-<none>} approvalId=${APPROVAL_ID:-<none>}"
elif [ -n "$APPROVED_BY" ] || [ -n "$APPROVAL_ID" ]; then
    log "Approval info: approvedBy=${APPROVED_BY:-<none>} approvalId=${APPROVAL_ID:-<none>}"
fi

up_args=(up -d --remove-orphans)
if [ "$NO_BUILD" -eq 1 ]; then
    log "Running: docker ${compose[*]} ${up_args[*]}"
else
    up_args+=(--build)
    log "Running: docker ${compose[*]} ${up_args[*]}"
fi
set +e
docker "${compose[@]}" "${up_args[@]}"
up_rc=$?
set -e
if [ "$up_rc" -ne 0 ]; then
    handle_deploy_failure "compose-up" "docker compose up failed (exit ${up_rc})"
    exit 1
fi

# ---------- 8. Wait for health ----------
if ! wait_for_health "$TIMEOUT_SECONDS"; then
    handle_deploy_failure "health" "$HEALTH_FAILURE_REASON"
    exit 1
fi

# ---------- 8.5 Optional evaluation gate (after health, before success summary) ----------
if [ "$EVAL_GATE" -eq 1 ]; then
    if ! run_eval_gate; then
        handle_deploy_failure "eval-gate" "eval gate failed (exit ${EVAL_GATE_EXIT_CODE:-unknown})"
        exit 1
    fi
fi

# ---------- 9. Success: version tags + state update ----------
new_b_id="$(docker inspect -f '{{.Image}}' "$BACKEND_CONTAINER" 2>/dev/null || true)"
new_b_name="$(docker inspect -f '{{.Config.Image}}' "$BACKEND_CONTAINER" 2>/dev/null || true)"
new_f_id="$(docker inspect -f '{{.Image}}' "$FRONTEND_CONTAINER" 2>/dev/null || true)"
new_f_name="$(docker inspect -f '{{.Config.Image}}' "$FRONTEND_CONTAINER" 2>/dev/null || true)"
[ -n "$new_b_name" ] || new_b_name="$BACKEND_IMAGE_DEFAULT"
[ -n "$new_f_name" ] || new_f_name="$FRONTEND_IMAGE_DEFAULT"

version_suffix="$git_short"
if [ -z "$version_suffix" ] || [ "$version_suffix" = "unknown" ]; then
    version_suffix="$TS"
fi
new_b_version_tag="${BACKEND_ROLLBACK_REPO}:${version_suffix}"
new_f_version_tag="${FRONTEND_ROLLBACK_REPO}:${version_suffix}"
if [ -n "$new_b_id" ]; then
    if docker tag "$new_b_id" "$new_b_version_tag" 2>/dev/null; then
        log "Versioned new backend image as ${new_b_version_tag}"
    else
        warn "failed to tag new backend image as ${new_b_version_tag}; version tag not recorded"
        new_b_version_tag=""
    fi
else
    warn "could not inspect new backend container image id; version tag skipped"
    new_b_version_tag=""
fi
if [ -n "$new_f_id" ]; then
    if docker tag "$new_f_id" "$new_f_version_tag" 2>/dev/null; then
        log "Versioned new frontend image as ${new_f_version_tag}"
    else
        warn "failed to tag new frontend image as ${new_f_version_tag}; version tag not recorded"
        new_f_version_tag=""
    fi
else
    warn "could not inspect new frontend container image id; version tag skipped"
    new_f_version_tag=""
fi

# previousKnownGood = old knownGood (before overwriting)
PREV_DEPLOYED_AT="$KG_DEPLOYED_AT"
PREV_GIT_COMMIT="$KG_GIT_COMMIT"
PREV_GIT_COMMIT_SHORT="$KG_GIT_COMMIT_SHORT"
PREV_GIT_DIRTY="$KG_GIT_DIRTY"
PREV_BACKEND_IMAGE_TAG="$KG_BACKEND_IMAGE_TAG"
PREV_BACKEND_IMAGE_ID="$KG_BACKEND_IMAGE_ID"
PREV_BACKEND_VERSION_TAG="$KG_BACKEND_VERSION_TAG"
PREV_FRONTEND_IMAGE_TAG="$KG_FRONTEND_IMAGE_TAG"
PREV_FRONTEND_IMAGE_ID="$KG_FRONTEND_IMAGE_ID"
PREV_FRONTEND_VERSION_TAG="$KG_FRONTEND_VERSION_TAG"
PREV_APPROVAL_REQUIRED="$KG_APPROVAL_REQUIRED"
PREV_APPROVED_BY="$KG_APPROVED_BY"
PREV_APPROVAL_ID="$KG_APPROVAL_ID"
PREV_EVAL_GATE_ENABLED="$KG_EVAL_GATE_ENABLED"
PREV_EVAL_GATE_PASSED="$KG_EVAL_GATE_PASSED"
PREV_EVAL_GATE_SUITE="$KG_EVAL_GATE_SUITE"

KG_DEPLOYED_AT="$(now_utc)"
KG_GIT_COMMIT="$git_commit"
KG_GIT_COMMIT_SHORT="$git_short"
KG_GIT_DIRTY="$git_dirty"
KG_BACKEND_IMAGE_TAG="$new_b_name"
KG_BACKEND_IMAGE_ID="$new_b_id"
KG_BACKEND_VERSION_TAG="$new_b_version_tag"
KG_FRONTEND_IMAGE_TAG="$new_f_name"
KG_FRONTEND_IMAGE_ID="$new_f_id"
KG_FRONTEND_VERSION_TAG="$new_f_version_tag"
KG_APPROVAL_REQUIRED="$REQUIRE_APPROVAL"
KG_APPROVED_BY="$APPROVED_BY"
KG_APPROVAL_ID="$APPROVAL_ID"
KG_EVAL_GATE_ENABLED="$EVAL_GATE"
if [ "$EVAL_GATE" -eq 1 ]; then
    KG_EVAL_GATE_PASSED="$EVAL_GATE_PASSED"
    KG_EVAL_GATE_SUITE="$EVAL_SUITE"
else
    KG_EVAL_GATE_PASSED=""
    KG_EVAL_GATE_SUITE=""
fi

ATTEMPT_FINISHED_AT="$(now_utc)"
ATTEMPT_MODE="deploy"
ATTEMPT_STATUS="success"
ATTEMPT_GIT_COMMIT="$git_commit"
ATTEMPT_GIT_COMMIT_SHORT="$git_short"
ATTEMPT_FAILURE_STAGE=""
ATTEMPT_FAILURE_REASON=""
ATTEMPT_FAILURE_LOG=""
ATTEMPT_APPROVAL_REQUIRED="$REQUIRE_APPROVAL"
ATTEMPT_APPROVED_BY="$APPROVED_BY"
ATTEMPT_APPROVAL_ID="$APPROVAL_ID"
ATTEMPT_EVAL_GATE_ENABLED="$EVAL_GATE"
ATTEMPT_EVAL_GATE_PASSED="$KG_EVAL_GATE_PASSED"
ATTEMPT_EVAL_GATE_EXIT_CODE="${EVAL_GATE_EXIT_CODE:-}"
ATTEMPT_ROLLED_BACK=0
ATTEMPT_ROLLBACK_SUCCESS=0
ATTEMPT_ROLLBACK_MESSAGE=""
snapshot_values_for_state
write_state

# ---------- 10. Summary ----------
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
printf '  Deploy state:    %s\n' "$STATE_FILE"
if [ -n "$KG_BACKEND_VERSION_TAG" ] || [ -n "$KG_FRONTEND_VERSION_TAG" ]; then
    printf '  Image tags:      %s / %s\n' "${KG_BACKEND_VERSION_TAG:--}" "${KG_FRONTEND_VERSION_TAG:--}"
fi
if [ -n "$SNAP_BACKEND_TAG" ] && [ -n "$SNAP_FRONTEND_TAG" ]; then
    printf '  Rollback images: %s / %s\n' "$SNAP_BACKEND_TAG" "$SNAP_FRONTEND_TAG"
fi
printf '  Rollback:        bash deploy.sh --rollback   (image-level only; DB/data/migrations NOT rolled back)\n'
printf '  Docs:            docs/deployment.md\n'
