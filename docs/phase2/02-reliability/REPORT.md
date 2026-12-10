# Phase 2 / Stage 2 (V2) — Transaction and multi-instance reliability: report

> Status: **draft**. Records the work done before V1 (independent of the other workstreams) and what
> remains. Final numbers and conclusions come after integration with V1.

## 1. Scope

Make auction writes safe under concurrency and across two application instances, without changing the
12 REST endpoints, the auction rules, `Long` money or domain purity. Provide Member 3 with a
committed-change notification for cache invalidation. Plan: `B01`–`B06`.

## 2. Status

| Task | Done before V1 | Remaining (needs V1 or team input) |
|---|---|---|
| B01 PostgreSQL tests | Disposable PostgreSQL 18.7 suite, 9 Vickrey + Dutch race scenarios, before-fix evidence on V0; V1 intake check, merge of V1 (`64f0d0a`) and rerun on clean V1: all races reproduce unchanged | Run the PostgreSQL suite in CI once it passes after the B02/B03 fixes (CI patch to Member 1, who owns CI); re-merge if `phase2-v1` is tagged on a different commit |
| B02 Transaction boundary | Race suite reworked after an independent review; row locks (`FOR SHARE` / `FOR UPDATE`), database-clock deadlines after the lock, stored-bid read-back, controller and scheduler wired through `AuctionUseCases`; race suite 68/68 pass | Notification contract renames after Member 3 confirms (B06) |
| B03 Settlement | Idempotent settlement (`SettlementAttempt`: settled or a counted no-op), due auctions selected with the database clock, deterministic tie-break, `kronyka.settlement.*` metrics, scheduler on every instance; 3 concurrent scheduler instances: each of 20 auctions settled once, 0 errors | Two-instance scale smoke not rerun since B03; backlog/lag measured under load in B05 |
| B04 Two instances | `compose.scale.yaml`, Nginx; one-shot migration step with the V1 SQL files (schema creation off on both instances), health check that also works in the `benchmark` profile, per-instance budget = half of the V1 benchmark budget (heap 512m, pool 5, G1 pinned); failover on both instances, stop and kill, default and benchmark profiles: 0 errors, recovery about 13 s | Kaggle start of V2-dual (team, B06); load and worker crash (B05) |
| B05 Verification | Every work-plan scenario verified: PostgreSQL suite plus `SettlementWorkerCrashTest` (worker killed inside its transaction) and 1000 Dutch buyers; through Nginx with k6: 100/1000 buyers, one instance killed or stopped at 100 and 300 requests/s, a settlement worker killed while 3000 auctions drain; full regression (284 tests) and OpenAPI identical to V1. Fix found: `least_conn` balancing (a rejoining cold instance was overloaded under round robin) | V1/V2 benchmark (B06) |
| B06 Benchmark and handoff | Notification publisher, contract draft, ADR drafts | Benchmarks V1/V2-single/V2-dual, final handoff, `phase2-v2` tag |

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

1. Documented status for a Dutch purchase on a non-active auction: `AGENTS.md` says 409, OpenAPI and code
   say 400 (only `SOLD` gives 409). The race suite also shows a losing seller gets 400 for a concurrent change.
2. ~~Whether Vickrey writes increment `auction.version`~~: not needed. The notification contract agreed with
   Member 3 carries no revision (NOTIFICATION-CONTRACT.md), so `auction.version` stays the Dutch optimistic lock.
3. How the official benchmark runs the two-instance topology on Kaggle, where Docker is not available.
4. Who reruns V1 for the V1/V2 comparison (team plan: Member 1; work plan: Member 2).
5. ~~Migration tool and the controlled migration step~~: settled by V1 (plain SQL with psql); the
   two-instance deployment applies it in a one-shot step (B04).

## 6. Limitations (current)

- Nothing in this report is a benchmark result yet.
- The two-instance deployment shares one PostgreSQL: the database remains a single point of failure.
- Dedicated-worker mode has no automatic settlement failover.
- A POST in flight on an instance that dies returns 502 and its outcome is unknown to the client (B05).
- A restarted instance needs 14–25 s until it serves again; a `docker kill`ed one is not restarted by
  Docker (B05). Settlement workers on both instances duplicate work on the same auctions (B05: a
  3000-auction burst drains in 17–20 s).
