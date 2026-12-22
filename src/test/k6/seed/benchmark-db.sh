#!/usr/bin/env bash
set -euo pipefail

here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
root=$(cd -- "$here/../../../.." && pwd)
name=${BENCHMARK_DB_CONTAINER:-kronyka-phase1-benchmark}
port=${BENCHMARK_DB_PORT:-55432}
image=${BENCHMARK_DB_IMAGE:-postgres:18-alpine@sha256:0115267ab5a509022df9319c77be365cef335adb71556c75f60f5360ee247e71}
database=kronyka_benchmark
label=example.kronyka.disposable-benchmark
backend=${BENCHMARK_DB_BACKEND:-docker}

case "$backend" in
  docker) ;;
  native)
    cluster=${BENCHMARK_DB_DIR:?Set BENCHMARK_DB_DIR to a new, private benchmark cluster path}
    cluster=$(realpath -m -- "$cluster")
    pg_bin=${BENCHMARK_PG_BIN_DIR:?Set BENCHMARK_PG_BIN_DIR to the PostgreSQL bin directory}
    pg_bin=$(realpath -- "$pg_bin")
    if ! [[ $port =~ ^[1-9][0-9]{3,4}$ ]] || ((port < 1024 || port > 65535)); then
      echo 'Invalid BENCHMARK_DB_PORT' >&2
      exit 2
    fi
    as_postgres=()
    if ((EUID == 0)); then
      as_postgres=(runuser -u nobody --)
    fi
    # Do not let ambient libpq settings redirect fixture operations to a different server.
    unset PGHOSTADDR PGSERVICE PGOPTIONS
    export PGPASSWORD=kronyka_local PGCONNECT_TIMEOUT=5 PGSSLMODE=disable
    ;;
  *)
    echo "Unknown benchmark database backend: $backend" >&2
    exit 2
    ;;
esac

verify_native_cluster() {
  if ! [[ -f $cluster/.kronyka-disposable-benchmark && -f $cluster/PG_VERSION ]]; then
    echo "Refusing to operate on an unmarked PostgreSQL cluster: $cluster" >&2
    exit 1
  fi
}

verify() {
  if [[ $backend == native ]]; then
    verify_native_cluster
    if [[ $(sql -Atc 'SHOW data_directory') != "$cluster" ]]; then
      echo "The server on port $port is not the disposable cluster $cluster" >&2
      exit 1
    fi
    return
  fi
  if [[ $(docker inspect --format '{{index .Config.Labels "example.kronyka.disposable-benchmark"}}' "$name") != v1 ]]; then
    echo "Refusing to operate on a container without the benchmark label: $name" >&2
    exit 1
  fi
}

sql() {
  if [[ $backend == native ]]; then
    "$pg_bin/psql" -X -w -h 127.0.0.1 -p "$port" -v ON_ERROR_STOP=1 -U kronyka -d "$database" "$@"
  else
    docker exec -i "$name" psql -X -v ON_ERROR_STOP=1 -U kronyka -d "$database" "$@"
  fi
}

start_native() {
  local password_file status=0
  umask 077
  mkdir -- "$cluster"
  password_file=$(mktemp)
  printf '%s\n' "$PGPASSWORD" > "$password_file"
  if ((EUID == 0)); then
    chown nobody -- "$cluster" "$password_file"
  fi
  "${as_postgres[@]}" "$pg_bin/initdb" -D "$cluster" -U kronyka --locale=C --encoding=UTF8 \
    --auth=scram-sha-256 --pwfile="$password_file" || status=$?
  rm -- "$password_file"
  if ((status != 0)); then return "$status"; fi
  touch "$cluster/.kronyka-disposable-benchmark"
  "${as_postgres[@]}" "$pg_bin/pg_ctl" -D "$cluster" -w -l "$cluster/server.log" \
    -o "-h 127.0.0.1 -p $port -c unix_socket_directories= -c shared_preload_libraries=pg_stat_statements -c track_io_timing=on" start
  if [[ $(sql -d postgres -Atc 'SHOW data_directory') != "$cluster" ]]; then
    echo "The server on port $port is not the disposable cluster $cluster" >&2
    return 1
  fi
  sql -d postgres -c 'CREATE DATABASE kronyka_benchmark'
}

