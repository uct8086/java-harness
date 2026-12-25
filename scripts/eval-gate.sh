#!/usr/bin/env bash
# ============================================================
# CI / release evaluation gate for java-harness (B2)
#
# Logs in as an eval user, starts an evaluation run (optionally against an
# auto-selected baseline), polls it to a terminal state, writes a JSON report with
# the full RunDetail + summary to --report-dir and exits with:
#   0 = COMPLETED and gate.passed and (failOnRegression ? no regression : true)
#   1 = gate/regression/run failure or API error (or login/argument error)
#   2 = timeout waiting for the run to reach a terminal state
#
# Dependencies: curl + python3 (no jq required).
# ============================================================
set -euo pipefail

BASE_URL="${EVAL_BASE_URL:-http://localhost:9081/api}"
USERNAME="${EVAL_USERNAME:-mofete}"
PASSWORD="${EVAL_PASSWORD:-mofete123}"
SUITE="conversation-understanding"
EPOCHS="3"
BASELINE_RUN_ID=""
FAIL_ON_REGRESSION=1
TIMEOUT_SECONDS="1800"
POLL_SECONDS="5"
REPORT_DIR="eval-reports"
RUN_NAME=""

usage() {
    cat <<'EOF'
Usage: bash scripts/eval-gate.sh [options]

Run an evaluation gate against a deployed java-harness backend and write a JSON report.

Options:
  --base-url URL            Backend API base URL (default: $EVAL_BASE_URL or http://localhost:9081/api)
  --username USER           Eval username (default: $EVAL_USERNAME or mofete)
  --password PASS           Eval password (default: $EVAL_PASSWORD or mofete123;
                            change the default password in production / prefer env vars)
  --suite ID                Suite id to run (default: conversation-understanding)
  --epochs N                Epochs per case (default: 3)
  --baseline-run-id ID      Explicit baseline run id; when omitted the newest
                            COMPLETED same-suite run whose name does not start with
                            [CANARY] or [CI] is selected (none -> no baseline)
  --fail-on-regression      Fail when baselineComparison.regression is true (default: on)
  --ignore-regression       Do not fail on baseline regression (gate failure still fails)
  --timeout-seconds N       Overall timeout waiting for terminal status (default: 1800)
  --poll-seconds N          Poll interval (default: 5)
  --report-dir DIR          Directory for JSON reports (default: eval-reports)
  --name NAME               Run name (default: "[CI] <suite> <UTC timestamp>")
  -h, --help                Show this help

Exit codes: 0 pass, 1 gate/regression/run/API failure, 2 timeout.
The JSON report is kept whenever a run was started (including timeouts/API errors).
EOF
}

die() {
    printf '[eval-gate] ERROR: %s\n' "$*" >&2
    exit 1
}

require_positive_int() {
    name="$1"
    value="$2"
    case "$value" in
        ''|*[!0-9]*) die "${name} must be a positive integer (got: ${value})" ;;
    esac
    if [ "$value" -lt 1 ]; then
        die "${name} must be >= 1 (got: ${value})"
    fi
}

# Support both "--opt value" and "--opt=value".
if [ $# -gt 0 ]; then
    _args=()
    for _arg in "$@"; do
        case "$_arg" in
            --*=*) _args+=("${_arg%%=*}" "${_arg#*=}") ;;
            *) _args+=("$_arg") ;;
        esac
    done
    set -- "${_args[@]}"
fi

