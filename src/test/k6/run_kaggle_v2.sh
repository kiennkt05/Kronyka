#!/usr/bin/env bash
# Phase 2 / B06: compare V1 with V2 on one Kaggle CPU notebook, without Docker.
#
# Follows docs/phase2/BENCHMARK_PROTOCOL.md and reuses run_test.sh, the k6 scenarios and the
# disposable native PostgreSQL helper. Tool pins are the same as run_kaggle.sh (Member 1).
#
# Versions (BENCHMARK_VERSIONS, space-separated):
#   v1         merged V1 ($V1_COMMIT), one instance
#   v2-single  this checkout (HEAD), one instance with the same JVM heap and pool as v1
#
# Each round starts every version fresh and runs the whole workload list once. The version order
# rotates between rounds so that slow drift of the notebook does not always favour the same version.
# All versions share one database installation, the same seed, k6 build and JVM.
#
# Suites (BENCHMARK_SUITE):
#   quick  one short round of every workload type; checks the pipeline (about 25 minutes)
#   full   three rounds: read-heavy, mixed at 20/100/500/1000 VUs, spike, arrival, write-heavy,
#          dutch-race and a 60-auction Vickrey lifecycle (about 2.5 hours for two versions)
#
# A threshold breach (exit 99) is data. Any other failed run is recorded in runs.tsv, the app is
# restarted if it no longer answers, and the next workload continues.
set -euo pipefail
# The schema stores `timestamp` without a time zone and the seed writes CURRENT_TIMESTAMP, so the
# database cluster, psql and the JVMs must share one zone. Kaggle runs in UTC; pin it everywhere.
export TZ=UTC

here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
repo=$(cd -- "$here/../../.." && pwd)
work_dir=$(cd -- "${KAGGLE_WORK_DIR:-/kaggle/working}" && pwd)
tools_dir=${BENCHMARK_TOOLS_DIR:-"$work_dir/kronyka-tools"}
v1_commit=${V1_COMMIT:-64f0d0a42ec5cb4cb5c8d50adf305a744498acb9}
# Next to this checkout, so that only the results land in the notebook output.
v1_dir=${V1_DIR:-"$(dirname -- "$repo")/Kronyka-v1"}
suite=${BENCHMARK_SUITE:-full}
versions=${BENCHMARK_VERSIONS:-v1 v2-single}

case "$suite" in
  quick) rounds=${BENCHMARK_ROUNDS:-1} ;;
  full) rounds=${BENCHMARK_ROUNDS:-3} ;;
  *) echo 'BENCHMARK_SUITE must be quick or full.' >&2; exit 2 ;;
esac
if ! [[ $rounds =~ ^[1-9][0-9]*$ ]]; then
  echo 'BENCHMARK_ROUNDS must be a positive integer.' >&2
  exit 2
fi
read -r -a version_list <<< "$versions"
for version in "${version_list[@]}"; do
  case "$version" in
    v1|v2-single) ;;
    *) echo "Unknown version in BENCHMARK_VERSIONS: $version" >&2; exit 2 ;;
  esac
done
if [[ $(uname -s) != Linux || $(uname -m) != x86_64 ]]; then
  echo 'This installer expects an x86-64 Linux CPU session.' >&2
  exit 2
fi
if ! git -C "$repo" diff --quiet HEAD --; then
  echo 'The V2 checkout has tracked edits; the jar would not match its commit.' >&2
  exit 2
fi

# --- Tools: same pinned versions and checksums as run_kaggle.sh ---------------------------------
download() {
  local url=$1 destination=$2 sha=$3
  curl -fLsS --retry 3 --connect-timeout 20 "$url" -o "$destination"
  printf '%s  %s\n' "$sha" "$destination" | sha256sum -c -
}

mkdir -p -- "$tools_dir"/{jdk,k6}
if ! [[ -x $tools_dir/jdk/bin/java ]]; then
  download 'https://github.com/adoptium/temurin25-binaries/releases/download/jdk-25.0.5.1%2B2/OpenJDK25U-jdk_x64_linux_hotspot_25.0.5.1_2.tar.gz' \
    "$tools_dir/temurin.tar.gz" 760f91b22c3efc9bd1b64ff950598231be82928cc807e30691a0e7a2995a62c0
  tar -xzf "$tools_dir/temurin.tar.gz" -C "$tools_dir/jdk" --strip-components=1
