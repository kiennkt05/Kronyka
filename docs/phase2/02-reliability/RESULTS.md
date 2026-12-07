# Phase 2 / Stage 2 (V2 reliability) — results

> Status: **draft**. This file currently holds the before-fix evidence collected on V0. It will be
> extended with the V1 rerun, the after-fix results and the V1/V2 benchmark results.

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
A failed run below is a reproduced violation, not a harness error.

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
- All Vickrey races above are reproduced deterministically (pause points), every run.

## 2. V1 rerun

Pending: rerun the same suite on a clean `phase2-v1` before applying fixes, record the V1 SHA and
compare with section 1. A race that no longer reproduces on V1 is recorded as such.

## 3. After-fix results

Pending (B02/B03).

## 4. Benchmarks (V1, V2-single, V2-dual)

Pending (B06), following `docs/phase2/BENCHMARK_PROTOCOL.md` from Member 1.
