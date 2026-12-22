# Phase 2 integration and benchmark report

## Scope and sources

Kronyka serves Dutch and sealed-bid Vickrey auctions. Phase 2 addresses latency,
horizontal deployment and overload while preserving one winner, valid phase
boundaries and durable bid state. The team pinned V0 to
`12b4314157a22f0b18f1a0931a61eac363e23cce`. P3's working tree incorporates P2's
merged fixes via `7e80d65820364433b46f96c28874a615f5929a77`. This report records
engineering and local validation. The [V3 acceptance report](03-scalability/kaggle-phase7-2026-12-19/RESULTS.md)
adds the matched Kaggle measurements and documents exclusions. Publication remains a team decision.

The original deployment put HTTP, database access, password hashing and scheduled
settlement in one JVM. Polling repeated the same Dutch term lookup. Direct reads
and authentication CPU are plausible bottlenecks. P2 reproduced Vickrey races
on PostgreSQL, including concurrent first commitments, cancel versus commit,
recommit versus reveal and reveal versus settlement. The original optimistic
Dutch purchase remained safe in the 100-client race. See the
[original race evidence](02-reliability/RESULTS.md) for schedules and repeat counts.

## Contributions and decisions

| Stage | Owner and change | Alternatives and trade-offs |
|---|---|---|
| V1 | P1 corrected the lifecycle harness, removed HTTP dependencies from the domain, added metrics and indexed pagination by creation time and ID. | [Observability](adr/ADR-001-observability.md) and [database optimization](adr/ADR-002-database-optimization.md). The team deferred a settlement index and top-two query without sufficient evidence. |
| V2 | P2 added transaction boundaries, database time under row locks, safe retries and idempotent settlement on each process. | [Transaction boundary](adr/ADR-003-transaction-boundary.md) and [settlement coordination](adr/ADR-004-settlement-coordination.md). Repeated scans can wait or do no work. One worker can be disabled at the cost of failover. |
| V3 | P3 separated GET wiring, cached Dutch inputs and optional terminal projections, connected B06 and added shared admission, BCrypt isolation and deployment secret checks. | [Cache policy](adr/ADR-005-cache-aside.md) and [overload protection](adr/ADR-006-overload-protection.md). A Redis lookup adds latency. A quota-store failure rejects metered traffic. |

## Prior measurements with attribution

The following are medians of repetitions reported by their original owners.
Keep the series separate. Different sessions, workload populations and quotas
can change percentiles even on the same hardware type.

| Experiment and source | V0 | V1 | V2 single | V2 dual |
|---|---:|---:|---:|---:|
| [P1 fixed 50 reads/s](01-foundation/RESULTS.md), P95 ms | 181.401 | 169.341 | — | — |
| P1 fixed 50 reads/s, P99 ms | 217.952 | 181.984 | — | — |
| [P2 fixed 50 reads/s](02-reliability/RESULTS.md), P95 ms | — | 181.8 | 182.4 | 184.6 |
| P2 mixed 100 VUs, operations/s | — | 584.0 | 582.7 | 545.9 |
| P2 mixed 1000 VUs, P99 ms | — | 4757.8 | 4860.9 | 4356.8 |
| P2 settlement of 60 due auctions, observed P95 lag ms | — | 9398 | 7359 | 3862 |

P1's matched notebook used V0 and `ab2d64b` with 100,000 auctions.
P2 compared `64f0d0a` with `c08e5b8` in a separate four-vCPU session.
P2 observed higher aggregate overhead with two JVMs and faster backlog drainage.
The December 13 first-commitment review fix was merged after that measurement.
Its new PostgreSQL regression schedule runs against the integrated source.
The [P1 report](01-foundation/REPORT.md), [P2 report](02-reliability/REPORT.md)
and [benchmark protocol](BENCHMARK_PROTOCOL.md) retain the original methodology
and evidence. No old measurements are relabelled as current acceptance.

## P3 architecture and verification

```mermaid
flowchart LR
    Client --> N[Nginx]
    N --> A[JVM A and worker A]
    N --> B[JVM B and worker B]
    A --> PG[(PostgreSQL 18)]
    B --> PG
    A --> R[(Redis cache)]
    B --> R
    A --> Q[(Redis quotas)]
    B --> Q
    A -. loopback .-> M[Actuator]
    B -. loopback .-> M
```

See the [component diagram](03-scalability/REPORT.md) and [two-node evidence](03-scalability/RESULTS.md).
Each process retains the same domain engine and SQL repository ports. Both workers
use the same idempotent use case. A synchronous callback can be lost after a commit,
so mutable auction state and counts remain live database reads. Credentials, salts
and hidden bids never enter the read cache. Redis stores shared short-lived
admission budgets separately. A time step triggers a fresh price calculation.

