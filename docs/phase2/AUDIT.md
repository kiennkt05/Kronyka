# Integration audit

This index connects each risk to its implementation and reproducible check.
The [local QA record](03-scalability/QA.md) distinguishes earlier probes from
current integration evidence.

| Risk | Control | Verification |
|---|---|---|
| Framework coupling or imprecise prices | Domain ports, Exposed SQL DSL and Long currency fields | [P1 review](01-foundation/REPORT.md) and compiled dependency tests |
| Duplicate Dutch winners or cancelled sale | Versioned conditional purchase in a PostgreSQL transaction | [P2 races](02-reliability/RESULTS.md) and two gateway purchase races in [P3 results](03-scalability/RESULTS.md) |
| Recommit overwrites revealed bid | P2 database clock, row locks and bounded retry of an overtaken first commitment | [P2 review fix](02-reliability/REPORT.md) and PostgreSQL race suite |
| Duplicate settlement | Workers use the idempotent settlement boundary | [Settlement ADR](adr/ADR-004-settlement-coordination.md), transition audit and one-worker survival tests |
| Replayed write after upstream failure | Retry only GET and HEAD at the V3 gateway | [Nginx fault regression](../../deploy/v3/test_gateway.py) |
| Stale or uncommitted cache entry | Immutable terms and optional immutable results, live counts, transaction bypass, post-commit deletion | [Cache ADR](adr/ADR-005-cache-aside.md) and [PostgreSQL/Redis integration test](../../src/test/kotlin/example/kronyka/integration/postgres/CommittedCacheTest.kt) |
| Spoofed client identity or multiplied quotas | Exact trusted peer, validated JWT subject and atomic shared budgets | [Admission ADR](adr/ADR-006-overload-protection.md) and [two-process verification](../../deploy/v3/verify.py) |
| CPU starvation and Redis outage | Password semaphore, bounded cache fallback and controlled admission failure | [Local evidence](03-scalability/RESULTS.md) and [matched measurements](03-scalability/COMPARISON.md) |
| Deployment key accidentally reused | Explicit production secret, isolated training and dev/test keys | [AOT startup check](../../src/test/aot/verify.sh) |
| Misleading throughput claims | Business outcomes, elapsed token budget, two-replica counter checks and explicit drops | [Protocol](BENCHMARK_PROTOCOL.md), [comparison generator](../../deploy/v3/report.py) and [regressions](../../deploy/v3/test_report.py) |

The checked topology contains one database, one gateway and one instance per
Redis role. No database or gateway failover is claimed. Deployment secret
management, TLS and the host network boundary remain operator responsibilities.
The [Kaggle audit](03-scalability/kaggle-phase7-2026-12-19/RESULTS.md) records
the measured limits and excluded runs. Release approval and publication remain open.
