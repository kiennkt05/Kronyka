# Phase 1 handoff

The pinned V0 is `12b4314157a22f0b18f1a0931a61eac363e23cce`, with the local
baseline tag `phase1-v0.0.3`. The measured implementation is
`502da0b5a19bb5c50c02a3f297dd8b292c5cd32a` on `phase2/01-foundation`.
The release tag `phase2-v1` is reserved for the accepted merge to the team's
`main`. Use that tag as the Phase 2 starting point after acceptance.

## Run from a clean clone

```sh
git switch phase2/01-foundation
./gradlew test bootJar
docker compose up -d --build
curl --fail http://127.0.0.1:8080/actuator/health
curl --fail http://127.0.0.1:8080/v3/api-docs
```

Use Java 25. Compose uses PostgreSQL 18 and the existing multilayer Java AOT image.
Set real database credentials and a strong JWT secret through environment variables
for any persistent deployment. The tracked defaults are for local use.

The default profile uses Exposed schema initialization and quiet SQL logging.
Use `SPRING_PROFILES_ACTIVE=dev` for SQL logging. Use the benchmark profile with
the [benchmark database and harness](../BENCHMARK_PROTOCOL.md). It expects an
initialized schema, disables DDL generation, and exposes metrics on its dedicated
loopback management port with authenticated access.

## Apply and roll back the PostgreSQL schema

Use `psql` with a role that owns the app schema, and the usual libpq connection
environment variables. Verify the target database first.

- For a new migration-managed PostgreSQL database, apply the baseline once with
  `psql -X -v ON_ERROR_STOP=1 --single-transaction -f db/migrations/001_baseline.sql`.
  Existing V0 databases already have this schema. Confirm the real table name
  `public.vickreybid` and skip the baseline script there.
- Apply the index with
  `psql -X -v ON_ERROR_STOP=1 -f db/migrations/002_auction_pagination.sql`.
  Keep autocommit on because `CREATE INDEX CONCURRENTLY` runs outside a
  transaction block. Run one migration process at a time. Check
  `pg_index.indisvalid` for `public.idx_auction_created_id` after a failed or
  canceled build. If an invalid index remains, run the rollback script before
  retrying the migration.
- Use `KRONYKA_GENERATE_DDL=false` on migration-managed deployments. This also
  works with Compose. H2 tests and AOT training keep the default Exposed setup.
  For existing application deployments, the index is additive and optional until
  the migration is applied.
- Remove only the added index with
  `psql -X -v ON_ERROR_STOP=1 -f db/rollback/002_auction_pagination.sql`.
  The old binary is compatible with the migrated database. No rows or columns
  need to be rolled back.

## Contracts for Phase 2

- The 12 REST operations, response codes and error messages, snake_case properties,
  central JWT authentication, auction rules, and schema consumed by the application
  are compatible with V0. Auth exceptions now live in the domain and resolve to
  the existing error codes through controller advice.
- The scheduler still reads and settles a batch on a single instance, with the
  original eligibility predicate and transaction boundaries. Add PostgreSQL
  integration tests for commit/reveal/cancel races and settlement coordination in
  the next stage. The Dutch race scenario already verifies one persisted winner.
- Keep the original Vickrey settlement oracle as the comparator for candidate SQL
  changes. The bid ordering issue at exact timestamp ties remains unresolved.
- Use [Results](RESULTS.md) for observed regression and performance evidence and
  [the shared protocol](../BENCHMARK_PROTOCOL.md) to reproduce the datasets and raw
  artifacts. Historical README latency values came from the legacy workload.
