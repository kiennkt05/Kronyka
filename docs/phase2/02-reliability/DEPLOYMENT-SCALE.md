# Two-instance deployment (B04)

> Status: reworked on V1 + B02 + B03 and tested locally, default and `benchmark` profiles
> ([`evidence/b04-v1-scale-smoke.txt`](evidence/b04-v1-scale-smoke.txt); the V0 draft run is in
> [`evidence/b04-scale-smoke.txt`](evidence/b04-scale-smoke.txt)). Not a benchmark: no load was applied.

```mermaid
flowchart TD
    M[migrate<br/>one-shot: db/migrations via psql] --> A1
    M --> A2
    C[Client / k6] --> N[Nginx gateway<br/>only exposed port]
    N --> A1[app<br/>serves requests + settlement scheduler]
    N --> A2[app-2<br/>serves requests + settlement scheduler]
    A1 --> PG[(Shared PostgreSQL 18)]
    A2 --> PG
```

The development setup in `compose.yaml` is unchanged. `compose.scale.yaml` is an overlay on top of it.

## Start, check, stop

```bash
# Secrets: set them in the shell or in an untracked .env file (never commit them)
export JWT_SECRET='<at least 32 characters, identical for both instances>'
export POSTGRES_PASSWORD='<database password>'

docker compose -f compose.yaml -f compose.scale.yaml -p kronyka-scale up -d --build --wait
bash deploy/scale-test/failover-check.sh          # load spread, failover and recovery check
KRONYKA_FAILOVER_SERVICE=app KRONYKA_FAILOVER_MODE=kill bash deploy/scale-test/failover-check.sh

# Benchmark profile (actuator on 127.0.0.1:9091 inside each container, metrics need a bearer token)
SPRING_PROFILES_ACTIVE=benchmark docker compose -f compose.yaml -f compose.scale.yaml -p kronyka-scale up -d --wait
docker compose -p kronyka-scale down              # add -v to also delete the database volume
```

The one-instance setup still starts with `docker compose up -d --build`.

## What the overlay changes

| Topic | Single instance (`compose.yaml`) | Two instances (overlay) |
|---|---|---|
| Entry point | `app` on host port 8080 | Nginx on `KRONYKA_GATEWAY_PORT` (default 8080); apps and database have no host port |
| Container names | fixed (`kronyka-app`, `kronyka-postgres`) | removed, so the project can run next to other Compose projects |
| Secrets | defaults in the file | `JWT_SECRET` and `POSTGRES_PASSWORD` are required; startup fails without them |
| Connection pool | Hikari default (10) | `KRONYKA_POOL_SIZE_PER_INSTANCE` (default 5) per instance, same total of 10; also overrides `BENCHMARK_DB_POOL_SIZE` |
| CPU / memory | unlimited | per instance `KRONYKA_APP_CPUS` (1.0), `KRONYKA_APP_MEMORY` (768m); Nginx `KRONYKA_GATEWAY_CPUS` / `KRONYKA_GATEWAY_MEMORY` |
| JVM | image default: heap = 75 % of the container memory, collector chosen by the JVM | fixed heap `KRONYKA_APP_HEAP_MIN` / `KRONYKA_APP_HEAP_MAX` (128m / 512m) and G1 pinned |
| Spring profile | none | `SPRING_PROFILES_ACTIVE` passes through (default none); `benchmark` works |
| Health check | `/actuator/health` on 8080 | `/actuator/health/readiness` on 8080, then on 9091 (benchmark profile) |
| Settlement | scheduler on | scheduler on both instances (`KRONYKA_APP2_SETTLEMENT_ENABLED=false` for a dedicated worker) |
| Schema creation | Exposed at startup (`KRONYKA_GENERATE_DDL=true`) | one-shot `migrate` service applies `db/migrations` before the instances start; both instances run with `KRONYKA_GENERATE_DDL=false` and start in parallel |

## Schema step

`deploy/scale/apply-migrations.sh` runs in the `migrate` service (psql from `postgres:18-alpine`) once
PostgreSQL is healthy; `app` and `app-2` wait for it to exit successfully. It follows the V1 handoff
(`docs/phase2/01-foundation/HANDOFF.md`): plain SQL files, one migration process at a time.

- The migration files are not written to run twice, so the script applies each one only when what it
  creates is missing: `001_baseline` when `public.auction` does not exist (a V0 database created by
  Exposed already has the schema), `002_auction_pagination` when `idx_auction_created_id` does not exist.
- An invalid index left by a failed `CREATE INDEX CONCURRENTLY` stops the step with a message; remove it
  with `db/rollback/002_auction_pagination.sql` and start again.
