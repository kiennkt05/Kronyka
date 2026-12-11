# ADR-004: Settlement coordination across application instances

**Date**: 2026-12-08
**Status**: accepted, implemented in B03: steps 1, 2, 4 and 6 done (schedulers on every instance since the race suite passes); step 5 (`SKIP LOCKED`) not needed yet
**Deciders**: Member 2 (V2 reliability); to be reviewed by the team

## Context

`VickreySettlementScheduler` polls every 5 s for up to 50 expired, unsettled Vickrey auctions and settles
them one by one. At V0 a settlement reads the auction and its revealed bids, then overwrites the whole
auction row with a generic upsert; nothing stops another worker from doing the same. On PostgreSQL the
race suite shows two workers both reporting a successful settlement of the same auction (5/5 runs) and
four simultaneous workers all succeeding (5/5 runs); `version` never changes. With two application
instances (B04), each instance would run its own scheduler. Correctness has priority over settlement
throughput, and Redis is out of scope for this stage.

## Decision

1. **Each auction settles in its own short transaction** through `AuctionUseCases.settleVickreyAuction`:
   exclusive lock on the auction row, re-check that it is still non-terminal and past its deadline
   (database clock), compute the result from the revealed bids, write the terminal state.
2. **A duplicate attempt is a no-op**, recorded as such (not logged as a failure). Already-cancelled
   auctions are skipped the same way.
3. **Deployment mode until the fix is verified: one dedicated settlement worker** (`app` in
   `compose.scale.yaml`; `KRONYKA_AUCTION_SETTLEMENT_ENABLED=false` on other instances). No automatic
   settlement failover in this mode; settlement resumes when the worker restarts.
4. **After the fix passes the race suite, run schedulers on all instances.** Concurrent workers then
   serialize on the row lock, and duplicates are no-ops.
5. **Use `FOR UPDATE SKIP LOCKED` for candidate selection only if backlog measurements show workers
   waiting on each other**, keeping the lock until the settlement commits.
6. Metrics: backlog, successful transitions, duplicate/no-op attempts, errors, settlement lag (deadline
   to committed result), exposed through the observability setup from V1 (A03).

## Alternatives Considered

### ShedLock
- **Pros**: well known; prevents overlapping scheduler runs across instances.
- **Cons**: extra dependency and lock table; does not coordinate settlement with reveal or cancel requests.
- **Why not**: the row lock is still required for reveal/cancel, and it already makes duplicate runs harmless.

### Redis lock
- **Pros**: shared coordination outside the database.
- **Cons**: new infrastructure and failure modes (lock expiry, split brain); Redis is out of scope for V2.
- **Why not**: the authoritative state is in PostgreSQL; locking it there keeps one source of truth.

### `SKIP LOCKED` claims from the start
- **Pros**: workers pick different auctions, so throughput scales with workers.
- **Cons**: the claim must stay locked until the settlement commits; stalled workers must not lose work.
- **Why not yet**: the default batch (50 every 5 s) has not been shown to be a bottleneck; added only if measured.

## Consequences

### Positive
- Exactly one committed settlement per auction, whatever the number of workers.
- The same lock also orders settlement against late reveals and cancellation (ADR-003).
- No new infrastructure.
- With a scheduler on both instances the backlog drains faster: B06 (Kaggle, 60-auction backlog)
  measured settlement-lag P95 3.9 s on V2-dual against 9.4 s on V1 and 7.4 s on V2-single.

### Negative
- Dedicated-worker mode has no automatic settlement failover; this must be stated in the report.
- With several workers, duplicate attempts cost a lock wait and a read each.

### Risks
- A long settlement transaction blocks reveals and cancellation of that auction; keep one auction per transaction.
- If an instance dies mid-settlement, PostgreSQL rolls the transaction back; the auction stays expired and
  is picked up by the next poll. Verified in B05: `SettlementWorkerCrashTest` and `settlement-crash.sh`
  (SIGKILL inside a settlement transaction while both instances drain 3000 auctions: each settled once).