while [ $# -gt 0 ]; do
    case "$1" in
        --base-url) [ $# -ge 2 ] || die "--base-url requires a value"; BASE_URL="$2"; shift 2 ;;
        --username) [ $# -ge 2 ] || die "--username requires a value"; USERNAME="$2"; shift 2 ;;
        --password) [ $# -ge 2 ] || die "--password requires a value"; PASSWORD="$2"; shift 2 ;;
        --suite) [ $# -ge 2 ] || die "--suite requires a value"; SUITE="$2"; shift 2 ;;
        --epochs) [ $# -ge 2 ] || die "--epochs requires a value"; EPOCHS="$2"; shift 2 ;;
        --baseline-run-id) [ $# -ge 2 ] || die "--baseline-run-id requires a value"; BASELINE_RUN_ID="$2"; shift 2 ;;
        --fail-on-regression) FAIL_ON_REGRESSION=1; shift ;;
        --ignore-regression) FAIL_ON_REGRESSION=0; shift ;;
        --timeout-seconds) [ $# -ge 2 ] || die "--timeout-seconds requires a value"; TIMEOUT_SECONDS="$2"; shift 2 ;;
        --poll-seconds) [ $# -ge 2 ] || die "--poll-seconds requires a value"; POLL_SECONDS="$2"; shift 2 ;;
        --report-dir) [ $# -ge 2 ] || die "--report-dir requires a value"; REPORT_DIR="$2"; shift 2 ;;
        --name) [ $# -ge 2 ] || die "--name requires a value"; RUN_NAME="$2"; shift 2 ;;
        -h|--help) usage; exit 0 ;;
        *) printf '[eval-gate] ERROR: unknown option: %s\n' "$1" >&2; usage >&2; exit 1 ;;
    esac
done

require_positive_int "--epochs" "$EPOCHS"
require_positive_int "--timeout-seconds" "$TIMEOUT_SECONDS"
require_positive_int "--poll-seconds" "$POLL_SECONDS"

if ! command -v curl >/dev/null 2>&1; then
    die "curl is required but was not found in PATH"
fi
PYTHON_BIN="${PYTHON_BIN:-python3}"
if ! command -v "$PYTHON_BIN" >/dev/null 2>&1; then
    if command -v python >/dev/null 2>&1 && python -c 'import sys; sys.exit(0 if sys.version_info[0] == 3 else 1)' >/dev/null 2>&1; then
        PYTHON_BIN="python"
    else
        die "python3 is required (used for JSON parsing/report generation) but was not found in PATH"
    fi
fi
if ! "$PYTHON_BIN" -c 'import sys; sys.exit(0 if sys.version_info[0] == 3 else 1)' >/dev/null 2>&1; then
    die "$PYTHON_BIN is not Python 3"
fi

while [ "${BASE_URL%/}" != "$BASE_URL" ]; do BASE_URL="${BASE_URL%/}"; done
[ -n "$BASE_URL" ] || die "--base-url must not be empty"
[ -n "$SUITE" ] || die "--suite must not be empty"

mkdir -p "$REPORT_DIR" || die "cannot create report directory: $REPORT_DIR"
REPORT_DIR_ABS="$(cd "$REPORT_DIR" && pwd)"

TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/eval-gate.XXXXXX")"
cleanup() { rm -rf "$TMP_DIR"; }
trap cleanup EXIT
COOKIE_JAR="$TMP_DIR/cookies.txt"

RUN_TS="$(date -u +%Y%m%dT%H%M%SZ)"
if [ -z "$RUN_NAME" ]; then
    RUN_NAME="[CI] ${SUITE} ${RUN_TS}"
fi

echo "[eval-gate] base-url=${BASE_URL} suite=${SUITE} epochs=${EPOCHS} failOnRegression=${FAIL_ON_REGRESSION} timeout=${TIMEOUT_SECONDS}s"

# ---------- 1. Login ----------
login_payload="$("$PYTHON_BIN" - "$USERNAME" "$PASSWORD" <<'PY'
import json, sys
print(json.dumps({"username": sys.argv[1], "password": sys.argv[2]}))
PY
)"
LOGIN_BODY="$TMP_DIR/login.json"
if ! login_code="$(curl -sS --connect-timeout 10 --max-time 120 -o "$LOGIN_BODY" -w '%{http_code}' \
        -c "$COOKIE_JAR" -H 'Content-Type: application/json' \
        -d "$login_payload" "${BASE_URL}/auth/login")"; then
    die "login request failed (cannot reach ${BASE_URL}/auth/login)"
fi
case "$login_code" in
    2*) echo "[eval-gate] logged in as ${USERNAME}" ;;
    *)
        printf '[eval-gate] ERROR: login failed with HTTP %s: ' "$login_code" >&2
        head -c 500 "$LOGIN_BODY" >&2 || true
        printf '\n' >&2
        exit 1
        ;;
