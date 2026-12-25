#!/usr/bin/env bash
# ============================================================
# Automated safety tests for deploy.sh (release approval, deploy state,
# version tags, snapshot + auto rollback, manual --rollback, --dry-run).
#
# Uses a fake `docker` in PATH, temporary workspaces, DEPLOY_FAKE=1 and a
# temporary DEPLOY_STATE_DIR. It NEVER calls a real Docker daemon and never
# modifies containers/images or the repository .deploy-state directory.
#
# Usage:
#   bash scripts/test-deploy-safety.sh
# ============================================================
set -euo pipefail

REPO_DIR="$(cd "$(dirname "$0")/.." && pwd)"
TMP_ROOT="$(mktemp -d "${TMPDIR:-/tmp}/java-harness-deploy-test.XXXXXX")"
trap 'rm -rf "$TMP_ROOT"' EXIT

PASS=0
FAIL=0
pass() { PASS=$((PASS + 1)); printf '[PASS] %s\n' "$*"; }
fail_test() { FAIL=$((FAIL + 1)); printf '[FAIL] %s\n' "$*" >&2; }

assert_file_exists() {
    if [ -e "$1" ]; then pass "$2"; else fail_test "$2 (missing file: $1)"; fi
}
assert_file_missing() {
    if [ ! -e "$1" ]; then pass "$2"; else fail_test "$2 (unexpected file: $1)"; fi
}
assert_contains_file() {
    if [ -f "$1" ] && grep -qF -- "$2" "$1"; then pass "$3"; else fail_test "$3 (missing: $2 in $1)"; fi
}
assert_not_contains_file() {
    if [ -f "$1" ] && ! grep -qF -- "$2" "$1"; then pass "$3"; else fail_test "$3 (unexpected: $2 in $1)"; fi
}
assert_contains_text() {
    if printf '%s' "$1" | grep -qF -- "$2"; then pass "$3"; else fail_test "$3 (missing: $2)"; fi
}
assert_not_contains_text() {
    if ! printf '%s' "$1" | grep -qF -- "$2"; then pass "$3"; else fail_test "$3 (unexpected: $2)"; fi
}
assert_eq() {
    if [ "$1" = "$2" ]; then pass "$3"; else fail_test "$3 (expected [$2], got [$1])"; fi
}
assert_ne() {
    if [ "$1" != "$2" ]; then pass "$3"; else fail_test "$3 (expected non-zero, got [$1])"; fi
}
assert_json_valid() {
    if command -v python3 >/dev/null 2>&1; then
        if python3 -c 'import json,sys; json.load(open(sys.argv[1], encoding="utf-8"))' "$1" >/dev/null 2>&1; then
            pass "$2"
        else
            fail_test "$2 (invalid JSON: $1)"
        fi
    else
        pass "$2 (python3 unavailable; skipped JSON parse)"
    fi
}

# ---------- fake docker ----------
FAKE_DOCKER="$TMP_ROOT/fake-docker"
cat > "$FAKE_DOCKER" <<'FAKE'
#!/usr/bin/env bash
set -u
printf 'docker %s\n' "$*" >> "${FAKE_DOCKER_LOG:?}"
state_dir="${FAKE_DOCKER_STATE:?}"
mkdir -p "$state_dir"
scenario="${FAKE_SCENARIO:-existing}"
up_count="$(cat "$state_dir/up-count" 2>/dev/null || echo 0)"

if [ "$1" = "compose" ] && [ "$2" = "version" ]; then
    exit 0
fi

if [ "$1" = "compose" ]; then
    all=" $* "
    case "$all" in
        *" config "*) exit 0 ;;
        *" up "*)
            up_count=$((up_count + 1))
            echo "$up_count" > "$state_dir/up-count"
            if [ "${FAKE_UP_FAIL:-0}" = "1" ] && [ "$up_count" = "1" ]; then
                echo "fake docker compose up failed" >&2
                exit 1
            fi
            exit 0
            ;;
        *" ps "*) echo "fake compose ps"; exit 0 ;;
        *" logs "*) echo "fake compose logs (tail)"; exit 0 ;;
        *) exit 0 ;;
    esac