Two rounds of 48 competing purchases, with caching off and on, produced one sale
and 47 conflicts each. PostgreSQL confirmed the winning identity and price.
A committed purchase survived a failed cache callback. Both single-app outage
checks retained successful reads and settlement by the surviving worker.
The [five-mode comparison](03-scalability/COMPARISON.md) separates accepted
auction latency from rejected logins and records dropped work. Its local
two-process baseline uses the same V3 JAR with features disabled.
It cannot substitute for a tagged, matched V2 versus V3 release experiment.

The [final regression](03-scalability/QA.md) passed all 358 tests in each
cache mode, including 89 PostgreSQL tests, with no skips.
The V3 gateway retries only GET and HEAD.
Both Redis processes restarted automatically after exiting. During a separate
intentional quota outage, the k6 diagnostic probe attributed all 67 rejections
to 503/1011 across both peers. The probe is excluded from performance results.

The post-review local cache-only median changed from 981 to 260 auction SELECTs
and from 4.95 to 4.50 ms P95. This meets the local SQL goal and misses the
30% latency goal. Cache-only P99 varied from 6.12 to 49.94 ms. Combined protection
sustained 10.02 accepted reads/s with P95 5.22 ms and P99 6.38 ms, above the
direct reference. All six limiter-enabled trials reconciled k6 and both JVM
admission counters. The isolated 60/s password spike produced 1,929 capacity
refusals and all 601 auction reads succeeded. The [results](03-scalability/RESULTS.md)
separate this series from earlier trials and document the limits of the workload.

## Final Kaggle results and acceptance

The [Phase 6 profile](03-scalability/kaggle-phase6-2026-12-18/RESULTS.md)
uses shared limits of 300 reads/s, 100 writes/s and 15 authentication requests/s,
with two concurrent BCrypt tasks per JVM. Phase 7 kept this configuration fixed.
The [input manifest](03-scalability/kaggle-phase7-2026-12-19/core/inputs.json)
pins the four application builds. All versions sustained about 50 reads/s on
100,000 auctions. Values below are medians of three rounds on four vCPUs and
30 GiB. V0 retained SQL logging, so the V1 difference includes profile changes.

| Read-heavy | Accepted P95 ms | Accepted P99 ms | Auction SELECT calls in the top 40 SQL statements |
|---|---:|---:|---:|
| V0 | 183.470 | 239.567 | 3,914 |
| V1 | 171.112 | 185.503 | 3,914 |
| V2 Single | 173.733 | 186.102 | 3,924 |
| V2 Dual | 173.049 | 188.387 | 3,950 |
| V3 Direct | 175.707 | 196.679 | 3,950 |
| V3 Cache | 171.305 | 193.522 | 2,996 |
| V3 Final | 175.987 | 197.792 | 2,998 |

Against Direct, Cache reduced read-heavy P95 by 2.51% and observed auction
SELECT calls by 24.15%. Both fell short of the exploratory 30% and 50% targets.
Lists and live details still query PostgreSQL. On warm Dutch prices alone,
the reductions reached 29.90% and 92.6%. Cold price P95 rose 42.4%.
Admission consumed the warm latency gain in Final.

The [Phase 7 audit](03-scalability/kaggle-phase7-2026-12-19/RESULTS.md)
accepted 328 of 372 runs. All 39 normal and 19 functional groups had three
valid rounds, including 18 Dutch races with one winner each and 1,080 Vickrey
settlements. Of 66 stress groups, 17 lacked three valid rounds. Final returned
409 price capacity errors (503/2013) across the 500 and 1,000 VU mixed tests.
No timed run returned 503/1011. Under 40 distributed logins/s, Final preserved
the independent price stream at the cost of login refusals.

Retain the profile for the measured operating points. The second replica
preserved reads and settlement during single-node outages. The shared CPU
budget and load generator limit capacity estimates on other deployments.
The failed overload points remain outside the accepted operating range.

## V3 release notes and remaining gates

* All API operations keep the existing success envelope. New availability responses
  distinguish quota exhaustion (429/1010), BCrypt capacity (503/1009), admission
  dependency failure (503/1011) and bounded price/detail loading (503/2013 and 2014).
  Deployment requires an environment-specific JWT secret shared by the replicas.
* [Build, startup, schema checks, reproduction and rollback](03-scalability/HANDOFF.md)
  use the base and scale files with one additional overlay. No V3 schema migration
  is required. Restore the previous application with the same PostgreSQL data
  after draining traffic. A write may have committed despite an interrupted response.
* Local evidence covers PostgreSQL concurrency, auth isolation, shared quotas,
  Redis outage and per-worker survival. Single PostgreSQL, Nginx and Redis services
  remain infrastructure failure points. The deployment requires network isolation.
* Retain direct reads for low reuse. The team still needs to review the PR,
  merge it, verify the merged build and publish `phase2-v3`.