fi
if ! [[ -x $tools_dir/k6/k6 ]]; then
  download https://github.com/grafana/k6/releases/download/v1.6.1/k6-v1.6.1-linux-amd64.tar.gz \
    "$tools_dir/k6.tar.gz" 68df4958a1b089dc6f70a234e07c7ec818922f83b261ca24f3abf79882b13343
  tar -xzf "$tools_dir/k6.tar.gz" -C "$tools_dir/k6" --strip-components=1
fi

if [[ -z ${BENCHMARK_PG_BIN_DIR:-} ]]; then
  pg_prefix="$tools_dir/postgres"
  if ((EUID == 0)); then
    # Keep server binaries reachable by nobody even if the notebook workspace is private.
    pg_prefix=$(mktemp -d /tmp/kronyka-postgres.XXXXXX)
    chmod 755 "$pg_prefix"
  fi
  if ! [[ -x $pg_prefix/bin/postgres ]]; then
    if ! [[ -x $tools_dir/bin/micromamba ]]; then
      download https://conda.anaconda.org/conda-forge/linux-64/micromamba-2.10.0-0.tar.bz2 \
        "$tools_dir/micromamba.tar.bz2" 9a97976244929bbae28fb1fae504e74a3e7e6d1932870e3a03321f01b7fbd07b
      tar -xjf "$tools_dir/micromamba.tar.bz2" -C "$tools_dir" bin/micromamba
    fi
    (
      umask 022
      mkdir -p -- "$pg_prefix/conda-meta"
      touch "$pg_prefix/conda-meta/history"
      XDG_CACHE_HOME="$tools_dir/cache" CONDA_PKGS_DIRS="$tools_dir/mamba/pkgs" \
        MAMBA_ROOT_PREFIX="$tools_dir/mamba" "$tools_dir/bin/micromamba" install --no-rc --yes \
        -c https://conda.anaconda.org/conda-forge -p "$pg_prefix" 'postgresql=18.7=h11d9da8_3'
    )
  fi
  export BENCHMARK_PG_BIN_DIR="$pg_prefix/bin"
  export BENCHMARK_PG_DISTRIBUTION='conda-forge postgresql=18.7=h11d9da8_3'
fi
if [[ $("$BENCHMARK_PG_BIN_DIR/postgres" --version) != 'postgres (PostgreSQL) 18.7' ]]; then
  echo 'PostgreSQL 18.7 is required for this comparison.' >&2
  exit 2
fi
export JAVA_HOME="$tools_dir/jdk" K6_BIN="$tools_dir/k6/k6"

# --- Build both applications ----------------------------------------------------------------------
v2_commit=$(git -C "$repo" rev-parse HEAD)
if ! [[ -e $v1_dir ]]; then
  git -C "$repo" worktree add --detach "$v1_dir" "$v1_commit"
fi
if [[ $(git -C "$v1_dir" rev-parse HEAD) != "$v1_commit" ]] || ! git -C "$v1_dir" diff --quiet HEAD --; then
  echo "The V1 checkout must be at $v1_commit with no tracked edits: $v1_dir" >&2
  exit 2
fi
(cd "$v1_dir" && ./gradlew --no-daemon -q bootJar)
(cd "$repo" && ./gradlew --no-daemon -q bootJar)
declare -A jar=(
  [v1]="$v1_dir/build/libs/Kronyka-0.0.3.jar"
  [v2-single]="$repo/build/libs/Kronyka-0.0.3.jar"
)
declare -A commit=([v1]="$v1_commit" [v2-single]="$v2_commit")
for version in "${version_list[@]}"; do
  [[ -f ${jar[$version]} ]] || { echo "Missing application jar: ${jar[$version]}" >&2; exit 1; }
done

