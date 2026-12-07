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
# 1. Start the disposable database (tmpfs, port 55432 on localhost only)
docker compose -f deploy/postgres-test/compose.yaml up -d --wait

# 2. Run the suite
KRONYKA_PG_TEST_URL=jdbc:postgresql://localhost:55432/kronyka_test \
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
.\gradlew.bat test --tests 'example.kronyka.integration.postgres.*'
Remove-Item Env:KRONYKA_PG_TEST_URL
docker compose -f deploy/postgres-test/compose.yaml down
```

Optional variables: `KRONYKA_PG_TEST_PORT` (host port, default `55432`), `KRONYKA_PG_TEST_USER` /
`KRONYKA_PG_TEST_PASSWORD` (default `kronyka_test`), `KRONYKA_PG_TEST_BUYERS` (buyers in the Dutch
contention test, default `100`; set `1000` for the large B05 case).

## Safety

The suite deletes every row of `users`, `auction` and `vickrey_bid` before each test. It refuses to
run unless the connected database name ends with `_test`. Never point it at a shared or real database.

## How the races are produced

Each racing operation runs on its own thread, connection and transaction, wired like V0 production
code (`AuctionOperations`): HTTP writes run in one Spring transaction, like the `@Transactional`
controller methods, and settlement runs without an outer transaction, like `VickreySettlementScheduler`.

A test pauses one operation at a chosen point (right after a repository read) through a hooked
repository, runs the competing operation, and then lets the first one continue. This produces the
same interleaving on every run instead of relying on sleeps or luck. If a fixed implementation makes
the competing operation wait on a lock, the pause ends after 5 seconds, so the test cannot deadlock.
Two scenarios (recommit vs reveal, reveal vs settlement) also wait for a real deadline 1.5 s after setup.

There is no enclosing test transaction; assertions read committed state.

## Expected results

At V0, the Vickrey scenarios fail on purpose: each failure is a reproduced invariant violation and is
the before-fix evidence (see `docs/phase2/02-reliability/RESULTS.md`). The Dutch scenarios pass. After
the B02/B03 fixes, every scenario must pass.
