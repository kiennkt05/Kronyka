#!/usr/bin/env bash
# Shared helpers for the B05 checks against the two-instance deployment (compose.scale.yaml).
# Sourced by dutch-buyers.sh, failover-load.sh and settlement-crash.sh; not run directly.
#
# The checks write fixtures and an audit trigger into the deployment's database: run them only on a
# disposable deployment (the default project name is kronyka-scale; remove it with `down -v`).
set -euo pipefail

B05_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT="${KRONYKA_SCALE_PROJECT:-kronyka-scale}"
K6_IMAGE="${KRONYKA_K6_IMAGE:-grafana/k6:1.6.1}"
OUT_DIR="${KRONYKA_B05_OUT:-$B05_DIR/out}"
mkdir -p "$OUT_DIR"

now_ms() { date +%s%3N; }
fail() { echo "FAIL: $*" >&2; exit 1; }

container_of() {
  local id
  id="$(docker compose -p "$PROJECT" ps -q "$1")"
  [ -n "$id" ] || fail "service $1 of project $PROJECT is not running"
  echo "$id"
}

# Docker on Windows (Git Bash) needs a Windows path for bind mounts.
host_path() { if command -v cygpath > /dev/null 2>&1; then cygpath -m "$1"; else echo "$1"; fi; }

# psql inside the PostgreSQL container (local socket, no password on the command line).
psql_db() {
  docker exec -i "$(container_of postgres)" \
    psql -X -v ON_ERROR_STOP=1 -qtA -U "${POSTGRES_USER:-kronyka}" -d "${POSTGRES_DB:-kronyka}" "$@"
}

# k6 in a container on the deployment's network; the gateway is reached as http://nginx.
k6_run() {
  MSYS_NO_PATHCONV=1 docker run --rm -i --network "${PROJECT}_default" \
    -v "$(host_path "$B05_DIR/k6"):/scripts:ro" "$K6_IMAGE" \
    run --quiet --log-format raw -e BASE_URL=http://nginx "$@"
}

seed_users() { # seed_users <buyers>: seller b05_user_0 and buyers b05_user_1..N (idempotent)
  psql_db -v buyers="$1" < "$B05_DIR/sql/b05-users.sql" > /dev/null
}

deadlocks() { psql_db -c "SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()"; }

# Samples the database every 100 ms in one psql session until stopped:
# "<time>|<backends waiting on a lock>|<backends idle in transaction>|<active backends>".
start_lock_sampler() { # start_lock_sampler <file>; prints the sampler's PID
  local sql="SELECT to_char(clock_timestamp(), 'HH24:MI:SS.MS'),
    count(*) FILTER (WHERE wait_event_type = 'Lock'), count(*) FILTER (WHERE state = 'idle in transaction'),
    count(*) FILTER (WHERE state = 'active')
    FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid()"
  printf "SET application_name = 'b05_lock_sampler';\n%s\n\\watch i=0.1 c=6000\n" "$(echo "$sql" | tr '\n' ' ')" |
    psql_db > "$1" 2>&1 &
  echo $!
}

stop_lock_sampler() { # stop_lock_sampler <pid> <file>; prints a one-line summary
  # Ending the session ends psql inside the container too (killing `docker exec` alone would not).
  psql_db -c "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name = 'b05_lock_sampler'" > /dev/null
  kill "$1" 2> /dev/null || true
  wait "$1" 2> /dev/null || true
  awk -F'|' 'NF == 4 { n++; if ($2 > 0) w++; if ($2 > m) m = $2; s += $2 }
    END { printf "lock samples=%d with_waiters=%d max_waiting=%d mean_waiting=%.2f\n", n, w, m, (n ? s / n : 0) }' "$2"
}
