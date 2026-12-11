# Phase 2 / Stage 2 (V2) — Transaction and multi-instance reliability: report

> Status: **B01–B06 done on V1 (`64f0d0a`)**, benchmark included. Remaining: Member 1's review of the CI
> job, the `phase2-v2` tag and the open team questions (section 5).

## 1. Scope

Make auction writes safe under concurrency and across two application instances, without changing the
12 REST endpoints, the auction rules, `Long` money or domain purity. Provide Member 3 with a
committed-change notification for cache invalidation. Plan: `B01`–`B06`.

## 2. Status

| Task | Done before V1 | Remaining (needs V1 or team input) |
|---|---|---|
| B01 PostgreSQL tests | Disposable PostgreSQL 18.7 suite, 9 Vickrey + Dutch race scenarios, before-fix evidence on V0; V1 intake check, merge of V1 (`64f0d0a`) and rerun on clean V1: all races reproduce unchanged | CI job for the PostgreSQL suite added (`8cfc74c`), to be reviewed by Member 1, who owns CI; re-merge if `phase2-v1` is tagged on a different commit |
| B02 Transaction boundary | Race suite reworked after an independent review; row locks (`FOR SHARE` / `FOR UPDATE`), database-clock deadlines after the lock, stored-bid read-back, controller and scheduler wired through `AuctionUseCases`; race suite 68/68 pass | — (contract renames done in B06) |
| B03 Settlement | Idempotent settlement (`SettlementAttempt`: settled or a counted no-op), due auctions selected with the database clock, deterministic tie-break, `kronyka.settlement.*` metrics, scheduler on every instance; 3 concurrent scheduler instances: each of 20 auctions settled once, 0 errors | — (rerun in B04 and B05) |
| B04 Two instances | `compose.scale.yaml`, Nginx; one-shot migration step with the V1 SQL files (schema creation off on both instances), health check that also works in the `benchmark` profile, per-instance budget = half of the V1 benchmark budget (heap 512m, pool 5, G1 pinned); failover on both instances, stop and kill, default and benchmark profiles: 0 errors, recovery about 13 s | — (Kaggle start in `run_kaggle_v2.sh`, B06) |
| B05 Verification | Every work-plan scenario verified: PostgreSQL suite plus `SettlementWorkerCrashTest` (worker killed inside its transaction) and 1000 Dutch buyers; through Nginx with k6: 100/1000 buyers, one instance killed or stopped at 100 and 300 requests/s, a settlement worker killed while 3000 auctions drain; full regression (284 tests) and OpenAPI identical to V1. Fix found: `least_conn` balancing (a rejoining cold instance was overloaded under round robin) | — |
| B06 Benchmark and handoff | Notification payload aligned with the contract agreed with Member 3 (`0959ee9`); Kaggle runner for V1, V2-single and V2-dual, V2-dual as two JARs behind Nginx; benchmark, 3 rounds, 99 runs: no 5xx or deadlock, Dutch and Vickrey invariants held in every run, V2-single not slower than V1, V2-dual settlement lag P95 −59 % (section 7) | `phase2-v2` tag after review |

## 3. Findings at V0

All Vickrey invariants targeted by the race suite are violated on PostgreSQL in every run (forced schedules); the Dutch
optimistic lock holds (100 concurrent buyers: exactly one purchase, 99 expected 409 conflicts). Details,
schedules and raw output: [RESULTS.md](RESULTS.md).

Root causes:

1. Check-then-act without locks: each Vickrey write reads state, decides, then writes; under `read committed`
   another transaction can change the state in between.
2. Settlement has no transaction and overwrites the whole auction row with a generic upsert; `version`
   never changes for Vickrey auctions, so nothing detects a concurrent change.
3. The bid response is built from the in-memory candidate, not from the stored row.

## 4. Design

### Current (V0) and target write path

