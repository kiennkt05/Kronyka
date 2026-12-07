#!/usr/bin/env bash
set -euo pipefail

here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
repo=$(cd -- "$here/../../.." && pwd)
work_dir=$(cd -- "${KAGGLE_WORK_DIR:-/kaggle/working}" && pwd)
tools_dir=${BENCHMARK_TOOLS_DIR:-"$work_dir/kronyka-tools"}
baseline=12b4314157a22f0b18f1a0931a61eac363e23cce
v0="$work_dir/Kronyka-v0"

if [[ $(uname -s) != Linux || $(uname -m) != x86_64 ]]; then
  echo 'This installer expects an x86-64 Linux CPU session.' >&2
  exit 2
fi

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
      # Initialize a local prefix without registering it in the user's home.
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
if ! [[ -e $v0 ]]; then
  git -C "$repo" worktree add --detach "$v0" "$baseline"
fi
if [[ $(git -C "$v0" rev-parse HEAD) != "$baseline" ]] || ! git -C "$v0" diff --quiet HEAD --; then
  echo "The baseline checkout must be at $baseline with no tracked edits: $v0" >&2
  exit 2
fi
(cd "$v0" && ./gradlew --no-daemon bootJar)
(cd "$repo" && ./gradlew --no-daemon bootJar)

output=$(mktemp -d "$work_dir/kronyka-results.XXXXXX")
state=$(mktemp -d /tmp/kronyka-bench.XXXXXX)
# A root notebook runs the PostgreSQL process under nobody, which needs directory traversal.
if ((EUID == 0)); then chmod 755 "$state"; fi
db="$here/seed/benchmark-db.sh"
export OUTPUT_DIR="$output"
export BENCHMARK_DB_BACKEND=native BENCHMARK_DB_DIR="$state/pgdata"
export BENCHMARK_DB_PORT=${BENCHMARK_DB_PORT:-55432}
export SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:$BENCHMARK_DB_PORT/kronyka_benchmark"
export SPRING_DATASOURCE_USERNAME=kronyka SPRING_DATASOURCE_PASSWORD=kronyka_local
export JWT_SECRET="$(openssl rand -hex 32)"
export SERVER_ADDRESS=127.0.0.1 SERVER_PORT=${SERVER_PORT:-18080}
export MANAGEMENT_SERVER_ADDRESS=127.0.0.1 MANAGEMENT_SERVER_PORT=${MANAGEMENT_SERVER_PORT:-9091}
export BASE_URL="http://127.0.0.1:$SERVER_PORT" HEALTH_URL="http://127.0.0.1:$MANAGEMENT_SERVER_PORT/actuator/health"
export DATASET_SIZE=${DATASET_SIZE:-100000} HOT_PERCENT=${HOT_PERCENT:-80}
export LOAD_MODEL=arrival ARRIVAL_RATE=${ARRIVAL_RATE:-50} VUS=${VUS:-20}
export WARMUP_SECONDS=${WARMUP_SECONDS:-30} DURATION=${DURATION:-60s}
repeats=${BENCHMARK_REPEATS:-3}
if ! [[ $repeats =~ ^[1-9][0-9]*$ ]]; then
  echo 'BENCHMARK_REPEATS must be a positive integer.' >&2
  exit 2
fi

stop_app() {
  if [[ -n ${app_pid:-} ]]; then
    kill "$app_pid" 2>/dev/null || true
    wait "$app_pid" 2>/dev/null || true
    app_pid=
  fi
}

finish() {
  stop_app
  if [[ -f $BENCHMARK_DB_DIR/.kronyka-disposable-benchmark ]]; then
    "$db" stop >> "$output/database.log" 2>&1 || true
    cp -- "$BENCHMARK_DB_DIR/server.log" "$output/postgres-server.log" 2>/dev/null || true
  fi
  tar -czf "$output.tar.gz" -C "$output" .
  printf 'Download the results from %s.tar.gz\n' "$output"
}
trap finish EXIT
"$db" start > "$output/database.log" 2>&1 || { cat "$output/database.log" >&2; exit 1; }

start_app() {
  local jar=$1 log=$2
  "$JAVA_HOME/bin/java" -Xms256m -Xmx1024m -jar "$jar" > "$log" 2>&1 &
  app_pid=$!
  for ((attempt = 0; attempt < 60; attempt++)); do
    if curl --noproxy '*' --max-time 1 -fsS "$HEALTH_URL" >/dev/null 2>&1; then return 0; fi
    kill -0 "$app_pid" 2>/dev/null || break
    sleep 1
  done
  tail -n 50 "$log" >&2
  return 1
}

cd "$repo"
failed=0
for version in v0 v1; do
  if [[ $version == v0 ]]; then
    export APP_COMMIT="$baseline" APP_PROFILE=default APP_SQL_LOGGING=true
    export SPRING_PROFILES_ACTIVE=default SPRING_EXPOSED_SHOW_SQL=true
    export SPRING_EXPOSED_GENERATE_DDL=true
    jar="$v0/build/libs/Kronyka-0.0.3.jar"
  else
    "$db" upgrade >> "$output/database.log"
    export APP_COMMIT="$(git rev-parse HEAD)" APP_PROFILE=benchmark APP_SQL_LOGGING=false
    export SPRING_PROFILES_ACTIVE=benchmark SPRING_EXPOSED_SHOW_SQL=false
    export SPRING_EXPOSED_GENERATE_DDL=false
    jar="$repo/build/libs/Kronyka-0.0.3.jar"
  fi

  start_app "$jar" "$output/$version-server.log"
  RUN_ID="$version-smoke" "$here/run_test.sh" smoke
  for ((repeat = 1; repeat <= repeats; repeat++)); do
    status=0
    RUN_ID="$version-read-$repeat" "$here/run_test.sh" read-heavy || status=$?
    if ((status != 0 && status != 99)); then exit "$status"; fi
    if ((status == 99)); then failed=99; fi
  done
  stop_app
done

python3 "$here/profile/summary.py" "$output"/v0-read-* "$output"/v1-read-* \
  > "$output/endpoint-latency.csv" 2> "$output/run-counters.txt"
exit "$failed"