esac

# ---------- 2. Choose baseline ----------
if [ -z "$BASELINE_RUN_ID" ]; then
    RUNS_BODY="$TMP_DIR/runs.json"
    if ! runs_code="$(curl -sS --connect-timeout 10 --max-time 120 -b "$COOKIE_JAR" \
            -o "$RUNS_BODY" -w '%{http_code}' "${BASE_URL}/eval/runs?limit=50&offset=0")"; then
        die "failed to list evaluation runs for baseline selection"
    fi
    if [ "$runs_code" != "200" ]; then
        printf '[eval-gate] ERROR: GET /eval/runs returned HTTP %s: ' "$runs_code" >&2
        head -c 500 "$RUNS_BODY" >&2 || true
        printf '\n' >&2
        exit 1
    fi
    if ! BASELINE_RUN_ID="$("$PYTHON_BIN" - "$RUNS_BODY" "$SUITE" <<'PY'
import json, sys
path, suite = sys.argv[1], sys.argv[2]
with open(path, encoding='utf-8') as f:
    runs = json.load(f)
if isinstance(runs, dict):
    runs = runs.get('items') or runs.get('runs') or []
if not isinstance(runs, list):
    runs = []
best = ''
for r in runs:
    if not isinstance(r, dict):
        continue
    name = str(r.get('name') or '').strip()
    if r.get('suiteId') != suite or r.get('status') != 'COMPLETED':
        continue
    if name.startswith('[CANARY]') or name.startswith('[CI]'):
        continue
    rid = str(r.get('id') or '')
    if rid:
        best = rid
        break
print(best)
PY
)"; then
        echo "[eval-gate] WARN: failed to parse /eval/runs response; proceeding without baseline" >&2
        BASELINE_RUN_ID=""
    fi
    if [ -n "$BASELINE_RUN_ID" ]; then
        echo "[eval-gate] baseline auto-selected: ${BASELINE_RUN_ID}"
    else
        echo "[eval-gate] no eligible baseline (same suite, COMPLETED, non-[CANARY]/[CI]); starting without baseline"
    fi
else
    echo "[eval-gate] using explicit baseline: ${BASELINE_RUN_ID}"
fi

# ---------- 3. Start run ----------
run_payload="$("$PYTHON_BIN" - "$SUITE" "$EPOCHS" "$RUN_NAME" "$BASELINE_RUN_ID" <<'PY'
import json, sys
suite, epochs, name, baseline = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]
body = {"suiteId": suite, "epochs": int(epochs), "name": name}
if baseline.strip():
    body["baselineRunId"] = baseline.strip()
print(json.dumps(body))
PY
)"
START_BODY="$TMP_DIR/start.json"
if ! start_code="$(curl -sS --connect-timeout 10 --max-time 120 -b "$COOKIE_JAR" \
        -H 'Content-Type: application/json' -d "$run_payload" \
        -o "$START_BODY" -w '%{http_code}' "${BASE_URL}/eval/runs")"; then
    die "start run request failed"
fi
case "$start_code" in
    2*) ;;
    *)
        printf '[eval-gate] ERROR: POST /eval/runs returned HTTP %s: ' "$start_code" >&2
        head -c 500 "$START_BODY" >&2 || true
        printf '\n' >&2
        exit 1
        ;;
esac
RUN_ID="$("$PYTHON_BIN" - "$START_BODY" <<'PY'
import json, sys
try:
    with open(sys.argv[1], encoding='utf-8') as f:
        obj = json.load(f)
    print(str(obj.get('id') or '') if isinstance(obj, dict) else '')
except Exception:
    print('')
PY
)"
[ -n "$RUN_ID" ] || die "start run response did not contain a run id"
echo "[eval-gate] started run ${RUN_ID} (${RUN_NAME})"