# --- Shared configuration (BENCHMARK_PROTOCOL.md, Kaggle section) ---------------------------------
output=$(mktemp -d "$work_dir/kronyka-b06-results.XXXXXX")
state=$(mktemp -d /tmp/kronyka-b06.XXXXXX)
if ((EUID == 0)); then chmod 755 "$state"; fi
mkdir -- "$output/console" "$output/locks"
db="$here/seed/benchmark-db.sh"
export OUTPUT_DIR="$output"
export BENCHMARK_DB_BACKEND=native BENCHMARK_DB_DIR="$state/pgdata"
export BENCHMARK_DB_PORT=${BENCHMARK_DB_PORT:-55432}
export SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:$BENCHMARK_DB_PORT/kronyka_benchmark"
export SPRING_DATASOURCE_USERNAME=kronyka SPRING_DATASOURCE_PASSWORD=kronyka_local
export JWT_SECRET="$(openssl rand -hex 32)"
export SERVER_ADDRESS=127.0.0.1 SERVER_PORT=18080
export MANAGEMENT_SERVER_ADDRESS=127.0.0.1 MANAGEMENT_SERVER_PORT=9091
export BASE_URL="http://127.0.0.1:$SERVER_PORT" HEALTH_URL="http://127.0.0.1:$MANAGEMENT_SERVER_PORT/actuator/health"
export SPRING_PROFILES_ACTIVE=benchmark APP_PROFILE=benchmark
export SPRING_EXPOSED_SHOW_SQL=false SPRING_EXPOSED_GENERATE_DDL=false APP_SQL_LOGGING=false
export KRONYKA_AUCTION_SETTLEMENT_ENABLED=true
export KRONYKA_AUCTION_SETTLEMENT_FIXED_DELAY_MS=5000 KRONYKA_AUCTION_SETTLEMENT_BATCH_SIZE=50
export APP_SETTLEMENT_DELAY_MS=5000 APP_SETTLEMENT_BATCH_SIZE=50
export HOT_PERCENT=80 REQUEST_TIMEOUT=10s
if [[ $suite == quick ]]; then
  export WARMUP_SECONDS=10 DURATION=20s
else
  export WARMUP_SECONDS=30 DURATION=60s
fi
# Same heap as the V0/V1 Kaggle comparison; the benchmark profile keeps the pool at 10.
jvm_options=(-Xms256m -Xmx1024m)
export APP_DB_POOL_SIZE=10

app_pid=
sampler_pid=
stop_sampler() {
  if [[ -n $sampler_pid ]]; then
    kill "$sampler_pid" 2>/dev/null || true
    wait "$sampler_pid" 2>/dev/null || true
    sampler_pid=
  fi
}
stop_app() {
  if [[ -n $app_pid ]]; then
    kill "$app_pid" 2>/dev/null || true
    wait "$app_pid" 2>/dev/null || true
    app_pid=
  fi
}
finish() {
  local status=$?
  stop_sampler
  stop_app
  if [[ -f $BENCHMARK_DB_DIR/.kronyka-disposable-benchmark ]]; then
    "$db" stop >> "$output/database.log" 2>&1 || true
    cp -- "$BENCHMARK_DB_DIR/server.log" "$output/postgres-server.log" 2>/dev/null || true
  fi
  printf 'script_exit_code=%s\nfinished_at=%s\n' "$status" "$(date -u +%FT%TZ)" >> "$output/session.txt"
  # Two archives: everything except the raw k6 samples (small, enough for the comparison), and the
  # raw samples alone (large; kept in the notebook output as evidence).
  tar -czf "$output.tar.gz" -C "$output" --exclude=raw.json.gz .
  (cd "$output" && find . -name raw.json.gz -print0 | tar -czf "$output-raw.tar.gz" --null -T -)
  printf 'Download the results from %s.tar.gz (%s)\n' "$output" "$(du -h "$output.tar.gz" | cut -f1)"
  printf 'Raw k6 samples: %s-raw.tar.gz (%s)\n' "$output" "$(du -h "$output-raw.tar.gz" | cut -f1)"
}
trap finish EXIT