```mermaid
flowchart LR
    subgraph V0
        H0[Controller @Transactional] --> S0[Domain services]
        W0[Scheduler, no transaction] --> S0
        S0 --> R0[Repositories: each call may commit alone]
    end
    subgraph Target V2
        H[Controller] --> U[AuctionUseCases]
        W[Scheduler] --> U
        U --> T[One transaction per write]
        T --> L[Lock auction row, re-read, re-check deadline with DB clock]
        L --> D[Pure domain rules]
        D --> P[(PostgreSQL)]
        T -. after commit .-> N[AuctionChangePublisher]
    end
```

### Example: commit versus cancel, target behaviour

```mermaid
sequenceDiagram
    participant C as Commit (bidder)
    participant DB as PostgreSQL
    participant X as Cancel (seller)
    C->>DB: SELECT auction FOR SHARE
    X->>DB: SELECT auction FOR UPDATE (waits)
    C->>DB: check phase (DB clock), insert bid, COMMIT
    DB-->>X: lock granted
    X->>DB: re-read: 1 commitment, reject (409)
```

Decisions and alternatives: [ADR-003](../adr/ADR-003-transaction-boundary.md) (boundary, locks, clock) and
[ADR-004](../adr/ADR-004-settlement-coordination.md) (settlement workers). Deployment:
[DEPLOYMENT-SCALE.md](DEPLOYMENT-SCALE.md). Notification: [NOTIFICATION-CONTRACT.md](NOTIFICATION-CONTRACT.md).

## 5. Open team questions

1. ~~Documented status for a Dutch purchase on a non-active auction~~: decided to keep the code and OpenAPI
   (409 only for `SOLD` or a lost version check, 400 for other non-buyable states, 400 for a seller who loses
   a cancel race) and to correct `AGENTS.md`, so the API does not change in V2.
2. ~~Whether Vickrey writes increment `auction.version`~~: not needed. The notification contract agreed with
   Member 3 carries no revision (NOTIFICATION-CONTRACT.md), so `auction.version` stays the Dutch optimistic lock.
3. ~~How the official benchmark runs the two-instance topology on Kaggle~~: `src/test/k6/run_kaggle_v2.sh`
   starts two JARs and conda-forge Nginx with the `deploy/nginx/nginx.conf` rules on loopback (B06); the team
   can confirm it as the official method.
4. ~~Who reruns V1 for the V1/V2 comparison~~: done in B06; V1 ran in the same notebook session as V2.
5. ~~Migration tool and the controlled migration step~~: settled by V1 (plain SQL with psql); the
   two-instance deployment applies it in a one-shot step (B04).

## 6. Limitations (current)

- One Kaggle session with 4 vCPUs shared by k6, the applications and PostgreSQL. V2-dual on one machine
  shows the cost of two JVMs and Nginx, not scaling over more machines (RESULTS.md, section 4).
- The two-instance deployment shares one PostgreSQL: the database remains a single point of failure.
- Dedicated-worker mode has no automatic settlement failover.
- A POST in flight on an instance that dies returns 502 and its outcome is unknown to the client (B05).
- A restarted instance needs 14–25 s until it serves again; a `docker kill`ed one is not restarted by
  Docker (B05). Settlement workers on both instances duplicate work on the same auctions (B05: a
  3000-auction burst drains in 17–20 s).

## 7. Benchmark (B06)

Kaggle, one session, three rounds of the protocol workload matrix per version (99 runs, same 4 vCPUs).
Details, tables and spreads: [RESULTS.md](RESULTS.md), section 4.

- Correctness held under load in every version: no 5xx, no deadlock, one Dutch sale per race, all 60
  Vickrey auctions settled correctly. The only threshold breaches (4 runs) were 1–3 client timeouts at
  1000 VUs, spread over all three versions.
- V2-single against V1, same budget: equal within the spread at most points and ahead at 500 VUs
  (P95 −11 %), in the spike (−7 %) and in write-heavy (−7 %). The row locks added in B02 cost nothing
  measurable.
- V2-dual against V1 on the same machine: 6–26 % fewer operations per second in closed-loop mixed and
  write loads (two JVMs and Nginx share the cores with PostgreSQL and k6), shorter P99 at 1000 VUs and in the
  spike (−8 %), and Vickrey settlement lag P95 3.9 s against 9.4 s. Its purpose is availability (B05),
  not throughput on one machine.