- Every `up`, and every `docker compose start` of an instance, re-runs the step; it then only reads the
  catalog and changes nothing.
- A new migration file (003 and later) needs its own check in the script.
- The H2-based AOT training in `Containerfile` is unchanged: it keeps the default Exposed schema creation,
  and the trained cache starts without warnings with schema creation off, the fixed heap and G1.

## Worker mode shipped: scheduler on every instance (B03)

Before B03 only `app` ran the settlement scheduler, because concurrent workers settled the same auction
more than once (RESULTS.md section 1, scenarios 8 and 9). Since B03 both instances run it:

- Each auction is settled in its own short transaction with its row locked (`FOR UPDATE`); a worker that
  arrives second sees the stored state and records a no-op (`kronyka.settlement.attempts{outcome=already_settled}`).
- Verified by `SettlementWorkerRaceTest`: three scheduler instances started at the same moment on 20 due
  auctions write each settlement exactly once, with no errors (RESULTS.md section 3).
- Settlement continues while either instance is down. A worker that dies mid-settlement rolls back its
  transaction, releases the lock, and the auction stays due for the next run of either instance.

Trade-off: both workers select the same oldest due auctions, so the second one mostly waits on locks and
records no-ops. That costs lock waits, not correctness; `FOR UPDATE SKIP LOCKED` claims are deferred until
backlog measurements show the workers waiting on each other (ADR-004).

Dedicated-worker fallback: set `KRONYKA_APP2_SETTLEMENT_ENABLED=false`. Then there is no settlement
failover: if `app` is down, expired auctions wait until it restarts (`docker compose -p kronyka-scale start app`);
settlement then resumes with the oldest expired auctions first, no manual step needed.

## Gateway behaviour when an instance is down

- Requests go to the instance with the fewest active requests (`least_conn`). A restarted instance is slow
  until its JIT is warm, so it gets less traffic at first; with round robin it got half at once and fell
  behind at 300 requests/s (B05: 30 % timeouts for about 18 s, 0 with `least_conn`).
- Nginx marks an instance as failed after 2 errors and skips it for 10 s (passive health checks); it also
  re-resolves the instance names every 10 s. A restarted instance therefore receives traffic again 14–25 s
  after its start command (healthy after about 14 s).
- A request that cannot reach an instance, or gets 502/503/504, is retried once on the other instance.
- Nginx never re-sends a POST that already reached an instance, so a write is not executed twice by the
  proxy; such a request returns 502 to the client, which cannot tell whether it was applied (B05: 0–50
  per outage at 300 requests/s, none with a graceful stop).
- `restart: unless-stopped` restarts a crashed process but not a container stopped with `docker kill` or
  `docker stop`; start it again with `docker compose -p kronyka-scale start <service>`.
- Responses carry `X-Kronyka-Upstream` (the instance address) for tests and diagnostics.

## Resource budget for benchmarks

`BENCHMARK_PROTOCOL.md` asks for the same aggregate budget in every architecture. The V1 runs use one JVM
with `-Xms256m -Xmx1024m` and a pool of 10, so the defaults split that in two:

| Per instance | Default | Two instances together | Single instance (V1 protocol) |
|---|---|---|---|
| Heap | `-Xms128m -Xmx512m` | 256m / 1024m | `-Xms256m -Xmx1024m` |
| Pool | 5 | 10 | 10 |
| Container memory | 768m (heap + about 250 MiB outside the heap; about 200 MiB used after start) | 1.5 GiB | no container limit |
| CPU | 1.0 | 2.0 | the run's allocation |

For a V2-single / V2-dual pair in Docker, give the single instance the total (for example 2 CPUs) and each
dual instance half (`KRONYKA_APP_CPUS=1.0`), and count the Nginx allowance (0.25 CPU, 64 MiB) in the dual
total. G1 is pinned because with 1 CPU and less than 1792 MiB the JVM would choose the Serial collector,
while the single-instance runs use G1.

The official comparison runs on Kaggle without Docker, where this file does not apply.
`src/test/k6/run_kaggle_v2.sh` starts V2-dual there as two JARs on ports 18081/18082 with the same per-instance
budget, behind conda-forge Nginx 1.30.0 on 18080 with the `deploy/nginx/nginx.conf` rules on loopback
(B06; results in RESULTS.md, section 4).

## Open items

- Kaggle (no Docker): the team confirms `run_kaggle_v2.sh` as the official way to start V2-dual (B06).
- Concurrency and resilience checks: `deploy/scale-test/README.md`; results in RESULTS.md (B05).