{
  printf 'suite=%s\nrounds=%s\nversions=%s\nstarted_at=%s\n' "$suite" "$rounds" "$versions" "$(date -u +%FT%TZ)"
  printf 'v1_commit=%s\nv2_commit=%s\ntooling_commit=%s\n' "$v1_commit" "$v2_commit" "$v2_commit"
  printf 'jvm_options=%s\ndb_pool_size=%s\nwarmup_seconds=%s\nduration=%s\n' \
    "${jvm_options[*]}" "$APP_DB_POOL_SIZE" "$WARMUP_SECONDS" "$DURATION"
  printf 'cpu_limit=%s\nmemory_limit=%s\n' \
    "$(cat /sys/fs/cgroup/cpu.max 2>/dev/null || true)" "$(cat /sys/fs/cgroup/memory.max 2>/dev/null || true)"
  printf 'nproc=%s\ntz=%s\n' "$(nproc)" "$TZ"
  lscpu | awk -F: '$1 == "CPU(s)" || $1 == "Model name" {print}'
  free -m
  "$JAVA_HOME/bin/java" -XX:+PrintFlagsFinal "${jvm_options[@]}" -version 2>/dev/null |
    awk '$2 ~ /^Use(G1|Serial|Parallel|Z|Shenandoah)GC$/ && $4 == "true" {print "gc=" $2}'
} > "$output/session.txt" 2>&1

"$db" start > "$output/database.log" 2>&1 || { cat "$output/database.log" >&2; exit 1; }
# V1 and V2 use the same schema: the V1 baseline plus the pagination index (db/migrations 001, 002).
"$db" upgrade >> "$output/database.log" 2>&1
"$db" metadata >> "$output/session.txt"

healthy() {
  curl --noproxy '*' --max-time 2 -fsS "$HEALTH_URL" >/dev/null 2>&1
}

start_app() {
  local version=$1 label=$2 log
  log="$output/console/$label-server.log"
  "$JAVA_HOME/bin/java" "${jvm_options[@]}" -jar "${jar[$version]}" > "$log" 2>&1 &
  app_pid=$!
  printf '%s\t%s\t%s\t%s\n' "$label" "$app_pid" "${commit[$version]}" \
    "$JAVA_HOME/bin/java ${jvm_options[*]} -jar ${jar[$version]}" >> "$output/apps.tsv"
  for ((attempt = 0; attempt < 90; attempt++)); do
    if healthy; then return 0; fi
    kill -0 "$app_pid" 2>/dev/null || break
    sleep 1
  done
  tail -n 50 "$log" >&2
  return 1
}

# Deadlock and rollback counters of the benchmark database (cumulative since the cluster started).
db_counters() {
  "$db" psql -At -F, -c "SELECT deadlocks, xact_commit, xact_rollback FROM pg_stat_database
    WHERE datname = current_database()" 2>/dev/null || echo ',,'
}

# Samples sessions waiting for a row/table lock every 250 ms on one connection. Timestamps allow
# selecting the measured window later (the k6 raw file has the request timestamps). psql runs
# directly (not through benchmark-db.sh) so that $! is psql itself and stop_sampler ends it.
lock_query="SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.MS'),
  count(*) FILTER (WHERE wait_event_type = 'Lock'), count(*) FILTER (WHERE state = 'active')
  FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid() \\watch 0.25"
start_sampler() {
  local file=$1
  PGPASSWORD=kronyka_local PGCONNECT_TIMEOUT=5 PGSSLMODE=disable \
    "$BENCHMARK_PG_BIN_DIR/psql" -X -w -At -F, -h 127.0.0.1 -p "$BENCHMARK_DB_PORT" -U kronyka \
    -d kronyka_benchmark > "$file" 2>/dev/null <<< "$lock_query" &
  sampler_pid=$!
}

failures=0
current_version=
current_label=
# run NAME SCENARIO [VAR=value ...]
run() {
  local name=$1 scenario=$2 run_id status=0 before after
  shift 2
  run_id="$current_label-$name"
  if ! healthy; then
    printf '%s\tapp not healthy before %s, restarting\n' "$(date -u +%FT%TZ)" "$run_id" >> "$output/events.log"
    stop_app
    start_app "$current_version" "$current_label-restart-$name" || true
  fi
  before=$(db_counters)
  start_sampler "$output/locks/$run_id.csv"
  env "$@" RUN_ID="$run_id" "$here/run_test.sh" "$scenario" > "$output/console/$run_id.log" 2>&1 || status=$?
  stop_sampler
  after=$(db_counters)
  printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$current_label" "$current_version" "$name" "$scenario" "$status" \
    "$before" "$after" >> "$output/runs.tsv"
  printf '%s  %-48s exit %s\n' "$(date -u +%T)" "$run_id" "$status"
  if ((status != 0 && status != 99)); then failures=$((failures + 1)); fi
}