fi

if [ "$1" = "info" ]; then
    exit 0
fi

if [ "$1" = "tag" ]; then
    exit 0
fi

if [ "$1" = "image" ] && [ "$2" = "inspect" ]; then
    name="${@: -1}"
    case "$name" in
        *rollback*)
            if [ "${FAKE_ROLLBACK_TAG_EXISTS:-1}" = "1" ]; then
                echo "sha256:rollback"
                exit 0
            fi
            exit 1
            ;;
        *java-harness-backend*|*java-harness-frontend*)
            if [ "$scenario" = "first-deploy" ]; then
                exit 1
            fi
            echo "sha256:image-existing"
            exit 0
            ;;
    esac
    exit 1
fi

if [ "$1" = "inspect" ]; then
    fmt="${3:-}"
    name="${@: -1}"
    case "$fmt" in
        *'{{.Image}}'*)
            if [ "$up_count" -ge 1 ]; then
                case "$name" in
                    *backend*) echo "sha256:newbackend" ;;
                    *frontend*) echo "sha256:newfrontend" ;;
                    *) echo "sha256:newother" ;;
                esac
                exit 0
            fi
            if [ "$scenario" = "first-deploy" ]; then
                exit 1
            fi
            case "$name" in
                *backend*) echo "sha256:oldbackend" ;;
                *frontend*) echo "sha256:oldfrontend" ;;
                *) echo "sha256:oldother" ;;
            esac
            exit 0
            ;;
        *'{{.Config.Image}}'*)
            case "$name" in
                *backend*) echo "java-harness-backend:latest" ;;
                *frontend*) echo "java-harness-frontend:latest" ;;
                *) echo "java-harness-other:latest" ;;
            esac
            exit 0
            ;;
        *'{{.State.Status}} {{.State.ExitCode}}'*)
            echo "exited 0"
            exit 0
            ;;
        *'status={{.State.Status}}'*)
            echo "${name} status=running exit=0 health=healthy"
            exit 0
            ;;
        *'{{if .State.Health}}'*)
            if [ "${FAKE_ROLLBACK_HEALTH_FAIL:-0}" = "1" ] && [ "$up_count" -ge 2 ] && [ "$name" = "java-harness-backend" ]; then
                echo "unhealthy"
                exit 0
            fi
            if [ "${FAKE_HEALTH_FAIL:-0}" = "1" ] && [ "$up_count" -le 1 ] && [ "$name" = "java-harness-backend" ]; then
                echo "unhealthy"
                exit 0
            fi
            echo "healthy"
            exit 0
            ;;
    esac
    exit 0
fi

exit 0
FAKE
chmod +x "$FAKE_DOCKER"

WS_DIR=""
make_workspace() {
    name="$1"
    WS_DIR="$TMP_ROOT/$name/workspace"
    mkdir -p "$WS_DIR/scripts" "$WS_DIR/bin"
    cp "$REPO_DIR/deploy.sh" "$WS_DIR/deploy.sh"
    cp "$REPO_DIR/docker-compose.yml" "$WS_DIR/docker-compose.yml"
    cp "$REPO_DIR/docker-compose.bundled-mysql.yml" "$WS_DIR/docker-compose.bundled-mysql.yml"
    cp "$FAKE_DOCKER" "$WS_DIR/bin/docker"
    chmod +x "$WS_DIR/bin/docker" "$WS_DIR/deploy.sh"
    cat > "$WS_DIR/scripts/eval-gate.sh" <<'GATE'
#!/usr/bin/env bash
echo "[eval-gate] stub exit=${FAKE_EVAL_GATE_EXIT:-0}"
exit "${FAKE_EVAL_GATE_EXIT:-0}"
GATE
    chmod +x "$WS_DIR/scripts/eval-gate.sh"
}

