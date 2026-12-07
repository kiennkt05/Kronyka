#!/usr/bin/env bash
set -euo pipefail

here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
db="$here/../seed/benchmark-db.sh"
out=${1:?Pass a new output directory}
mkdir -- "$out"
out=$(cd -- "$out" && pwd)
# Use a fresh analysis-only benchmark container because this script installs experimental indexes.
export BENCHMARK_DB_CONTAINER=${BENCHMARK_DB_CONTAINER:-"kronyka-query-plans-$$"}
export BENCHMARK_DB_PORT=${BENCHMARK_DB_PORT:-55433}
"$db" start > "$out/database.log"
trap '"$db" stop >> "$out/database.log"' EXIT

for size in 1000 10000 100000; do
  export DATASET_SIZE=$size FIXTURE_VUS=0
  "$db" reset > "$out/$size-seed.log"
  "$db" psql < "$here/settlement-fixtures.sql" >> "$out/$size-seed.log"
  for version in v0 pagination settlement; do
    if [[ $version == pagination ]]; then
      "$db" psql -c 'CREATE INDEX idx_auction_created_id ON public.auction (created_at DESC, id DESC)'
    elif [[ $version == settlement ]]; then
      "$db" psql -c "CREATE INDEX idx_auction_pending_candidate ON public.auction (reveal_end_time)
        WHERE type = 'VICKREY' AND status NOT IN ('SETTLED', 'CANCELLED')"
    fi
    for repetition in 1 2 3; do
      "$db" psql -c 'VACUUM (ANALYZE) public.auction' >> "$out/$size-seed.log"
      "$db" psql -v deep="$((size / 4))" < "$here/query-plans.sql" > "$out/$size-$version-$repetition.log"
    done
  done
  "$db" psql -c 'DROP INDEX public.idx_auction_created_id, public.idx_auction_pending_candidate'
done

export DATASET_SIZE=1000 FIXTURE_VUS=1
"$db" reset > "$out/bid-seed.log"
for count in 100 1000 10000; do
  "$db" psql -v bids="$count" < "$here/top-two-fixtures.sql" >> "$out/bid-seed.log"
  for repetition in 1 2 3; do
    "$db" psql < "$here/top-two.sql" > "$out/bids-$count-$repetition.log"
  done
done
