#!/usr/bin/env bash
set -euo pipefail

here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
root=$(cd -- "$here/../../../.." && pwd)
name=${BENCHMARK_DB_CONTAINER:-kronyka-phase1-benchmark}
port=${BENCHMARK_DB_PORT:-55432}
image=${BENCHMARK_DB_IMAGE:-postgres:18-alpine@sha256:0115267ab5a509022df9319c77be365cef335adb71556c75f60f5360ee247e71}
database=kronyka_benchmark
label=example.kronyka.disposable-benchmark

verify() {
  if [[ $(docker inspect --format '{{index .Config.Labels "example.kronyka.disposable-benchmark"}}' "$name") != v1 ]]; then
    echo "Refusing to operate on a container without the benchmark label: $name" >&2
    exit 1
  fi
}

sql() {
  docker exec -i "$name" psql -X -v ON_ERROR_STOP=1 -U kronyka -d "$database" "$@"
}

case ${1:-} in
  start)
    docker run -d --name "$name" --label "$label=v1" \
      -e POSTGRES_USER=kronyka -e POSTGRES_PASSWORD=kronyka_local -e POSTGRES_DB="$database" \
      -p "127.0.0.1:$port:5432" "$image" -c shared_preload_libraries=pg_stat_statements -c track_io_timing=on
    for ((attempt = 0; attempt < 30; attempt++)); do
      if docker exec "$name" pg_isready -h 127.0.0.1 -U kronyka -d "$database" -q; then
        sql -c 'CREATE EXTENSION pg_stat_statements;'
        sql --single-transaction < "$root/db/migrations/001_baseline.sql"
        exit 0
      fi
      sleep 1
    done
    echo "The benchmark database did not become ready." >&2
    exit 1
    ;;
  reset)
    verify
    dataset=${DATASET_SIZE:-1000}
    fixtures=${FIXTURE_VUS:-${MAX_VUS:-${VUS:-20}}}
    if ! [[ $dataset =~ ^[1-9][0-9]{0,6}$ && $fixtures =~ ^(0|[1-9][0-9]{0,4})$ ]] ||
       ((dataset > 1000000 || fixtures > 10000)); then
      echo 'Invalid DATASET_SIZE or FIXTURE_VUS' >&2
      exit 2
    fi
    sql -v dataset_size="$dataset" -v fixture_vus="$fixtures" < "$here/reset.sql"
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
  stop)
    verify
    docker rm -fv "$name"
    ;;
  *)
    echo "Usage: $0 {start|reset|upgrade|rollback|psql|stop}" >&2
    exit 2
    ;;
esac