run_case() {
    # run_case <workspace> <scenario> <docker-log> <extra-env-string> [deploy args...]
    rdir="$1"
    scenario="$2"
    dlog="$3"
    extra_env="$4"
    shift 4
    mkdir -p "$rdir/fake-docker-state"
    (
        cd "$rdir"
        env DEPLOY_FAKE=1 \
            DEPLOY_STATE_DIR="$rdir/.deploy-state" \
            DEPLOY_TIMESTAMP="20260101T000000Z" \
            FAKE_DOCKER_LOG="$dlog" \
            FAKE_DOCKER_STATE="$rdir/fake-docker-state" \
            FAKE_SCENARIO="$scenario" \
            $extra_env \
            PATH="$rdir/bin:$PATH" \
            bash deploy.sh "$@" > "$rdir/output.log" 2>&1
    )
}

call_deploy() {
    set +e
    run_case "$@"
    rc=$?
    set -e
    printf '%s' "$rc"
}

init_git_repo() {
    gdir="$1"
    (
        cd "$gdir"
        git init -q
        git -c user.email=test@example.test -c user.name=test add -A
        git -c user.email=test@example.test -c user.name=test commit -qm init
    )
}

# ------------------------------------------------------------
# 1) bash syntax
if bash -n "$REPO_DIR/deploy.sh" 2>/dev/null; then
    pass "deploy.sh bash -n syntax check"
else
    fail_test "deploy.sh bash -n syntax check"
fi

# ------------------------------------------------------------
# 2) default dry-run: prints plan, modifies nothing
make_workspace dry_run_default; dir="$WS_DIR"; dlog="$dir/docker.log"
rc="$(call_deploy "$dir" existing "$dlog" "" --dry-run)"
out="$(cat "$dir/output.log")"
assert_eq "$rc" "0" "dry-run default exits 0"
assert_contains_text "$out" "DRY RUN: no containers, images, or state files will be modified" "dry-run prints no-modify banner"
assert_contains_text "$out" "approval: required=0" "dry-run prints approval check"
assert_contains_text "$out" "would snapshot backend image sha256:oldbackend" "dry-run prints backend snapshot plan"
assert_contains_text "$out" "would run: docker compose -f docker-compose.yml up -d --remove-orphans --build" "dry-run prints compose up plan"
assert_contains_text "$out" "dry-run complete: no containers, images, or state files were modified" "dry-run prints completion"
assert_file_missing "$dir/.deploy-state" "dry-run does not create .deploy-state"
assert_not_contains_file "$dlog" " tag " "dry-run performs no docker tag"
assert_not_contains_file "$dlog" " up " "dry-run performs no docker compose up"

# ------------------------------------------------------------
# 3) --require-approval without approver fails before touching anything
make_workspace approval_missing; dir="$WS_DIR"; dlog="$dir/docker.log"
rc="$(call_deploy "$dir" existing "$dlog" "" --dry-run --require-approval)"
out="$(cat "$dir/output.log")"
assert_ne "$rc" "0" "require-approval without approver exits non-zero"
assert_contains_text "$out" "requires a non-empty approver or approval id" "require-approval error explains missing approver"
assert_file_missing "$dir/.deploy-state" "rejected approval does not create state"
assert_file_missing "$dlog" "rejected approval makes no docker calls"

# ------------------------------------------------------------
# 4) --require-approval accepts env DEPLOY_APPROVAL_ID in dry-run
make_workspace approval_env; dir="$WS_DIR"; dlog="$dir/docker.log"
rc="$(call_deploy "$dir" existing "$dlog" "DEPLOY_APPROVAL_ID=REL-123" --dry-run --require-approval)"
out="$(cat "$dir/output.log")"
assert_eq "$rc" "0" "require-approval with DEPLOY_APPROVAL_ID dry-run exits 0"
assert_contains_text "$out" "approval: required=1 approvedBy=<none> approvalId=REL-123" "dry-run prints approval id from env"
assert_file_missing "$dir/.deploy-state" "approval dry-run does not create state"

