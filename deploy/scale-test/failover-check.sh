#!/usr/bin/env bash
# External B05 check for the two-instance deployment (compose.scale.yaml).
#
# 1. Load spread  : a write through the gateway is readable through both instances.
# 2. Failover     : one application instance is stopped (or killed); the other keeps serving.
#                   Reports the error count and when the last error happened.
# 3. Recovery     : the instance is started again; reports how long until it serves traffic again.
#
# Requires bash, curl and docker. Run from the repository root after:
#   docker compose -f compose.yaml -f compose.scale.yaml -p kronyka-scale up -d --build --wait
#
# Settings (environment):
#   KRONYKA_GATEWAY_URL       gateway base URL            (default http://localhost:${KRONYKA_GATEWAY_PORT:-8080})
#   KRONYKA_SCALE_PROJECT     Compose project name         (default kronyka-scale)
#   KRONYKA_FAILOVER_SERVICE  instance to take down        (default app-2; app also stops settlement, see compose.scale.yaml)
#   KRONYKA_FAILOVER_MODE     stop (SIGTERM) or kill (SIGKILL)   (default stop)
#   KRONYKA_OUTAGE_SECONDS    how long to probe while it is down (default 15)
#   KRONYKA_SPREAD_REQUESTS   requests in the load-spread phase  (default 40)
set -euo pipefail

GATEWAY="${KRONYKA_GATEWAY_URL:-http://localhost:${KRONYKA_GATEWAY_PORT:-8080}}"
PROJECT="${KRONYKA_SCALE_PROJECT:-kronyka-scale}"
SERVICE="${KRONYKA_FAILOVER_SERVICE:-app-2}"
MODE="${KRONYKA_FAILOVER_MODE:-stop}"
OUTAGE_SECONDS="${KRONYKA_OUTAGE_SECONDS:-15}"
SPREAD_REQUESTS="${KRONYKA_SPREAD_REQUESTS:-40}"
PROBE_INTERVAL=0.1

now_ms() { date +%s%3N; }

# Prints "<http-status> <upstream-that-answered>" for a GET through the gateway.
probe() {
  local headers status upstream
  headers=$(curl -s -m 5 -D - -o /dev/null "$GATEWAY$1" || true)
  status=$(printf '%s' "$headers" | awk 'NR==1 {print $2}')
  upstream=$(printf '%s' "$headers" | tr -d '\r' | awk -F': ' 'tolower($1)=="x-kronyka-upstream" {print $2}')
  upstream="${upstream##*, }"
  echo "${status:-000} ${upstream:-none}"
}

json_field() { sed -n "s/.*\"$1\":\"\([^\"]*\)\".*/\1/p"; }

fail() { echo "FAIL: $*" >&2; exit 1; }

echo "== Kronyka two-instance check | gateway=$GATEWAY project=$PROJECT service=$SERVICE mode=$MODE"
curl -sf -m 5 "$GATEWAY/gateway-health" > /dev/null || fail "gateway not reachable at $GATEWAY"

# --- Setup: a user and one Dutch auction created through the gateway -----------------------------
user="scale$(now_ms)"
curl -sf -m 10 -H 'Content-Type: application/json' \
  -d "{\"username\":\"$user\",\"password\":\"scale-check-pw\",\"full_name\":\"Scale Check\"}" \
  "$GATEWAY/api/auth/register" > /dev/null || fail "register failed"
token=$(curl -sf -m 10 -H 'Content-Type: application/json' \
  -d "{\"username\":\"$user\",\"password\":\"scale-check-pw\"}" \
  "$GATEWAY/api/auth/login" | json_field access_token)
[ -n "$token" ] || fail "login returned no token"
start=$(date -u -d '-1 minute' +%Y-%m-%dT%H:%M:%SZ)
end=$(date -u -d '+1 hour' +%Y-%m-%dT%H:%M:%SZ)
auction=$(curl -sf -m 10 -H 'Content-Type: application/json' -H "Authorization: Bearer $token" \
  -d "{\"title\":\"Scale check\",\"start_price\":1000000,\"floor_price\":500000,\"step_decrement\":10000,\"step_interval_seconds\":60,\"start_time\":\"$start\",\"end_time\":\"$end\"}" \
  "$GATEWAY/api/auctions/dutch" | json_field auction_id)
[ -n "$auction" ] || fail "auction creation failed"
echo "setup: user=$user auction=$auction"

# --- 1. Load spread: the write is readable through every instance ---------------------------------
declare -A by_upstream=()
non_ok=0
for _ in $(seq "$SPREAD_REQUESTS"); do
  read -r status upstream < <(probe "/api/auctions/$auction")
  [ "$status" = "200" ] || non_ok=$((non_ok + 1))
  by_upstream["$upstream"]=$(( ${by_upstream["$upstream"]:-0} + 1 ))
done
spread=""
for u in "${!by_upstream[@]}"; do spread+="$u=${by_upstream[$u]} "; done
echo "spread: requests=$SPREAD_REQUESTS non200=$non_ok upstreams: $spread"
[ "$non_ok" -eq 0 ] || fail "reads of a committed write failed during load spread"
[ "${#by_upstream[@]}" -ge 2 ] || fail "only one instance served traffic"

# --- 2. Failover: take one instance down and keep probing -----------------------------------------
t_down=$(now_ms)
if [ "$MODE" = "kill" ]; then
  docker compose -p "$PROJECT" kill "$SERVICE" > /dev/null 2>&1
else
  docker compose -p "$PROJECT" stop "$SERVICE" > /dev/null 2>&1 &
fi
total=0; errors=0; last_error_ms=-1
deadline=$(( t_down + OUTAGE_SECONDS * 1000 ))
while [ "$(now_ms)" -lt "$deadline" ]; do
  read -r status _ < <(probe "/api/auctions/$auction/price")
  total=$((total + 1))
  if [ "$status" != "200" ]; then
    errors=$((errors + 1))
    last_error_ms=$(( $(now_ms) - t_down ))
  fi
  sleep "$PROBE_INTERVAL"
done
wait || true
echo "outage: service=$SERVICE mode=$MODE requests=$total errors=$errors last_error_after_ms=$last_error_ms"
[ "$total" -gt "$errors" ] || fail "no request succeeded while $SERVICE was down"

# --- 3. Recovery: start it again and wait until it serves traffic ---------------------------------
t_up=$(now_ms)
docker compose -p "$PROJECT" start "$SERVICE" > /dev/null 2>&1
container=$(docker compose -p "$PROJECT" ps -q "$SERVICE")
recovered_ms=-1
for _ in $(seq 600); do
  health=$(docker inspect -f '{{.State.Health.Status}}' "$container" 2>/dev/null || echo unknown)
  if [ "$health" = "healthy" ]; then recovered_ms=$(( $(now_ms) - t_up )); break; fi
  sleep 0.5
done
[ "$recovered_ms" -ge 0 ] || fail "$SERVICE did not become healthy again"
declare -A after=()
for _ in $(seq "$SPREAD_REQUESTS"); do
  read -r status upstream < <(probe "/api/auctions/$auction")
  after["$upstream"]=1
done
echo "recovery: healthy_after_ms=$recovered_ms instances_serving_after=${#after[@]}"
[ "${#after[@]}" -ge 2 ] || fail "$SERVICE is healthy but not receiving traffic"

echo "== PASS"