start_docker() {
  docker run -d --name "$name" --label "$label=v1" \
    -e POSTGRES_USER=kronyka -e POSTGRES_PASSWORD=kronyka_local -e POSTGRES_DB="$database" \
    -p "127.0.0.1:$port:5432" "$image" -c shared_preload_libraries=pg_stat_statements -c track_io_timing=on
  for ((attempt = 0; attempt < 30; attempt++)); do
    if docker exec "$name" pg_isready -h 127.0.0.1 -U kronyka -d "$database" -q; then
      return 0
    fi
    sleep 1
  done
  echo 'The benchmark database did not become ready.' >&2
  return 1
}

case ${1:-} in
  start)
    if [[ $backend == native ]]; then
      start_native
    else
      start_docker
    fi
    sql -c 'CREATE EXTENSION pg_stat_statements'
    sql --single-transaction < "$root/db/migrations/001_baseline.sql"
    ;;
  reset)
    verify
    dataset=${DATASET_SIZE:-1000}
    fixtures=${FIXTURE_VUS:-${MAX_VUS:-${VUS:-20}}}
    if ! [[ $dataset =~ ^[1-9][0-9]{0,6}$ && $fixtures =~ ^(0|[1-9][0-9]{0,5})$ ]] ||
       ((dataset > 1000000 || fixtures > 200000)); then
      echo 'Invalid DATASET_SIZE or FIXTURE_VUS' >&2
      exit 2
    fi
    actors=${BENCHMARK_ACTORS:-0}
    [[ $actors =~ ^(0|[1-9][0-9]{0,3})$ ]] || { echo 'Invalid BENCHMARK_ACTORS' >&2; exit 2; }
    sql -v actor_count="$actors" -v dataset_size="$dataset" -v fixture_vus="$fixtures" < "$here/reset.sql"
    sql -c 'SELECT pg_stat_statements_reset();'
    ;;
  upgrade)
    verify
    sql < "$root/db/migrations/002_auction_pagination.sql"
    ;;
  rollback)
    verify
    sql < "$root/db/rollback/002_auction_pagination.sql"
    ;;
  psql)
    verify
    shift
    sql "$@"
    ;;
  metadata)
    verify
    printf 'postgres_backend=%s\n' "$backend"
    if [[ $backend == docker ]]; then
      printf 'postgres_image=%s\n' "$(docker image inspect "$(docker inspect --format '{{.Image}}' "$name")" \
        --format '{{json .RepoDigests}}')"
    else
      printf 'postgres_distribution=%s\n' "${BENCHMARK_PG_DISTRIBUTION:-local binaries}"
    fi
    printf 'postgres_version=%s\n' "$(sql -Atc 'SELECT version()')"
    printf 'postgres_collation=%s\n' "$(sql -Atc 'SELECT datcollate FROM pg_database WHERE datname = current_database()')"
    ;;
  stats)
    verify
    if [[ $backend == docker ]]; then
      docker stats --no-stream --format '{{json .}}' "$name"
    else
      sql -Atc "SELECT json_build_object('backend', 'native', 'connections', numbackends,
        'transactions_committed', xact_commit, 'blocks_read', blks_read, 'blocks_hit', blks_hit)
        FROM pg_stat_database WHERE datname = current_database()"
    fi
    ;;
  stop)
    if [[ $backend == native ]]; then
      verify_native_cluster
      "${as_postgres[@]}" "$pg_bin/pg_ctl" -D "$cluster" -w -m fast stop
    else
      verify
      docker rm -fv "$name"
    fi
    ;;
  *)
    echo "Usage: $0 {start|reset|upgrade|rollback|psql|metadata|stats|stop}" >&2
    exit 2
    ;;
esac