# ------------------------------------------------------------
# 5) --approved-by accepted; --rollback + --eval-gate rejected
make_workspace approval_by; dir="$WS_DIR"; dlog="$dir/docker.log"
rc="$(call_deploy "$dir" existing "$dlog" "" --dry-run --require-approval --approved-by alice)"
out="$(cat "$dir/output.log")"
assert_eq "$rc" "0" "require-approval with --approved-by dry-run exits 0"
assert_contains_text "$out" "approval: required=1 approvedBy=alice approvalId=<none>" "dry-run prints approvedBy"

make_workspace rollback_eval_combo; dir="$WS_DIR"; dlog="$dir/docker.log"
rc="$(call_deploy "$dir" existing "$dlog" "" --rollback --eval-gate)"
out="$(cat "$dir/output.log")"
assert_ne "$rc" "0" "--rollback + --eval-gate rejected"
assert_contains_text "$out" "cannot be combined with --eval-gate" "rollback combo error message"
assert_file_missing "$dlog" "rejected argument combo makes no docker calls"

# ------------------------------------------------------------
# 6) --rollback with no state fails clearly
make_workspace rollback_no_state; dir="$WS_DIR"; dlog="$dir/docker.log"
rc="$(call_deploy "$dir" existing "$dlog" "" --rollback --dry-run)"
out="$(cat "$dir/output.log")"
assert_ne "$rc" "0" "--rollback without state exits non-zero"
assert_contains_text "$out" "No rollback snapshot found" "--rollback without state explains missing snapshot"
assert_file_missing "$dir/.deploy-state" "--rollback without state does not create state"

# ------------------------------------------------------------
# 7) healthy deploy with approval + eval gate records versioned state + snapshot
make_workspace healthy_deploy; dir="$WS_DIR"; dlog="$dir/docker.log"
init_git_repo "$dir"
short_sha="$(git -C "$dir" rev-parse --short HEAD)"
rc="$(call_deploy "$dir" existing "$dlog" "FAKE_EVAL_GATE_EXIT=0" --require-approval --approved-by alice --approval-id REL-1 --eval-gate)"
out="$(cat "$dir/output.log")"
state="$dir/.deploy-state/state.json"
assert_eq "$rc" "0" "healthy deploy + eval gate exits 0"
assert_contains_text "$out" "Snapshot: backend image sha256:oldbackend -> java-harness-backend:rollback-20260101T000000Z" "healthy deploy snapshots previous backend image"
assert_contains_text "$out" "Snapshot: frontend image sha256:oldfrontend -> java-harness-frontend:rollback-20260101T000000Z" "healthy deploy snapshots previous frontend image"
assert_contains_text "$out" "Versioned new backend image as java-harness-backend:${short_sha}" "healthy deploy version-tags new image with git short sha"
assert_contains_text "$out" "Evaluation gate passed." "healthy deploy runs and passes eval gate"
assert_contains_text "$out" "Deployment completed successfully." "healthy deploy prints success summary"
assert_contains_text "$out" "Rollback:        bash deploy.sh --rollback" "summary documents rollback entry"
assert_file_exists "$state" "healthy deploy writes state.json"
assert_json_valid "$state" "state.json is valid JSON"
assert_contains_file "$state" '"scriptVersion": "deploy-v2"' "state records script version"
assert_contains_file "$state" "\"gitCommitShort\": \"${short_sha}\"" "state records git short sha"
assert_contains_file "$state" '"gitDirty":' "state records git dirty flag"
assert_contains_file "$state" '"approvalRequired": true' "state records approval required"
assert_contains_file "$state" '"approvedBy": "alice"' "state records approver"
assert_contains_file "$state" '"approvalId": "REL-1"' "state records approval id"
assert_contains_file "$state" '"evalGateEnabled": true' "state records eval gate enabled"
assert_contains_file "$state" '"evalGatePassed": true' "state records eval gate passed"
assert_contains_file "$state" '"evalGateSuite": "conversation-understanding"' "state records eval gate suite"
assert_contains_file "$state" '"attemptStatus": "success"' "state records successful attempt"
assert_contains_file "$state" '"backendImageId": "sha256:newbackend"' "state records new backend image id"
assert_contains_file "$state" '"frontendImageId": "sha256:newfrontend"' "state records new frontend image id"
assert_contains_file "$state" "\"backendVersionTag\": \"java-harness-backend:${short_sha}\"" "state records backend version tag"
assert_contains_file "$state" "\"frontendVersionTag\": \"java-harness-frontend:${short_sha}\"" "state records frontend version tag"
assert_contains_file "$state" '"rollbackBackendTag": "java-harness-backend:rollback-20260101T000000Z"' "state records rollback backend tag"
assert_contains_file "$state" '"rollbackFrontendTag": "java-harness-frontend:rollback-20260101T000000Z"' "state records rollback frontend tag"
assert_contains_file "$state" '"rollbackBackendImageId": "sha256:oldbackend"' "state records rollback backend image id"
assert_contains_file "$dlog" "docker tag sha256:oldbackend java-harness-backend:rollback-20260101T000000Z" "docker tag called for backend rollback snapshot"
assert_contains_file "$dlog" "docker tag sha256:newbackend java-harness-backend:${short_sha}" "docker tag called for backend version tag"
assert_contains_file "$dlog" "up -d --remove-orphans --build" "healthy deploy runs compose up --build"