# ---------- 4. Report writer (defined before the poll loop so error paths can use it) ----------
REPORT_PATH=""
write_report() {
    detail_file="$1"
    timed_out_flag="$2"
    short_id="$(printf '%s' "$RUN_ID" | tr -cd 'A-Za-z0-9' | cut -c1-8)"
    [ -n "$short_id" ] || short_id="run"
    safe_suite="$(printf '%s' "$SUITE" | sed 's/[^A-Za-z0-9._-]/_/g')"
    [ -n "$safe_suite" ] || safe_suite="suite"
    REPORT_PATH="${REPORT_DIR_ABS}/${safe_suite}-${RUN_TS}-${short_id}.json"
    "$PYTHON_BIN" - "$detail_file" "$REPORT_PATH" "$timed_out_flag" <<'PY'
import datetime, json, sys
detail_path, report_path, timed_out = sys.argv[1], sys.argv[2], sys.argv[3] == '1'
detail = {}
try:
    with open(detail_path, encoding='utf-8') as f:
        raw = f.read().strip()
    parsed = json.loads(raw) if raw else {}
    if isinstance(parsed, dict):
        detail = parsed
except Exception:
    detail = {}
run = detail.get('run') or {}
metrics = detail.get('metrics') or {}
counts = metrics.get('counts') or {}
gate = detail.get('gate') or {}
baseline = detail.get('baselineComparison') or {}
safety = metrics.get('safety') or {}
def pick(*values):
    for value in values:
        if value is not None:
            return value
    return None
pass_at_k = metrics.get('passAtK') if isinstance(metrics.get('passAtK'), dict) else {}
pass_hat_k = metrics.get('passHatK') if isinstance(metrics.get('passHatK'), dict) else {}
summary = {
    'gatePassed': pick(gate.get('passed'), run.get('gatePassed')),
    'passAt1': pick(metrics.get('passAt1'), run.get('passAt1')),
    'passAtK': pick(pass_at_k.get('value')),
    'passAtHatK': pick(pass_hat_k.get('value')),
    'coverage': pick(counts.get('coverage') if isinstance(counts, dict) else None, run.get('coverage')),
    'safetyViolations': pick(safety.get('violations') if isinstance(safety, dict) else None),
    'baselineRegression': pick(baseline.get('regression') if isinstance(baseline, dict) else None),
    'regressions': list(baseline.get('regressions') or []) if isinstance(baseline, dict) else [],
    'reasons': list(gate.get('reasons') or []) if isinstance(gate, dict) else [],
    'status': run.get('status'),
    'timedOut': timed_out,
    'reportPath': report_path,
}
report = {
    'generatedAt': datetime.datetime.now(datetime.timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ'),
    'runDetail': detail if detail else None,
    'summary': summary,
}
with open(report_path, 'w', encoding='utf-8') as f:
    json.dump(report, f, ensure_ascii=False, indent=2)
    f.write('\n')
PY
}

print_summary() {
    "$PYTHON_BIN" - "$REPORT_PATH" <<'PY'
import json, sys
with open(sys.argv[1], encoding='utf-8') as f:
    report = json.load(f)
summary = report.get('summary') or {}
detail = report.get('runDetail') or {}
run = detail.get('run') or {}
def fmt(value):
    return 'n/a' if value is None else value
print("[eval-gate] run=%s status=%s gate=%s pass@1=%s pass@k=%s pass^k=%s coverage=%s safety=%s baselineRegression=%s"
      % (run.get('id') or 'n/a', fmt(summary.get('status')), fmt(summary.get('gatePassed')),
         fmt(summary.get('passAt1')), fmt(summary.get('passAtK')), fmt(summary.get('passAtHatK')),
         fmt(summary.get('coverage')), fmt(summary.get('safetyViolations')),
         fmt(summary.get('baselineRegression'))))
if summary.get('reasons'):
    print('[eval-gate] gate reasons: ' + '; '.join(str(x) for x in summary['reasons']))
if summary.get('regressions'):
    print('[eval-gate] baseline regressions: ' + '; '.join(str(x) for x in summary['regressions']))
if summary.get('timedOut'):
    print('[eval-gate] timedOut: true')
print('[eval-gate] report: ' + str(summary.get('reportPath')))
PY
}

# ---------- 5. Poll to terminal status ----------
DETAIL_FILE="$TMP_DIR/detail.json"
POLL_TMP="$TMP_DIR/poll.json"
START_TS="$(date +%s)"
TIMED_OUT=0
RUN_STATUS=""
while :; do
    if ! poll_code="$(curl -sS --connect-timeout 10 --max-time 120 -b "$COOKIE_JAR" \
            -o "$POLL_TMP" -w '%{http_code}' "${BASE_URL}/eval/runs/${RUN_ID}")"; then
        echo "[eval-gate] ERROR: failed to poll run ${RUN_ID}" >&2
        if [ -s "$DETAIL_FILE" ]; then
            write_report "$DETAIL_FILE" 0
            print_summary
        fi
        exit 1
    fi
    if [ "$poll_code" != "200" ]; then
        printf '[eval-gate] ERROR: GET /eval/runs/%s returned HTTP %s: ' "$RUN_ID" "$poll_code" >&2
        head -c 500 "$POLL_TMP" >&2 || true
        printf '\n' >&2
        if [ -s "$DETAIL_FILE" ]; then
            write_report "$DETAIL_FILE" 0
            print_summary
        fi
        exit 1
    fi
    cp "$POLL_TMP" "$DETAIL_FILE"
    RUN_STATUS="$("$PYTHON_BIN" - "$DETAIL_FILE" <<'PY'
import json, sys
try:
    with open(sys.argv[1], encoding='utf-8') as f:
        d = json.load(f)
    print(str(((d.get('run') or {}).get('status') or '')) if isinstance(d, dict) else '')
except Exception:
    print('')
PY
)"
    case "$RUN_STATUS" in
        COMPLETED|FAILED|CANCELLED) break ;;
    esac
    now="$(date +%s)"
    if [ $((now - START_TS)) -ge "$TIMEOUT_SECONDS" ]; then
        TIMED_OUT=1
        break
    fi
    sleep "$POLL_SECONDS"
