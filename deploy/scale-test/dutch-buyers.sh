#!/usr/bin/env bash
# B05: many buyers for one Dutch auction at once, through the gateway of the two-instance deployment.
# Each trial must end with exactly one purchase (HTTP 200), every other buyer an expected conflict
# (HTTP 409), and a stored auction that matches the winning response: SOLD, version 1, one committed
# SOLD write. Records database lock waits and deadlocks during the run.
#
# Usage (repository root, deployment running): bash deploy/scale-test/dutch-buyers.sh [buyers=100] [trials=3]
source "$(dirname "$0")/b05-lib.sh"
BUYERS="${1:-100}"
TRIALS="${2:-3}"
PY="${PYTHON:-$(command -v python || command -v python3)}"

seed_users "$BUYERS"
psql_db < "$B05_DIR/sql/b05-audit.sql" > /dev/null
log="$OUT_DIR/dutch-$BUYERS.log"
samples="$OUT_DIR/dutch-$BUYERS-locks.txt"
rows="$OUT_DIR/dutch-$BUYERS-stored.txt"

echo "== Dutch race through the gateway | buyers=$BUYERS trials=$TRIALS project=$PROJECT"
deadlocks_before="$(deadlocks)"
sampler="$(start_lock_sampler "$samples")"
k6_run -e BUYERS="$BUYERS" -e TRIALS="$TRIALS" /scripts/dutch-buyers.js > "$log" 2>&1 || { tail -20 "$log"; fail "k6 run failed"; }
lock_summary="$(stop_lock_sampler "$sampler" "$samples")"
deadlocks_after="$(deadlocks)"

: > "$rows"
for auction in $(sed -n 's/.*"auction":"\([0-9a-f-]*\)".*/\1/p' "$log"); do
  psql_db -c "SELECT a.id, a.status, a.winner_id, a.final_price, a.version,
                     (SELECT count(*) FROM b05_terminal_write w WHERE w.auction_id = a.id AND w.status = 'SOLD')
              FROM public.auction a WHERE a.id = '$auction'" >> "$rows"
done
"$PY" -I "$B05_DIR/b05_report.py" dutch "$log" "$rows" && verdict=PASS || verdict=FAIL
echo "database: $lock_summary deadlocks=$((deadlocks_after - deadlocks_before))"
echo "== $verdict"
[ "$verdict" = PASS ]