# ------------------------------------------------------------
# 8) first deploy: skip snapshot, no rollback available
make_workspace first_deploy; dir="$WS_DIR"; dlog="$dir/docker.log"
rc="$(call_deploy "$dir" first-deploy "$dlog" "" )"
out="$(cat "$dir/output.log")"
state="$dir/.deploy-state/state.json"
assert_eq "$rc" "0" "first deploy exits 0"
assert_contains_text "$out" "First deployment or previous image not found: skipping rollback snapshot" "first deploy logs skipped snapshot"
assert_contains_text "$out" "Deployment completed successfully." "first deploy prints success"
assert_contains_file "$state" '"rollbackBackendTag": ""' "first deploy records empty rollback snapshot tag"
assert_contains_file "$state" '"gitCommit": "unknown"' "first deploy without git records unknown commit"
assert_contains_file "$state" '"backendVersionTag": "java-harness-backend:20260101T000000Z"' "first deploy falls back to timestamp version tag"
rc="$(call_deploy "$dir" existing "$dir/rollback.log" "" --rollback --dry-run)"
out="$(cat "$dir/output.log")"
assert_ne "$rc" "0" "rollback after first deploy (no snapshot) exits non-zero"
assert_contains_text "$out" "No rollback snapshot found" "rollback after first deploy explains missing snapshot"

