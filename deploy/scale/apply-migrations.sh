#!/bin/sh
# One-time schema step for the two-instance deployment (B04). Compose runs it in the `migrate`
# service, after PostgreSQL is healthy and before any application instance starts; both instances
# run with KRONYKA_GENERATE_DDL=false. It follows db/migrations and the V1 handoff
# (docs/phase2/01-foundation/HANDOFF.md): plain SQL files applied with psql, one process at a time.
#
# The migration files are not written to run twice, so each one is applied only when what it
# creates is missing. Running the step again (every `up`) changes nothing. A new migration needs
# its own check here.
#
# Connection: the standard libpq variables PGHOST, PGDATABASE, PGUSER, PGPASSWORD.
set -eu

MIGRATIONS="${KRONYKA_MIGRATIONS_DIR:-/kronyka/migrations}"
psql_value() { psql -X -v ON_ERROR_STOP=1 -qtA -c "$1"; }

# 001: baseline schema. A database created by V0 (Exposed at startup) already has it.
if [ "$(psql_value "select to_regclass('public.auction') is not null")" = "t" ]; then
  echo "001_baseline: schema present, skipped"
else
  psql -X -v ON_ERROR_STOP=1 --single-transaction -f "$MIGRATIONS/001_baseline.sql"
  echo "001_baseline: applied"
fi

# 002: pagination index. CREATE INDEX CONCURRENTLY runs in autocommit mode; a failed build leaves
# an invalid index that must be removed with db/rollback/002_auction_pagination.sql first.
state="$(psql_value "select coalesce((select indisvalid::text from pg_index where indexrelid = to_regclass('public.idx_auction_created_id')), 'missing')")"
case "$state" in
  true)
    echo "002_auction_pagination: index present, skipped" ;;
  missing)
    psql -X -v ON_ERROR_STOP=1 -f "$MIGRATIONS/002_auction_pagination.sql"
    echo "002_auction_pagination: applied" ;;
  *)
    echo "002_auction_pagination: invalid index public.idx_auction_created_id;" \
         "run db/rollback/002_auction_pagination.sql, then start again" >&2
    exit 1 ;;
esac
