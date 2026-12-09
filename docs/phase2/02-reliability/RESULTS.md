# Phase 2 / Stage 2 (V2 reliability) — results

> Status: **draft**. This file holds the before-fix evidence collected on V0 and its rerun on V1.
> It will be extended with the after-fix results and the V1/V2 benchmark results.

## 1. Before-fix race evidence on V0

| Item | Value |
|---|---|
| Application code | `v0.0.3` (`12b4314157a22f0b18f1a0931a61eac363e23cce`), unmodified |
| Test code | branch `phase2/02-reliability`, `src/test/kotlin/example/kronyka/integration/postgres/` |
| Database | PostgreSQL 18.7, `postgres:18.7-alpine@sha256:0115267a…7e71` (`deploy/postgres-test/compose.yaml`) |
| Effective isolation level | `read committed` (recorded by `PostgresEnvironmentTest`) |
| Runtime | Temurin JDK 25.0.5.1+2, Gradle 9.8.0, Windows 11 with Docker Desktop 29.8.0 |
| Raw output | [`evidence/v0-postgres-race-run.txt`](evidence/v0-postgres-race-run.txt) |
| Date | 2026-12-08 |

How to reproduce: see [`deploy/postgres-test/README.md`](../../../deploy/postgres-test/README.md).
Each operation runs in its own connection and transaction, wired like V0 production code
(controller-style transaction for HTTP writes, no outer transaction for the settlement scheduler).
A failed run below is an assertion failure (the invariant was violated). The original evidence script
did not separate assertion failures from harness errors; the raw reports show no errors in these runs.

| # | Scenario (schedule) | Expected | Actual on V0 | Runs failed |
|---|---|---|---|---|
| 1 | Cancel reads 0 commitments and pauses; a first commit is accepted; cancel continues | Cancel and commit not both accepted | Both accepted; auction `CANCELLED` with 1 stored bid | 5 / 5 |
| 2 | Commit passes its phase check and pauses; cancel is accepted; commit continues | Same as 1 | Both accepted; auction `CANCELLED` with 1 stored bid | 5 / 5 |
| 3 | Two first commits by one bidder; A reads "no bid" and pauses; B commits; A continues | One row; each response reports the stored bid id and creation time | One row, but A's response reports a bid id and creation time that were never stored | 5 / 5 |
| 4 | Recommit passes the commit-phase check and pauses; commit deadline passes; reveal of the old commitment is accepted; recommit continues | Recommit and reveal not both accepted; an accepted reveal stays stored | Both accepted; the recommit overwrites the revealed bid (stored bid no longer revealed, new hash) | 3 / 3 |
| 5 | Reveal passes the reveal-phase check and pauses; reveal deadline passes; scheduler settles; reveal continues | An accepted reveal is included in settlement | Reveal accepted and stored as revealed, but settlement already chose another winner (the highest bid lost; price fell to the reserve price) | 3 / 3 |
| 6 | Cancel of an expired auction with no bids pauses after its count; scheduler settles; cancel continues | Exactly one of cancel/settle accepted | Both accepted; final state `CANCELLED` overwrites `SETTLED` | 5 / 5 |
| 7 | Scheduler settlement pauses after reading revealed bids; cancel is accepted; settlement continues | Same as 6 | Both accepted; final state `SETTLED` overwrites `CANCELLED` | 5 / 5 |
| 8 | Worker 1 reads the auction and pauses; worker 2 settles; worker 1 continues | Exactly one committed settlement | Both workers report success (2 transitions); `version` stays 0 | 5 / 5 |
| 9 | Four workers settle the same auction at once | Exactly one committed settlement | All four report success | 5 / 5 |
| 10 | 100 buyers buy one Dutch auction at once | Exactly one purchase; others are expected conflicts | 1 purchase, 99 × `409 DutchPurchaseConflictException`; `version` 1 | 0 / 3 |
| 11 | Dutch purchase and cancel, both orders, paused and free-running | Exactly one legal terminal outcome | Always exactly one; final state consistent | 0 / 16 |

### Observations for the team

- The Dutch optimistic lock holds on PostgreSQL under contention, as expected.
- In a Dutch buy/cancel race the losing **buyer** receives `409`, but the losing **seller** receives
  `400 INVALID_AUCTION_STATE` with the message "Dutch auction has already been purchased or modified",
  although the cause is the same concurrent modification. This relates to the open question on the
  documented 400/409 contract (`AGENTS.md` vs OpenAPI) and is recorded, not changed.
- Vickrey writes never change `auction.version`; it stays 0 after settlement and cancellation.
- All Vickrey races above are reproduced in every run. The schedule is forced by pause points, so
  repetitions replay the same interleaving: they show stability, not coverage of other schedules.

## 2. V1 rerun (before fixes)

### V1 intake check (2026-12-08)

| Check | Result |
|---|---|
| V1 commit | `64f0d0a` on `main` (merge of PR #1, `phase2/01-foundation`). Tag `phase2-v1` not created yet |
| Regression | `./gradlew test bootJar`: 190 tests, 185 passed, 5 skipped, 0 failed (matches Member 1's RESULTS.md) |
| CI | GitHub Actions `CI` green on `64f0d0a` |
| Compose start | healthy; `/v3/api-docs` lists the same 12 API operations |
| Migrations | `001_baseline.sql` + `002_auction_pagination.sql` on an empty database give the schema that Exposed generates plus `idx_auction_created_id` only; the rollback script restores the Exposed schema exactly |
| Measured commits | the SHAs quoted in Member 1's results (`502da0b`, `ab2d64b`) were rewritten to change the author e-mail; their file trees are identical to `dc508ba` and `94c9be3`, and no application file changed after them |
| Merge into this branch | `4718804` (no conflicts; 217 tests, 197 passed, 20 skipped, 0 failed) |
| Not reproduced | the k6/Kaggle benchmark runs (not rerun here) |

### Race suite on clean V1 (2026-12-09)

| Item | Value |
|---|---|
| Application code | `64f0d0a` (V1), unmodified: a detached checkout of `main` with only the race tests, their profile and `deploy/postgres-test/` added |
| Test code | `src/test/kotlin/example/kronyka/integration/postgres/` from this branch at `4718804`, without `DatabaseClockPostgresTest` (it tests draft code that V1 does not contain) |
| Database and runtime | same as section 1 |
| Raw output | [`evidence/v1-postgres-race-run.txt`](evidence/v1-postgres-race-run.txt) |

Result: **every race of section 1 reproduces on V1 in the same way.**

- Scenarios 1–9 fail in every run (41 of 41 runs), with the same assertion messages and the same
  recorded final states as on V0, after normalizing generated IDs and timestamps.
- Scenarios 10–11 (Dutch) pass in every run (19 of 19).
- The only difference is the free-running Dutch buy/cancel race, where either operation may win by
  design: cancel won 6 times and buy 4 times on V1 (7 and 3 on V0). Each run still has exactly one
  legal outcome.

This matches the scope of V1: Member 1 changed authentication error mapping, configuration profiles,
the benchmark tooling, CI and an additive pagination index, and did not change any auction write path,
repository or the settlement scheduler. No race was fixed or introduced by V1, so section 1 is the
before-fix baseline for V2.

## 3. After-fix results

Pending (B02/B03).

## 4. Benchmarks (V1, V2-single, V2-dual)

Pending (B06), following `docs/phase2/BENCHMARK_PROTOCOL.md` from Member 1.