# ------------------------------------------------------------
# 9) health failure auto-rolls back and preserves failed logs/exit codes
make_workspace health_fail_rollback; dir="$WS_DIR"; dlog="$dir/docker.log"
rc="$(call_deploy "$dir" existing "$dlog" "FAKE_HEALTH_FAIL=1" )"
out="$(cat "$dir/output.log")"
state="$dir/.deploy-state/state.json"
assert_ne "$rc" "0" "health failure exits non-zero"
assert_contains_text "$out" "attempting automatic rollback" "health failure triggers automatic rollback"
assert_contains_text "$out" "Rolling back (auto)" "health failure logs rollback target"
assert_contains_text "$out" "Rollback health check passed" "rollback health check passes"
assert_contains_text "$out" "ROLLED BACK to previous known-good images" "health failure reports rollback success"
assert_contains_file "$dlog" "docker tag java-harness-backend:rollback-20260101T000000Z java-harness-backend:latest" "rollback retags backend image"
assert_contains_file "$dlog" "up -d --no-build --remove-orphans" "rollback runs compose up --no-build"
assert_file_exists "$state" "health failure still writes state"
assert_contains_file "$state" '"attemptStatus": "rolled-back"' "state records rolled-back attempt"
assert_contains_file "$state" '"attemptFailureStage": "health"' "state records health failure stage"
assert_contains_file "$state" '"attemptRolledBack": true' "state records rollback performed"
assert_contains_file "$state" '"attemptRollbackSuccess": true' "state records rollback success"
assert_contains_file "$state" '"rollbackBackendTag": "java-harness-backend:rollback-20260101T000000Z"' "state keeps rollback snapshot"
assert_contains_file "$state" '"backendImageId": ""' "failed deploy does not update known-good backend image"
assert_file_exists "$dir/.deploy-state/logs/20260101T000000Z-failed-health.log" "failed container logs/exit codes preserved"
assert_contains_file "$dir/.deploy-state/logs/20260101T000000Z-failed-health.log" "status=running exit=0" "failure log contains container status/exit codes"
assert_contains_file "$state" 'failed-health.log' "state records failure log path"

# ------------------------------------------------------------
# 10) health failure with --no-auto-rollback leaves containers untouched
make_workspace health_fail_no_rollback; dir="$WS_DIR"; dlog="$dir/docker.log"
rc="$(call_deploy "$dir" existing "$dlog" "FAKE_HEALTH_FAIL=1" --no-auto-rollback)"
out="$(cat "$dir/output.log")"
state="$dir/.deploy-state/state.json"
assert_ne "$rc" "0" "health failure with --no-auto-rollback exits non-zero"
assert_contains_text "$out" "Auto-rollback disabled (--no-auto-rollback)" "no-auto-rollback logs disabled"
assert_not_contains_text "$out" "Rolling back (auto)" "no-auto-rollback does not roll back"
assert_not_contains_file "$dlog" "up -d --no-build" "no-auto-rollback runs no rollback compose up"
assert_contains_file "$state" '"attemptStatus": "failed"' "no-auto-rollback records failed status"
assert_contains_file "$state" '"attemptRolledBack": false' "no-auto-rollback records rolledBack=false"
assert_contains_file "$state" '"attemptRollbackSuccess": false' "no-auto-rollback records rollbackSuccess=false"
assert_contains_file "$state" '"rollbackBackendTag": "java-harness-backend:rollback-20260101T000000Z"' "no-auto-rollback still records snapshot for manual rollback"

# ------------------------------------------------------------
# 11) eval gate failure triggers rollback and records gate failure
make_workspace eval_gate_fail_rollback; dir="$WS_DIR"; dlog="$dir/docker.log"
rc="$(call_deploy "$dir" existing "$dlog" "FAKE_EVAL_GATE_EXIT=1" --eval-gate)"
out="$(cat "$dir/output.log")"
state="$dir/.deploy-state/state.json"
assert_ne "$rc" "0" "eval gate failure exits non-zero"
assert_contains_text "$out" "eval gate failed (exit 1)" "eval gate failure message preserved"
assert_contains_text "$out" "Rolling back (auto)" "eval gate failure triggers rollback"
assert_contains_text "$out" "Rollback health check passed" "eval gate rollback health check passes"
assert_contains_file "$state" '"attemptStatus": "rolled-back"' "eval gate failure state rolled-back"
assert_contains_file "$state" '"attemptFailureStage": "eval-gate"' "state records eval-gate stage"
assert_contains_file "$state" '"attemptEvalGateEnabled": true' "state records eval gate enabled"
assert_contains_file "$state" '"attemptEvalGatePassed": false' "state records eval gate failed"
assert_contains_file "$state" '"attemptEvalGateExitCode": "1"' "state records eval gate exit code"
assert_contains_file "$dlog" "up -d --no-build --remove-orphans" "eval gate failure rollback uses --no-build"

