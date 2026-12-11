# ADR-003: Shared transaction boundary and per-auction locking for auction writes

**Date**: 2026-12-08
**Status**: accepted, implemented in `1624a50` (B02) and verified by the PostgreSQL race suite (68 of 68 runs pass after B02; 72 of 72 after B03)
**Deciders**: Member 2 (V2 reliability); to be reviewed by the team

## Context

At V0, HTTP writes run inside the controller's `@Transactional` methods, while the settlement
scheduler calls the domain service with no transaction, so each repository call commits on its own.
Vickrey commit, reveal, cancel and settlement each read state, decide, then write, without any lock.
On PostgreSQL 18 (effective isolation `read committed`) the race suite reproduces every Vickrey
invariant violation it targets, deterministically (RESULTS.md, scenarios 1–9): a cancelled auction
with a stored bid, an accepted reveal lost by settlement, a revealed bid overwritten by a late
recommit, double settlement, and a response that reports a bid id that was never stored. The domain
must stay free of Spring, Exposed and JDBC, and the 12-endpoint API contract must not change.

## Decision

1. **One boundary for every write.** HTTP and the scheduler call the domain port `AuctionUseCases`.
   Its infrastructure adapter `TransactionalAuctionUseCases` runs each call as exactly one transaction
   through an explicit `TransactionOperations` (no proxy, so no self-invocation pitfalls) and announces
   the change only after commit (ADR scope shared with the notification contract). The controller's
   own `@Transactional` annotations are removed once the tests confirm the replacement.
2. **Serialize conflicting Vickrey writes on the auction row**, then re-read state and re-check the
   deadline before writing:
   - commit and reveal take a shared lock on the auction row (`SELECT … FOR SHARE`), so bidders do not
     block each other; for an existing bid they also lock that bid row (`FOR UPDATE`);
   - cancel and settlement take an exclusive lock on the auction row (`SELECT … FOR UPDATE`) and write
     the terminal state only if the stored state is still non-terminal;
   - lock order is always auction row, then bid row.
3. **Deadlines are judged by the database clock after the lock** (`clock_timestamp()` on PostgreSQL,
   `DatabaseClock`). A request that waits on a lock past the deadline is rejected. All instances
   therefore use the same time.
4. **Cancel versus settlement:** whichever obtains the exclusive lock first wins; the other sees the
   terminal state. A losing settlement is a no-op, not an error.
5. **Bid identity:** after the bid upsert, the stored row is read back in the same transaction and
   returned, so a concurrent first commit reports the persisted id and creation time.
6. **Dutch auctions keep their optimistic version check unchanged**; the race suite shows it holds.

Implementation notes (B02): the locking repository reads require an existing transaction
(`Propagation.MANDATORY`), so a lock can never be released early by autocommit; a service called outside
the boundary fails instead of running unprotected. On H2 (default test suite) the shared lock falls back to
`FOR UPDATE`. Cancel also takes the exclusive lock for Dutch auctions, in addition to the version check.
Point 4's no-op for a losing settlement lands with B03; until then the losing worker fails with
"already settled" or "cancelled", which the scheduler logs.

## Alternatives Considered

### Keep the controller `@Transactional` and add a transaction to the scheduler only
- **Pros**: smallest change.
- **Cons**: two boundaries to keep consistent; transactions alone do not prevent the races under `read committed`.
- **Why not**: the evidence shows the violations are check-then-act races, which need locks or conditional writes.

### Conditional updates only (no row locks)
- **Pros**: no lock waits; good for single-row state changes (as used by Dutch).
- **Cons**: commit, reveal and settlement span two tables (auction and bids); a conditional update of the
  auction row does not stop a bid from being inserted in between.
- **Why not**: leaves the commit/cancel and reveal/settlement gaps open.

### `SERIALIZABLE` isolation for Vickrey writes
- **Pros**: PostgreSQL detects the conflicts automatically.
- **Cons**: every conflict becomes a serialization failure that must be retried; harder to reason about
  which operation wins; retries change latency under load.
- **Why not**: explicit locks give a clear "first to lock wins" rule with no retry logic.

### `now()` or the application clock for deadlines
- **Pros**: no extra query.
- **Cons**: `now()` is frozen at transaction start, so an operation that waited on a lock past the deadline
  would still be accepted; application clocks differ between instances.
- **Why not**: contradicts the agreed acceptance rule (judge at processing time, after the lock).

## Consequences

### Positive
- HTTP and scheduler writes share the same atomicity and ordering rules.
- Each race in RESULTS.md has a defined, testable winner.
- The domain stays framework-free: locks live in repository adapters behind domain ports.

### Negative
- Cancel and settlement wait for in-flight commits and reveals on the same auction; a hot auction
  serializes these operations. B05 saw no deadlock in any run and at most 1 backend waiting during a
  3000-auction settlement burst. B06 (Kaggle, 3 rounds): V2-single matched or beat V1 within the run-to-run spread at every
  load, including the locked commit, reveal and cancel endpoints (write-heavy P95 176.5 against 190.4 ms), and no
  run had a deadlock (02-reliability/RESULTS.md, section 4).
- Repository ports gain locking reads; fakes used by domain tests must model them.
- One extra query per write for the database clock and one for the bid read-back.

### Risks
- H2 may not support every PostgreSQL locking clause (`FOR SHARE`). Mitigation: verify on H2; where
  unsupported, use `FOR UPDATE` on H2 only, and rely on the PostgreSQL suite for locking semantics.
- Transactions now hold row locks for the whole write; keep them short and never call external services
  inside them (notifications are sent after commit).
- Vickrey writes do not increment `auction.version`; the notification contract agreed with Member 3
  carries no revision, so none is needed (NOTIFICATION-CONTRACT.md).
