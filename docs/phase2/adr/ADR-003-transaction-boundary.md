# ADR-003: Shared transaction boundary and per-auction locking for auction writes

**Date**: 2026-12-08
**Status**: accepted, implemented in `1624a50` (B02) and verified by the PostgreSQL race suite (68 of 68 runs pass after B02; 72 of 72 after B03). Amended on 2026-12-13 after the team lead's review of PR #2: point 5, first commitments (78 of 78 runs pass)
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
     block each other; for an existing bid they also lock that bid row (`FOR UPDATE`). A first commitment
     has no bid row to lock, so it is protected by point 5 instead;
   - cancel and settlement take an exclusive lock on the auction row (`SELECT … FOR UPDATE`) and write
     the terminal state only if the stored state is still non-terminal;
   - lock order is always auction row, then bid row.
3. **Deadlines are judged by the database clock after the lock** (`clock_timestamp()` on PostgreSQL,
   `DatabaseClock`). A request that waits on a lock past the deadline is rejected. All instances
   therefore use the same time.
4. **Cancel versus settlement:** whichever obtains the exclusive lock first wins; the other sees the
   terminal state. A losing settlement is a no-op, not an error.
5. **Bid identity and first commitments:** after the bid upsert, the stored row is read back in the same
   transaction and returned, so every response reports the persisted id and creation time. If the stored
   id is not the id this commitment created, another commitment of the same bidder created the row after
   this commitment's locking read found none, and the upsert wrote over that row, which may already have
   been revealed after the deadline. The commitment then throws `ConcurrentFirstCommitmentException`. The
   boundary rolls the transaction back and runs the commitment once more in a new transaction. The retry
   finds the row, locks it and judges the deadline again, so it cannot raise the exception a second time
   (amended 2026-12-13; see below).
6. **Dutch purchases retain the original optimistic version check** and lock the row before reading
   the database clock (amended 2026-12-14). A lock holder can release the row without changing its
   version, even after a price step or the deadline. The purchase compares the locked version with the
   initial read, then uses one post-lock instant for eligibility, price and the guarded update.
   `DutchDeadlineTest` covers both boundaries with a real PostgreSQL lock wait.

Implementation notes (B02): the locking repository reads require an existing transaction
(`Propagation.MANDATORY`), so a lock can never be released early by autocommit; a service called outside
the boundary fails instead of running unprotected. On H2 (default test suite) the shared lock falls back to
`FOR UPDATE`. Cancel also takes the exclusive lock for Dutch auctions, in addition to the version check.
Point 4's no-op for a losing settlement lands with B03; until then the losing worker fails with
"already settled" or "cancelled", which the scheduler logs.

### Amendment 2026-12-13: first commitments (team lead's review of PR #2)

The review found a gap in point 2. A row lock only covers rows that exist, and `read committed` takes no
lock on a row that is missing. Commit and reveal both hold only the shared auction lock, so they do not
wait for each other. The failing schedule:

1. Commitment B of a bidder with no bid finds no row, passes the deadline check and is delayed before its
   write.
2. Commitment A of the same bidder creates the row and commits.
3. The commit deadline passes, and the reveal of A is accepted.
4. B writes. Its upsert (`INSERT … ON CONFLICT DO UPDATE`) updates the row committed after B's read, which
   `read committed` allows. The revealed bid becomes unrevealed with B's hash, and settlement can choose
   the wrong winner.

`VickreyFirstCommitRevealRaceTest` reproduces this through the application code: 3 of 3 runs failed
before the amendment and 3 of 3 pass after it (02-reliability/RESULTS.md, section 3).

The amendment keeps the upsert required by `AGENTS.md` (rule 5) and changes no lock. A first commitment
checks after its write whether the stored row is its own (point 5). If it is not, the write is rolled
back, and the retry is judged under the lock of the stored row, like any recommitment.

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
- **Why not**: explicit locks give a clear "first to lock wins" rule with no general retry logic (the
  amendment adds only one bounded retry, for an overtaken first commitment).

### First commitment: plain insert, retry on a duplicate key (amendment)
- **Pros**: the database rejects the second row itself; no read-back comparison.
- **Cons**: replaces the bid upsert that `AGENTS.md` rule 5 requires; the boundary has to recognise the
  database's unique-violation error, which reaches it as a vendor exception (no Spring translation is set up).
- **Why not**: same protection as the chosen check, with a rule change and vendor-specific error handling.

### First commitment: exclusive auction lock, or a lock on the bidder (amendment)
- **Pros**: no write is ever rolled back.
- **Cons**: an exclusive auction lock queues every bidder of the auction, which contradicts point 2.
  A per-bidder lock needs a new lock target (advisory locks are PostgreSQL only; H2 runs the default suite).
- **Why not**: costs concurrency or adds a mechanism, for a schedule that needs two near-simultaneous first
  commitments of one bidder.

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
- Repository ports gain locking reads; fakes used by domain tests must model them, and the bid fake keeps
  a stored row's id and creation time on upsert, as the real upsert does.
- One extra query per write for the database clock and one for the bid read-back.
- A first commitment that another commitment of the same bidder overtakes runs twice. Its first
  transaction is rolled back, so it announces nothing.

### Risks
- H2 may not support every PostgreSQL locking clause (`FOR SHARE`). Mitigation: verify on H2; where
  unsupported, use `FOR UPDATE` on H2 only, and rely on the PostgreSQL suite for locking semantics.
- Transactions now hold row locks for the whole write; keep them short and never call external services
  inside them (notifications are sent after commit).
- Vickrey writes do not increment `auction.version`; the notification contract agreed with Member 3
  carries no revision, so none is needed (NOTIFICATION-CONTRACT.md).