# ------------------------------------------------------------
# 12) compose up failure triggers rollback
make_workspace compose_up_fail_rollback; dir="$WS_DIR"; dlog="$dir/docker.log"
rc="$(call_deploy "$dir" existing "$dlog" "FAKE_UP_FAIL=1" )"
out="$(cat "$dir/output.log")"
state="$dir/.deploy-state/state.json"
assert_ne "$rc" "0" "compose up failure exits non-zero"
assert_contains_text "$out" "docker compose up failed (exit 1)" "compose up failure message"
assert_contains_text "$out" "Rolling back (auto)" "compose up failure triggers rollback"
assert_contains_text "$out" "Rollback health check passed" "compose up failure rollback health passes"
assert_contains_file "$state" '"attemptFailureStage": "compose-up"' "state records compose-up failure stage"
assert_contains_file "$state" '"attemptStatus": "rolled-back"' "compose up failure state rolled-back"

# ------------------------------------------------------------
# 13) rollback health failure is reported clearly
make_workspace rollback_health_fail; dir="$WS_DIR"; dlog="$dir/docker.log"
rc="$(call_deploy "$dir" existing "$dlog" "FAKE_HEALTH_FAIL=1 FAKE_ROLLBACK_HEALTH_FAIL=1" )"
out="$(cat "$dir/output.log")"
state="$dir/.deploy-state/state.json"
assert_ne "$rc" "0" "rollback health failure exits non-zero"
assert_contains_text "$out" "automatic rollback failed" "rollback health failure message"
assert_contains_file "$state" '"attemptStatus": "rollback-failed"' "state records rollback-failed"
assert_contains_file "$state" '"attemptRolledBack": true' "rollback-failed still records rollback attempted"
assert_contains_file "$state" '"attemptRollbackSuccess": false' "rollback-failed records rollbackSuccess=false"

# ------------------------------------------------------------
# 14) manual --rollback restores snapshot and updates state
make_workspace manual_rollback; dir="$WS_DIR"; dlog="$dir/docker.log"
rc="$(call_deploy "$dir" existing "$dlog" "" )"
assert_eq "$rc" "0" "manual rollback setup deploy exits 0"
state="$dir/.deploy-state/state.json"
assert_contains_file "$state" '"backendImageId": "sha256:newbackend"' "setup deploy known-good is new image"
rc="$(call_deploy "$dir" existing "$dir/docker-rollback.log" "" --rollback)"
out="$(cat "$dir/output.log")"
assert_eq "$rc" "0" "manual --rollback exits 0"
assert_contains_text "$out" "Rolling back (manual)" "manual rollback logs target"
assert_contains_text "$out" "Rollback health check passed" "manual rollback health passes"
assert_contains_text "$out" "Rollback completed successfully" "manual rollback prints success"
assert_contains_file "$dir/docker-rollback.log" "docker tag java-harness-backend:rollback-20260101T000000Z java-harness-backend:latest" "manual rollback retags backend"
assert_contains_file "$dir/docker-rollback.log" "docker tag java-harness-frontend:rollback-20260101T000000Z java-harness-frontend:latest" "manual rollback retags frontend"
assert_contains_file "$dir/docker-rollback.log" "up -d --no-build --remove-orphans" "manual rollback uses compose up --no-build"
assert_contains_file "$state" '"attemptMode": "rollback"' "manual rollback records mode=rollback"
assert_contains_file "$state" '"attemptStatus": "rolled-back"' "manual rollback records rolled-back status"
assert_contains_file "$state" '"attemptRollbackSuccess": true' "manual rollback records rollback success"
assert_contains_file "$state" '"backendImageId": "sha256:oldbackend"' "manual rollback updates known-good to restored image"
assert_contains_file "$state" '"prevBackendImageId": "sha256:newbackend"' "manual rollback moves old known-good to previous"

