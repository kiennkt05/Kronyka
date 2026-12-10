#!/usr/bin/env bash
# B05: a settlement worker is killed while both instances drain a backlog of due Vickrey auctions.
# Seeds <auctions> auctions that fall due together, kills <service> with SIGKILL once <KILL_AFTER> are
# settled, and follows the backlog until it is empty. Then checks the stored result of every auction
# (settled, exactly one committed write, correct winner and price), reports settlement lag and backlog
# drain, database lock waits and deadlocks, and whether PostgreSQL saw the kill in an open transaction.
#
# Usage (repository root, deployment running): bash deploy/scale-test/settlement-crash.sh [auctions=3000] [service=app]
# Settings: KILL_AFTER (settled count, default auctions/5), DUE_IN (seconds, 15), TIMEOUT_S (600).
# Once KILL_AFTER auctions are settled, the kill waits (up to 5 s) until PostgreSQL shows a transaction
# open on one of <service>'s connections, so that it lands inside a settlement transaction; the
# PostgreSQL log then says "unexpected EOF on client connection with an open transaction".
# A long scheduler batch makes the kill likely to land inside a settlement transaction; start the
# deployment with for example KRONYKA_AUCTION_SETTLEMENT_BATCH_SIZE=500 KRONYKA_AUCTION_SETTLEMENT_FIXED_DELAY_MS=500.
source "$(dirname "$0")/b05-lib.sh"
AUCTIONS="${1:-3000}"
SERVICE="${2:-app}"
KILL_AFTER="${KILL_AFTER:-$(( AUCTIONS / 5 ))}"
DUE_IN="${DUE_IN:-15}"
TIMEOUT_S="${TIMEOUT_S:-600}"
run="r$(date +%Y%m%d%H%M%S)"
backlog="$OUT_DIR/settlement-$run-backlog.txt"
samples="$OUT_DIR/settlement-$run-locks.txt"

ip_of() { docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$(container_of "$1")"; }

settings() { docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$(container_of "$1")" |
  sed -n 's/^KRONYKA_AUCTION_SETTLEMENT_\(ENABLED\|BATCH_SIZE\|FIXED_DELAY_MS\)=/\1=/p' | tr '\n' ' '; }

seed_users 2
target_ip="$(ip_of "$SERVICE")"
in_tx_sql="SELECT count(*) FROM pg_stat_activity WHERE client_addr = '$target_ip' AND xact_start IS NOT NULL"
psql_db < "$B05_DIR/sql/b05-audit.sql" > /dev/null
echo "== Settlement worker crash | run=$run auctions=$AUCTIONS kill=$SERVICE after $KILL_AFTER settled, due in ${DUE_IN}s"
echo "settings: app: $(settings app)| app-2: $(settings app-2)"
deadlocks_before="$(deadlocks)"
sampler="$(start_lock_sampler "$samples")"
psql_db -v run="$run" -v auctions="$AUCTIONS" -v due_in="$DUE_IN" < "$B05_DIR/sql/b05-settlement.sql" > /dev/null
t_seeded=$(now_ms)

count_sql="SELECT count(*) FILTER (WHERE status = 'SETTLED'),
  count(*) FILTER (WHERE status <> 'SETTLED' AND reveal_end_time <= (clock_timestamp() AT TIME ZONE 'UTC'))
  FROM public.auction WHERE title LIKE 'B05 settlement $run %'"
killed=0; settled_at_kill=-1; t_kill=-1; t_first=-1; t_done=-1; last_change=$t_seeded; max_stall=0; last_settled=0
: > "$backlog"
while :; do
  IFS='|' read -r settled due < <(psql_db -c "$count_sql")
  t=$(now_ms)
  echo "$(( t - t_seeded ))|$settled|$due" >> "$backlog"
  if [ "$settled" -gt "$last_settled" ]; then
    [ "$t_first" -lt 0 ] && t_first=$t
    [ "$t_first" -ge 0 ] && [ "$last_settled" -gt 0 ] && [ $(( t - last_change )) -gt "$max_stall" ] && max_stall=$(( t - last_change ))
    last_change=$t; last_settled=$settled
  fi
  if [ "$killed" -eq 0 ] && [ "$settled" -ge "$KILL_AFTER" ]; then
    victim="$(container_of "$SERVICE")"
    for _ in $(seq 100); do
      open_tx="$(psql_db -c "$in_tx_sql")"
      [ "$open_tx" -gt 0 ] && break
      sleep 0.05
    done
    t_kill=$(now_ms); docker kill --signal KILL "$victim" > /dev/null
    killed=1; settled_at_kill=$settled
    echo "killed $SERVICE at $(( t_kill - t_seeded )) ms after seeding, $settled settled; transactions open on its connections just before: $open_tx"
  fi
  if [ "$settled" -ge "$AUCTIONS" ]; then t_done=$t; break; fi
  [ $(( t - t_seeded )) -lt $(( TIMEOUT_S * 1000 )) ] || break
  sleep 0.25
done
state_after_kill="$(docker inspect -f '{{.State.Status}} exit={{.State.ExitCode}} restarts={{.RestartCount}}' "$(docker compose -p "$PROJECT" ps -a -q "$SERVICE")")"
lock_summary="$(stop_lock_sampler "$sampler" "$samples")"
deadlocks_after="$(deadlocks)"
docker compose -p "$PROJECT" start "$SERVICE" > /dev/null 2>&1

IFS='|' read -r total settled once none more wrong still_due lag50 lag95 lagmax < <(psql_db -v run="$run" < "$B05_DIR/sql/b05-settlement-check.sql")
pg_lines="$(docker logs --since "$(( t_kill / 1000 - 1 ))" "$(container_of postgres)" 2>&1 |
  grep -E 'open transaction|unexpected EOF|could not receive data' | sed 's/^[0-9-]* [0-9:.]* [A-Z]* *//' | sort | uniq -c || true)"

echo "killed container afterwards: $state_after_kill (started again by this script)"
echo "stored: auctions=$total settled=$settled one_write=$once no_write=$none more_writes=$more wrong_result=$wrong still_due=$still_due"
echo "lag (first committed write - reveal deadline): p50=${lag50}s p95=${lag95}s max=${lagmax}s"
if [ "$t_done" -ge 0 ]; then
  echo "backlog: first settlement $(( t_first - t_seeded )) ms after seeding (due after ${DUE_IN}s), empty after $(( t_done - t_seeded )) ms; longest pause in progress ${max_stall} ms"
else
  echo "backlog: not empty after ${TIMEOUT_S}s"
fi
echo "database: $lock_summary deadlocks=$((deadlocks_after - deadlocks_before))"
echo "postgres log after the kill:"; echo "${pg_lines:-  (no connection-loss line)}"
if [ "$killed" -eq 1 ] && [ "$total" -eq "$AUCTIONS" ] && [ "$settled" -eq "$AUCTIONS" ] && [ "$once" -eq "$AUCTIONS" ] &&
   [ "$wrong" -eq 0 ] && [ "$still_due" -eq 0 ]; then echo "== PASS"; else echo "== FAIL"; exit 1; fi
