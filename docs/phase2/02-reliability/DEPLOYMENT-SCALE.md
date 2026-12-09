# Two-instance deployment (B04)

> Status: **draft**, tested locally (see [`evidence/b04-scale-smoke.txt`](evidence/b04-scale-smoke.txt)).
> Resource limits still have to be calibrated against `docs/phase2/BENCHMARK_PROTOCOL.md`.

```mermaid
flowchart TD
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
docker compose -p kronyka-scale down              # add -v to also delete the database volume
```

The one-instance setup still starts with `docker compose up -d --build`.

## What the overlay changes

| Topic | Single instance (`compose.yaml`) | Two instances (overlay) |
|---|---|---|
| Entry point | `app` on host port 8080 | Nginx on `KRONYKA_GATEWAY_PORT` (default 8080); apps and database have no host port |
| Container names | fixed (`kronyka-app`, `kronyka-postgres`) | removed, so the project can run next to other Compose projects |
| Secrets | defaults in the file | `JWT_SECRET` and `POSTGRES_PASSWORD` are required; startup fails without them |
| Connection pool | Hikari default (10) | `KRONYKA_POOL_SIZE_PER_INSTANCE` (default 5) per instance, same total of 10 |
| CPU / memory | unlimited | `KRONYKA_APP_CPUS` / `KRONYKA_APP_MEMORY` per instance, `KRONYKA_GATEWAY_CPUS` / `KRONYKA_GATEWAY_MEMORY` for Nginx |
| Settlement | scheduler on | scheduler on both instances (`KRONYKA_APP2_SETTLEMENT_ENABLED=false` for a dedicated worker) |
| Schema creation | at startup | `app-2` starts only after `app` is healthy, so tables are created by one instance |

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

- Nginx marks an instance as failed after 2 errors and skips it for 10 s (passive health checks).
- A request that cannot reach an instance, or gets 502/503/504, is retried once on the other instance.
- Nginx never re-sends a POST that already reached an instance, so a write is not executed twice by the
  proxy; such a request returns an error to the client instead.
- Responses carry `X-Kronyka-Upstream` (the instance address) for tests and diagnostics.

## Resource budget for benchmarks

Comparisons with V1 must use the same total CPU and memory. Example: if the V1 run gave the application
2 CPUs and 2 GiB, run V2-dual with `KRONYKA_APP_CPUS=1.0` and `KRONYKA_APP_MEMORY=1g`, and count the
Nginx allowance in the total. The final values come from `BENCHMARK_PROTOCOL.md` (Member 1). How the
official benchmark environment runs this topology (Kaggle without Docker) is an open team question.

## Open items

- Replace the "start app-2 after app" schema step with the team's controlled migration step once a
  migration tool is chosen; the same applies to the H2-based AOT training in `Containerfile`.
- Switch to coordinated workers on both instances after the B03 fix, then update this page.
- Calibrate resource limits and pool sizes from the benchmark protocol.
