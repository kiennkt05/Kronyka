#!/usr/bin/env bash
set -euo pipefail
umask 077

here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
scenario=${1:-smoke}
case "$scenario" in
  smoke|dutch-race|vickrey-lifecycle) warmup=0 ;;
  mixed|auth|read-heavy|write-heavy|dutch-price|login-spike) warmup=${WARMUP_SECONDS:-30} ;;
  *) echo "Unknown scenario: $scenario" >&2; exit 2 ;;
esac
[[ $warmup =~ ^(0|[1-9][0-9]*)$ ]] || { echo 'WARMUP_SECONDS must be a non-negative integer' >&2; exit 2; }

export BASE_URL=${BASE_URL:-http://127.0.0.1:18080}
health_url=${HEALTH_URL:-"$BASE_URL/actuator/health"}
for url in "$BASE_URL" "$health_url"; do
  if ! [[ $url =~ ^http://(127\.0\.0\.1|localhost):[0-9]+(/[^[:space:]]*)?$ ]]; then
    echo 'Run the benchmark against a local disposable app using a loopback URL with an explicit port.' >&2
    exit 2
  fi
done
k6=${K6_BIN:-k6}
result_dir=${OUTPUT_DIR:-"$PWD/build/benchmarks"}
run_id=${RUN_ID:-"$(date -u +%Y%m%dT%H%M%S)-$scenario-$$"}
[[ $run_id =~ ^[[:alnum:]_][[:alnum:]_.-]*$ ]] || { echo 'Invalid RUN_ID' >&2; exit 2; }
mkdir -p -- "$result_dir"
result_dir=$(cd -- "$result_dir" && pwd)/$run_id
mkdir -- "$result_dir"

commit=${APP_COMMIT:?Set APP_COMMIT to the commit used to build the app}
[[ $commit =~ ^[[:xdigit:]]{40}$ ]] || { echo 'APP_COMMIT must be a full Git SHA' >&2; exit 2; }
export DURATION=${DURATION:-60s}
export LOAD_MODEL=${LOAD_MODEL:-vus}
export DATASET_SIZE=${DATASET_SIZE:-1000}
export VUS=${VUS:-20}
db="$here/seed/benchmark-db.sh"
if [[ $scenario == mixed || $scenario == write-heavy ]]; then
  export FIXTURE_VUS=${FIXTURE_COUNT:-${MAX_VUS:-$VUS}}
else
  export FIXTURE_VUS=0
fi

cleanup() {
  local status=$?
  printf 'exit_code=%s\n' "$status" >> "$result_dir/manifest.txt"
}
trap cleanup EXIT

{
  printf 'run_id=%s\nscenario=%s\nstarted_at=%s\napp_commit=%s\n' "$run_id" "$scenario" "$(date -u +%FT%TZ)" "$commit"
  printf 'tooling_commit=%s\n' "${TOOLING_COMMIT:-$(git -C "$here" rev-parse HEAD)}"
  if [[ -n ${TOOLING_SHA256:-} ]]; then
    printf 'tooling_sha256=%s\n' "$TOOLING_SHA256"
  fi
  printf 'base_url=%s\nhealth_url=%s\n' "$BASE_URL" "$health_url"
  printf 'dataset_size=%s\nfixture_vus=%s\nhot_percent=%s\n' "$DATASET_SIZE" "$FIXTURE_VUS" "${HOT_PERCENT:-80}"
  printf 'load_model=%s\nvus=%s\nmax_vus=%s\narrival_rate=%s\nramp=%s\nduration=%s\nwarmup_seconds=%s\n' \
    "$LOAD_MODEL" "$VUS" "${MAX_VUS:-$VUS}" "${ARRIVAL_RATE:-50}" "${RAMP:-15s}" "$DURATION" "$warmup"
  printf 'request_timeout=%s\nrace_buyers=%s\nbacklog=%s\ncommit_window_ms=%s\nreveal_window_ms=%s\nsettlement_wait_ms=%s\n' \
    "${REQUEST_TIMEOUT:-10s}" "${RACE_BUYERS:-8}" "${BACKLOG:-1}" "${COMMIT_WINDOW_MS:-10000}" \
    "${REVEAL_WINDOW_MS:-10000}" "${SETTLEMENT_WAIT_MS:-45000}"
  printf 'app_profile=%s\nsql_logging=%s\ndb_pool_size=%s\nsettlement_delay_ms=%s\nsettlement_batch_size=%s\n' \
    "${APP_PROFILE:-unrecorded}" "${APP_SQL_LOGGING:-unrecorded}" "${APP_DB_POOL_SIZE:-10}" \
    "${APP_SETTLEMENT_DELAY_MS:-5000}" "${APP_SETTLEMENT_BATCH_SIZE:-50}"
  if [[ -n ${BENCHMARK_V3_STATE:-} ]]; then
    printf 'protocol=3\nlocal_ips=%s\nclient_mode=%s\nactors=%s\ncache_state=%s\ncache=%s\nlimiter=%s\nbulkhead=%s\n' "${K6_LOCAL_IPS:-}" \
      "${CLIENT_MODE:-shared}" "${BENCHMARK_ACTORS:-0}" "${CACHE_STATE:-empty}" "${KRONYKA_CACHE_DUTCHPRICE_ENABLED:-false}" "$LIMITER" "$BULKHEAD"
    printf 'work_seconds=%s\n' "${WORK_SECONDS:-0}"
    if [[ $scenario == login-spike ]]; then
      if [[ -n ${CALIBRATION:-} ]]; then echo recovery=separate; fi
      printf 'login_rps=%s\nprice_rps=10\nlogin_vus=%s\nprice_vus=20\nrecovery_vus=6\nrecovery_rps=2\nrecovery_seconds=10\ndrain_seconds=12\n' "$LOGIN_RATE" "$LOGIN_VUS"
    fi
  fi
  printf 'seed_sha256=%s\n' "$(sha256sum "$here/seed/reset.sql" | cut -d' ' -f1)"
  "$db" metadata
  printf 'cpu_limit=%s\nmemory_limit=%s\n' \
    "$(cat /sys/fs/cgroup/cpu.max 2>/dev/null || true)" "$(cat /sys/fs/cgroup/memory.max 2>/dev/null || true)"
  uname -srmo
  lscpu | awk -F: '$1 == "CPU(s)" || $1 == "Model name" {print}'
  "$k6" version
  "${JAVA_HOME:+$JAVA_HOME/bin/}java" -version
} > "$result_dir/manifest.txt" 2>&1

curl --noproxy '*' -fsS --max-time 10 "$health_url" > "$result_dir/health.json"
"$db" reset > "$result_dir/seed.log"
if [[ -n ${BENCHMARK_V3_STATE:-} ]]; then
  python3 "$here/profile/kaggle_v3.py" snapshot reset "$result_dir"
fi
# The exact list total detects a runner pointed at an unrelated database before writes begin.
actual=$(curl --noproxy '*' -fsS --max-time 10 "$BASE_URL/api/auctions?size=1" | python3 -c \
  'import json, sys; payload = json.load(sys.stdin); assert payload["code"] == 1000; print(payload["result"]["total"])')
if [[ $actual != $((DATASET_SIZE + 2 * FIXTURE_VUS)) ]]; then
  echo 'The app does not report the expected fixture count after reset.' >&2
  exit 1
fi

if ((warmup > 0)); then
  warmup_status=0
  SPIKE_WARMUP=1 DURATION="${warmup}s" "$k6" run --quiet "$here/scenarios/$scenario.js" > "$result_dir/warmup.log" 2>&1 ||
    warmup_status=$?
  printf 'warmup_exit_code=%s\n' "$warmup_status" >> "$result_dir/manifest.txt"
  # A threshold breach is data. An initialization or execution error still blocks measurement.
  if ((warmup_status != 0 && warmup_status != 99)); then exit "$warmup_status"; fi
  "$db" reset >> "$result_dir/seed.log"
fi

if [[ -n ${BENCHMARK_V3_STATE:-} ]]; then
  python3 "$here/profile/kaggle_v3.py" snapshot before "$result_dir"
fi
"$db" stats > "$result_dir/postgres-before.json"
status=0
if [[ -n ${BENCHMARK_V3_STATE:-} ]]; then
  python3 "$here/profile/kaggle_v3.py" timed "$result_dir" "$scenario" || status=$?
else
  "$k6" run --quiet --summary-export "$result_dir/summary.json" \
  --out "json=$result_dir/raw.json.gz" "$here/scenarios/$scenario.js" 2>&1 | tee "$result_dir/k6.log" || status=$?
fi
"$db" stats > "$result_dir/postgres-after.json" || true
if [[ -n ${BENCHMARK_V3_STATE:-} ]]; then
  python3 "$here/profile/kaggle_v3.py" snapshot after "$result_dir"
fi
"$db" psql --csv -c \
  'SELECT calls, total_exec_time, mean_exec_time, rows, shared_blks_hit, shared_blks_read, query
   FROM pg_stat_statements WHERE dbid = (SELECT oid FROM pg_database WHERE datname = current_database())
   ORDER BY total_exec_time DESC LIMIT 40' > "$result_dir/pg-stat-statements.csv" || true
exit "$status"