workloads() {
  run smoke smoke
  if [[ $suite == quick ]]; then
    run read-heavy read-heavy DATASET_SIZE=10000 LOAD_MODEL=arrival ARRIVAL_RATE=50 VUS=20
    run mixed-vus-100 mixed DATASET_SIZE=10000 LOAD_MODEL=vus VUS=100
    run write-heavy-vus-20 write-heavy DATASET_SIZE=10000 LOAD_MODEL=vus VUS=20
    run dutch-race dutch-race DATASET_SIZE=1000
    run vickrey-backlog vickrey-lifecycle DATASET_SIZE=1000 BACKLOG=5 \
      COMMIT_WINDOW_MS=15000 REVEAL_WINDOW_MS=15000 SETTLEMENT_WAIT_MS=60000
    return
  fi
  # The inherited V0/V1 comparison point.
  run read-heavy read-heavy DATASET_SIZE=100000 LOAD_MODEL=arrival ARRIVAL_RATE=50 VUS=20
  # Protocol workload matrix.
  local vus
  for vus in 20 100 500 1000; do
    run "mixed-vus-$vus" mixed DATASET_SIZE=10000 LOAD_MODEL=vus VUS="$vus"
  done
  run mixed-spike mixed DATASET_SIZE=10000 LOAD_MODEL=spike VUS=500
  run mixed-arrival mixed DATASET_SIZE=10000 LOAD_MODEL=arrival VUS=20 MAX_VUS=100 ARRIVAL_RATE=100
  # Writes are where V2 changes behaviour (row locks on commit, reveal, cancel and settlement).
  run write-heavy-vus-100 write-heavy DATASET_SIZE=10000 LOAD_MODEL=vus VUS=100
  run dutch-race dutch-race DATASET_SIZE=1000
  run vickrey-backlog vickrey-lifecycle DATASET_SIZE=1000 BACKLOG=60 \
    COMMIT_WINDOW_MS=60000 REVEAL_WINDOW_MS=60000 SETTLEMENT_WAIT_MS=120000
}

printf 'label\tversion\tworkload\tscenario\texit_code\tdb_before(deadlocks,commits,rollbacks)\tdb_after\n' \
  > "$output/runs.tsv"
printf 'label\tpid\tcommit\tcommand\n' > "$output/apps.tsv"
cd "$repo"
count=${#version_list[@]}
for ((round = 1; round <= rounds; round++)); do
  for ((index = 0; index < count; index++)); do
    current_version=${version_list[$(((index + round - 1) % count))]}
    current_label="r$round-$current_version"
    printf '%s  round %s: %s\n' "$(date -u +%T)" "$round" "$current_version"
    export APP_COMMIT="${commit[$current_version]}"
    if ! start_app "$current_version" "$current_label"; then
      printf '%s\t%s did not start\n' "$(date -u +%FT%TZ)" "$current_label" >> "$output/events.log"
      failures=$((failures + 1))
      stop_app
      continue
    fi
    workloads
    stop_app
  done
done

runs=()
for dir in "$output"/r*-*/; do
  [[ -f $dir/raw.json.gz ]] && runs+=("${dir%/}")
done
if ((${#runs[@]} > 0)); then
  python3 "$here/profile/summary.py" "${runs[@]}" > "$output/endpoint-latency.csv" 2> "$output/run-counters.txt" ||
    echo 'summary.py failed; the raw data is still in the archive.' >&2
fi
printf 'failed_runs=%s\n' "$failures" >> "$output/session.txt"
if ((failures > 0)); then
  printf 'WARNING: %s run(s) ended with an error other than a threshold breach; see runs.tsv and events.log.\n' "$failures"
fi
