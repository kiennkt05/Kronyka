#!/usr/bin/env bash
# B05: one instance goes down while the gateway carries a constant request rate (k6), then comes back.
# Reports error rate, goodput and P95/P99 before, during and after the outage, when the last error
# happened, and how long the restarted instance needs until it serves traffic again.
#
# Usage (repository root, deployment running): bash deploy/scale-test/failover-load.sh [service=app] [mode=kill|stop]
# Settings: RATE (requests/s, default 100), DURATION_S (80), DOWN_AT (15 s after the load starts),
# UP_AT (35), WRITE_PERCENT (10). The load continues 45 s after the start command, because a restarted
# instance needs about 14 s to be healthy and Nginx may take longer to send it traffic again.
source "$(dirname "$0")/b05-lib.sh"
SERVICE="${1:-app}"
MODE="${2:-kill}"
RATE="${RATE:-100}"
DURATION_S="${DURATION_S:-80}"
DOWN_AT="${DOWN_AT:-15}"
UP_AT="${UP_AT:-35}"
PY="${PYTHON:-$(command -v python || command -v python3)}"

ip_of() { docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$(container_of "$1")"; }

seed_users 0
log="$OUT_DIR/failover-$SERVICE-$MODE.log"
events="$OUT_DIR/failover-$SERVICE-$MODE.events"
samples="$OUT_DIR/failover-$SERVICE-$MODE-locks.txt"
instance_before="$(ip_of "$SERVICE"):8080"

echo "== Failover under load | service=$SERVICE mode=$MODE rate=$RATE/s duration=${DURATION_S}s down_at=${DOWN_AT}s up_at=${UP_AT}s"
deadlocks_before="$(deadlocks)"
sampler="$(start_lock_sampler "$samples")"
k6_run -e RATE="$RATE" -e DURATION="${DURATION_S}s" -e WRITE_PERCENT="${WRITE_PERCENT:-10}" /scripts/failover-load.js > "$log" 2>&1 &
k6_pid=$!
for _ in $(seq 600); do grep -q '"t":' "$log" 2> /dev/null && break; sleep 0.5; done
grep -q '"t":' "$log" || fail "load did not start"
t_load=$(now_ms)

sleep "$DOWN_AT"
t_down=$(now_ms)
stop_pid=""
if [ "$MODE" = kill ]; then
  docker compose -p "$PROJECT" kill "$SERVICE" > /dev/null 2>&1
else
  docker compose -p "$PROJECT" stop "$SERVICE" > /dev/null 2>&1 &
  stop_pid=$!
fi

sleep $(( UP_AT - DOWN_AT ))
[ -z "$stop_pid" ] || wait "$stop_pid" || true
t_up=$(now_ms)
docker compose -p "$PROJECT" start "$SERVICE" > /dev/null 2>&1
t_healthy=-1
for _ in $(seq 600); do
  if [ "$(docker inspect -f '{{.State.Health.Status}}' "$(container_of "$SERVICE")")" = healthy ]; then t_healthy=$(now_ms); break; fi
  sleep 0.2
done
[ "$t_healthy" -ge 0 ] || fail "$SERVICE did not become healthy again"
instance_after="$(ip_of "$SERVICE"):8080"
wait "$k6_pid" || { tail -20 "$log"; fail "k6 run failed"; }
lock_summary="$(stop_lock_sampler "$sampler" "$samples")"
deadlocks_after="$(deadlocks)"

printf 't_load=%s\nt_down=%s\nt_up=%s\nt_healthy=%s\nservice=%s\nmode=%s\nrate=%s\ninstance_before=%s\ninstance_after=%s\n' \
  "$t_load" "$t_down" "$t_up" "$t_healthy" "$SERVICE" "$MODE" "$RATE" "$instance_before" "$instance_after" > "$events"
"$PY" -I "$B05_DIR/b05_report.py" failover "$log" "$events" && verdict=PASS || verdict=FAIL
echo "database: $lock_summary deadlocks=$((deadlocks_after - deadlocks_before))"
echo "== $verdict"
[ "$verdict" = PASS ]
