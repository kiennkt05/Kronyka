# V2 handoff to Member 3

> Status: **complete except the release tags**, which are set after review. Member 3 must be able to
> start from this file without an oral handover.

## Release

- V2 tag / commit: *pending* (`phase2-v2`)
- Base: V1 `64f0d0a` (`origin/main`); *pending* tag `phase2-v1`

## Build, test, start

```bash
./gradlew test          # H2 suite (PostgreSQL suite skipped)
./gradlew bootJar

# PostgreSQL race suite (see deploy/postgres-test/README.md)
docker compose -f deploy/postgres-test/compose.yaml up -d --wait
KRONYKA_PG_TEST_URL=jdbc:postgresql://localhost:55432/kronyka_test ./gradlew test --tests 'example.kronyka.integration.postgres.*'

# Two instances behind Nginx (see DEPLOYMENT-SCALE.md); JWT_SECRET and POSTGRES_PASSWORD required
docker compose -f compose.yaml -f compose.scale.yaml -p kronyka-scale up -d --build --wait
bash deploy/scale-test/failover-check.sh
```

On Windows PowerShell use `.\gradlew.bat`; set variables with `$env:NAME = 'value'`.

## Configuration and worker mode

| Setting | Value | Notes |
|---|---|---|
| Settlement worker | every instance (`KRONYKA_APP2_SETTLEMENT_ENABLED`, default `true`) | duplicates are counted no-ops; `false` restores the dedicated-worker mode |
| Settlement metrics | `kronyka.settlement.*` (backlog, oldest age, attempts by outcome, retries, lag) | `benchmark` profile: `/actuator/metrics` on 127.0.0.1:9091 inside each container, bearer token required |
| Pool per instance | `KRONYKA_POOL_SIZE_PER_INSTANCE` (default 5) | keep the total equal to the single-instance budget |
| Resource limits | `KRONYKA_APP_CPUS` (1.0), `KRONYKA_APP_MEMORY` (768m), heap `KRONYKA_APP_HEAP_MIN/MAX` (128m/512m), G1 | half of the V1 benchmark budget per instance; see DEPLOYMENT-SCALE.md |
| Spring profile | `SPRING_PROFILES_ACTIVE` (default none) | `benchmark` supported; health checks try 8080, then 9091 |
| Health contract | `/actuator/health/readiness` per instance; `/gateway-health` on Nginx | apps and database have no host port |
| Secrets | `JWT_SECRET`, `POSTGRES_PASSWORD` | same value on every instance, never committed |

Redis must be added in a separate overlay file (Member 3), not in `compose.scale.yaml`.

## Migrations

V1 convention: plain SQL in `db/migrations`, applied with psql. In the two-instance deployment the
one-shot `migrate` service (`deploy/scale/apply-migrations.sh`) applies what is missing before either
instance starts, and both instances run with `KRONYKA_GENERATE_DDL=false`. A new migration needs its own
check in that script (DEPLOYMENT-SCALE.md, "Schema step"). Redis needs no migration.

V2 adds no migration and changes no table: rolling back to V1 means redeploying the V1 JAR as a single
instance on the same database. V1's own index rollback is `db/rollback/002`.

## Notification integration

See [NOTIFICATION-CONTRACT.md](NOTIFICATION-CONTRACT.md), agreed with Member 3 on 2026-12-10: payload
`auctionId` + `changeType`, six change types, coverage of HTTP and scheduler writes, after-commit timing
on the calling thread, best-effort delivery without retry (failures logged and counted in
`kronyka.auction.change.publish.failures`), and the time-based changes that never produce a notification.
Every write already goes through it; the cache invalidator replaces the `auctionChangePublisher` bean in
`AuctionUseCaseConfig`.

## Known limitations

- PostgreSQL is a single point of failure; two application instances are not full high availability.
- Settlement workers on every instance select the same oldest due auctions, so the second worker mostly
  waits on row locks and records no-ops; `SKIP LOCKED` claims are deferred until measurements need them.
- Dedicated-worker fallback (`KRONYKA_APP2_SETTLEMENT_ENABLED=false`): no automatic settlement failover.
- Notifications are best-effort and can be lost on a crash between commit and publication.
- A POST in flight on an instance that dies returns 502 (Nginx does not resend it); the client does not
  know whether it was applied.
- A restarted instance is healthy after about 14 s and receives traffic again 14–25 s after its start
  (Nginx re-resolution and passive health, 10 s each). A container stopped with `docker kill` is not
  restarted by Docker; a crashed process is.
- Nginx balances by least connections, so a cold, restarted instance gets less traffic while its JIT warms
  up; with round robin it was overloaded at 300 requests/s (RESULTS.md, B05 finding 1).

## Results

- Before-fix race evidence on V0: [RESULTS.md](RESULTS.md), [evidence/](evidence/)
- V1 intake rerun and after-fix race suite: [RESULTS.md](RESULTS.md), sections 1–3
- Benchmark V1 / V2-single / V2-dual on Kaggle (B06): [RESULTS.md](RESULTS.md), section 4, and
  [evidence/b06-kaggle-benchmark.txt](evidence/b06-kaggle-benchmark.txt). Rerun with
  `src/test/k6/run_kaggle_v2.sh` (versions via `BENCHMARK_VERSIONS`) and summarise with
  `python3 src/test/k6/profile/compare_versions.py <extracted archive>`.
- Starting point for Member 3: on one 4-vCPU machine V2-dual has 6–26 % less throughput than one instance
  and PostgreSQL uses more CPU than the applications from 100 VUs on, so the cache layer is measured
  against these V2 numbers from the same kind of session.
