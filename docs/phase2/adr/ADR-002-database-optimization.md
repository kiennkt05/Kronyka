# ADR 002 — PostgreSQL pagination and settlement queries

**Status** Accepted for Phase 1.

Install a PostgreSQL B-tree on `auction (created_at DESC, id DESC)`. The repository
already uses this exact order, including the ID tie-break, so the existing offset
and exact-count API behavior can use the index without a query change. Keep the
existing type/status index because PostgreSQL uses it for several filtered queries.
The measurements and write/storage trade-offs are in [Results](../01-foundation/RESULTS.md).

Defer the partial settlement index. Its status predicate must cover all persisted
Vickrey states the scheduler currently accepts. A partial index matching the current
predicate can help a literal/custom plan, but a generic prepared plan cannot prove
the parameterized predicate implies the index predicate. Keep the scheduler's exact
eligibility predicate.

Defer limiting settlement to two rows. It reduces SQL work in the probe, but
the current Kotlin/domain oracle and PostgreSQL query order by amount and creation
time only. When those values tie across the winning boundary, the current winner
depends on input order. Applying a limit can pick different rows under a different
query plan. A deterministic business rule or migration that preserves the required
tie behavior is a prerequisite for shipping this change.

Use the baseline PostgreSQL schema for a fresh migration-managed database and apply
the pagination change as an explicit second migration. The index uses
`CREATE INDEX CONCURRENTLY` so PostgreSQL can continue writes while it builds.
Apply migrations and configure database startup as described in the [handoff](../01-foundation/HANDOFF.md).