# ------------------------------------------------------------
# 15) manual --rollback --dry-run previews without modifying state/images
make_workspace rollback_dry_run; dir="$WS_DIR"; dlog="$dir/docker.log"
rc="$(call_deploy "$dir" existing "$dlog" "" )"
assert_eq "$rc" "0" "rollback dry-run setup deploy exits 0"
state="$dir/.deploy-state/state.json"
cp "$state" "$dir/state.before.json"
rc="$(call_deploy "$dir" existing "$dir/docker-dry.log" "" --rollback --dry-run)"
out="$(cat "$dir/output.log")"
assert_eq "$rc" "0" "manual --rollback --dry-run exits 0"
assert_contains_text "$out" "dry-run: would run: docker tag java-harness-backend:rollback-20260101T000000Z java-harness-backend:latest" "rollback dry-run prints tag plan"
assert_contains_text "$out" "dry-run: would run: docker compose -f docker-compose.yml up -d --no-build --remove-orphans" "rollback dry-run prints compose plan"
assert_contains_text "$out" "dry-run complete: no containers, images, or state files were modified" "rollback dry-run prints completion"
assert_not_contains_file "$dir/docker-dry.log" " tag " "rollback dry-run performs no docker tag"
assert_not_contains_file "$dir/docker-dry.log" " up " "rollback dry-run performs no compose up"
if cmp -s "$state" "$dir/state.before.json"; then pass "rollback dry-run leaves state file unchanged"; else fail_test "rollback dry-run leaves state file unchanged"; fi

rc="$(call_deploy "$dir" existing "$dir/docker-missing.log" "FAKE_ROLLBACK_TAG_EXISTS=0" --rollback --dry-run)"
out="$(cat "$dir/output.log")"
assert_ne "$rc" "0" "rollback dry-run fails when rollback image is missing"
assert_contains_text "$out" "rollback image not found" "rollback dry-run reports missing image"

# ------------------------------------------------------------
# 16) second successful deploy populates previousKnownGood and fresh snapshot
make_workspace second_deploy; dir="$WS_DIR"; dlog="$dir/docker.log"
rc="$(call_deploy "$dir" existing "$dlog" "" )"
assert_eq "$rc" "0" "second deploy setup deploy exits 0"
state="$dir/.deploy-state/state.json"
rc="$(call_deploy "$dir" existing "$dir/docker2.log" "DEPLOY_TIMESTAMP=20260102T000000Z" )"
out="$(cat "$dir/output.log")"
assert_eq "$rc" "0" "second deploy exits 0"
assert_contains_file "$state" '"prevBackendVersionTag": "java-harness-backend:20260101T000000Z"' "second deploy records previousKnownGood version tag"
assert_contains_file "$state" '"prevFrontendVersionTag": "java-harness-frontend:20260101T000000Z"' "second deploy records previousKnownGood frontend tag"
assert_contains_file "$state" '"rollbackBackendTag": "java-harness-backend:rollback-20260102T000000Z"' "second deploy captures fresh rollback snapshot tag"
assert_contains_file "$state" '"backendVersionTag": "java-harness-backend:20260102T000000Z"' "second deploy records new version tag"
assert_contains_file "$dlog" "docker tag sha256:oldbackend java-harness-backend:rollback-20260101T000000Z" "first deploy snapshot used"
assert_contains_file "$dir/docker2.log" "docker tag sha256:newbackend java-harness-backend:rollback-20260102T000000Z" "second deploy snapshot uses running (new) image"

# ------------------------------------------------------------
printf '\nDeploy safety tests: %d passed, %d failed\n' "$PASS" "$FAIL"
if [ "$FAIL" -ne 0 ]; then
    exit 1
fi
exit 0
*** End Patch