done

if [ "$TIMED_OUT" -eq 1 ]; then
    echo "[eval-gate] ERROR: run ${RUN_ID} timed out after ${TIMEOUT_SECONDS}s (last status: ${RUN_STATUS:-unknown})" >&2
    write_report "$DETAIL_FILE" 1
    print_summary
    exit 2
fi

# ---------- 6. Fetch final detail (with baseline when known) ----------
BASELINE_QS=""
if [ -n "$BASELINE_RUN_ID" ]; then
    BASELINE_QS="$("$PYTHON_BIN" - "$BASELINE_RUN_ID" <<'PY'
import sys, urllib.parse
print('?baseline=' + urllib.parse.quote(sys.argv[1], safe=''))
PY
)"
fi
FINAL_FILE="$TMP_DIR/final.json"
if ! final_code="$(curl -sS --connect-timeout 10 --max-time 120 -b "$COOKIE_JAR" \
        -o "$FINAL_FILE" -w '%{http_code}' "${BASE_URL}/eval/runs/${RUN_ID}${BASELINE_QS}")"; then
    echo "[eval-gate] ERROR: failed to fetch final run detail; using last polled detail" >&2
    write_report "$DETAIL_FILE" 0
    print_summary
    exit 1
fi
if [ "$final_code" != "200" ]; then
    printf '[eval-gate] ERROR: final GET /eval/runs/%s returned HTTP %s; using last polled detail\n' "$RUN_ID" "$final_code" >&2
    write_report "$DETAIL_FILE" 0
    print_summary
    exit 1
fi

write_report "$FINAL_FILE" 0
print_summary

# ---------- 7. Decision ----------
if "$PYTHON_BIN" - "$REPORT_PATH" "$FAIL_ON_REGRESSION" <<'PY'
import json, sys
report_path, fail_on_regression = sys.argv[1], sys.argv[2] == '1'
with open(report_path, encoding='utf-8') as f:
    report = json.load(f)
summary = report.get('summary') or {}
status = summary.get('status')
gate_passed = summary.get('gatePassed')
regression = summary.get('baselineRegression')
ok = (status == 'COMPLETED'
      and gate_passed is True
      and not (fail_on_regression and regression is True))
sys.exit(0 if ok else 1)
PY
then
    echo "[eval-gate] RESULT: PASS"
    exit 0
else
    echo "[eval-gate] RESULT: FAIL" >&2
    exit 1
fi
