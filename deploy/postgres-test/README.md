# PostgreSQL race/concurrency suite

The tests under `src/test/kotlin/example/kronyka/integration/postgres/` check the auction write path
against a real PostgreSQL 18 database with independent connections and committed data. They are
part of the Phase 2 reliability work (B01) and are **skipped** unless `KRONYKA_PG_TEST_URL` is set,
so `./gradlew test` on its own still runs only the fast H2 suite.

## Requirements

- Docker (Docker Desktop on Windows/macOS).
- JDK 25, as for the rest of the project.

## Run

```bash
# 1. Start disposable PostgreSQL and Redis (ports 55432 and 56379 on loopback)
docker compose -f deploy/postgres-test/compose.yaml up -d --wait

# 2. Run the suite
C02_REDIS_PORT=56379 KRONYKA_PG_TEST_URL=jdbc:postgresql://localhost:55432/kronyka_test \
  ./gradlew test --tests 'example.kronyka.integration.postgres.*'

# 3. Optional: write an evidence file from the reports
python deploy/postgres-test/collect_evidence.py docs/phase2/02-reliability/evidence/<name>.txt "<commit/tag and environment>"

# 4. Stop and discard the database
docker compose -f deploy/postgres-test/compose.yaml down
```

On Windows PowerShell:

```powershell
docker compose -f deploy/postgres-test/compose.yaml up -d --wait
$env:KRONYKA_PG_TEST_URL = 'jdbc:postgresql://localhost:55432/kronyka_test'
$env:C02_REDIS_PORT = '56379'
.\gradlew.bat test --tests 'example.kronyka.integration.postgres.*'
Remove-Item Env:KRONYKA_PG_TEST_URL
Remove-Item Env:C02_REDIS_PORT
docker compose -f deploy/postgres-test/compose.yaml down
```

Optional variables: `KRONYKA_PG_TEST_PORT` (host port, default `55432`), `KRONYKA_PG_TEST_USER` /
`KRONYKA_PG_TEST_PASSWORD` (default `kronyka_test`), `KRONYKA_PG_TEST_BUYERS` (buyers in the Dutch
contention test, default `100`; set `1000` for the large B05 case), `KRONYKA_PG_RACE_ITERATIONS`
(iterations of the free-running commit-vs-cancel race, default `200`).

## CI

The `postgres-race-suite` job in `.github/workflows/ci.yml` runs the same suite on every push and pull
request with PostgreSQL and Redis 7.4.2. Set `C02_REDIS_PORT` for the committed cache tests locally
as well. If overriding the port, export it before starting Compose. The job writes the
`collect_evidence.py` summary to the job summary and fails if any run is skipped, so a suite that silently
did not run cannot pass.

## Safety

The suite creates tables and deletes every row of `users`, `auction` and `vickreybid` before each test.
Never point it at a shared or real database. Two checks protect against mistakes:

- Before Spring starts (so before any table is created), `PostgresTestDatabaseGuard` refuses a
  `KRONYKA_PG_TEST_URL` whose database name does not end with `_test`, or whose host is not a loopback
  address (set `KRONYKA_PG_TEST_ALLOW_REMOTE=true` only for a disposable remote test database).
- The datasource is set from `KRONYKA_PG_TEST_*` as inlined test properties, which take precedence over
  `SPRING_DATASOURCE_*` environment variables; the connected database name is checked again before wiping.

The suite also installs a trigger and a `race_terminal_write` table in the test database (see below).

## How the races are produced

Each racing operation runs on its own thread, connection and transaction and calls the application's
own Spring beans (`AuctionOperations`). The repositories are wrapped by `@Primary` test decorators that
fire pause hooks bound to the calling thread only. Until the shared transactional boundary is wired
(B02), HTTP writes run in one Spring transaction, like the `@Transactional` controller methods, and
settlement runs without an outer transaction, like `VickreySettlementScheduler`.

A test pauses one operation at a chosen point, runs the competing operation, and then lets the first
one continue. Pause points are right after a repository read (the row is locked by then if the read
locks it) or right after a write that is not committed yet. The second kind matters: a partial fix that
only checks again before writing, without a lock, passes a read-pause test but fails a write-pause test.
A forced schedule is replayed identically on every repetition, so repetitions show stability, not other
schedules. Other schedules come from the free-running tests (all operations start at once, many
iterations, no pause). If a fixed implementation makes the competing operation wait on a lock, the test
releases the pause after 3 seconds; a pause released by its own 5-second timeout is reported as a harness
error. Deadline scenarios wait on the database clock, which is the clock deadlines are judged by.

Outcomes are judged from the database: a trigger records every committed write of a terminal status
(`SETTLED`, `CANCELLED`, `SOLD`) in `race_terminal_write`, so "settled exactly once" is checked as one
committed write, whatever the losing worker returned.

There is no enclosing test transaction; assertions read committed state.

## Expected results

Before the B02/B03 fixes, the Vickrey scenarios fail on purpose: each FAILED run is an assertion failure
(an invariant violation) and is the before-fix evidence (see `docs/phase2/02-reliability/RESULTS.md`).
`collect_evidence.py` reports runs that never reached their assertions separately as ERROR. The Dutch
scenarios and "commitments of different bidders do not wait for each other" pass. After the fixes,
every scenario must pass.
