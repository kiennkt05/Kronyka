# P3 integration report

## Scope and ownership

P3 integrates public reads, protective controls and a local experimental deployment
on the V2 write boundary. [P1](../01-foundation/REPORT.md) owns the corrected
workload, dependency guard, observability and pagination index.
[P2](../02-reliability/REPORT.md) owns PostgreSQL write coordination, migrations,
the two-worker scheduler and base scale topology. P3 uses P2's accepted
[notification contract](../02-reliability/NOTIFICATION-CONTRACT.md), including
the first-commitment retry from the December 13 review.

## Design

```mermaid
flowchart TD
    Client[Client or k6] --> Proxy[Nginx least connections]
    Proxy --> A[JVM A]
    Proxy --> B[JVM B]
    A --> F[JWT and admission filters per process]
    B --> F
    F --> Quota[(Private admission Redis)]
    F --> Password[Bounded BCrypt]
    F --> Reads[AuctionReads]
    F --> Writes[TransactionalAuctionUseCases]
    Workers[Worker A and worker B] --> Writes
    Password --> PG[(PostgreSQL 18)]
    Reads --> PG
    Reads --> Cache[(Private cache Redis)]
    Writes --> PG
    Writes -. after commit .-> Consumer[AuctionCacheInvalidator]
    Consumer --> Cache
    A -. loopback .-> Metrics[Actuator]
    B -. loopback .-> Metrics
```

Each JVM contains its own filters, reader, bounded loaders, worker and transactional
services. The diagram groups identical components for clarity. This remains a
modular monolith. PostgreSQL is the authority on eligibility, time under lock,
winner and price charged. Cache contents never authorize a purchase or settlement.

### C01 and C02

The controller delegates list, detail and price queries to the application reader.
The domain has no infrastructure dependency. The original calculator runs once
per price request using five immutable inputs. Returned status follows
`toDetailResponse` and the domain clock. Vickrey counts query the bid table.
An optional projection supports only public sold and settled results. The
[cache ADR](../adr/ADR-005-cache-aside.md) specifies keys, TTL, data exclusions,
why the projection defaults off, and the six-event decision table.

### C03

P2 calls the invalidator from the committing JVM. The application does not use
`auction.version` as a bid revision. An older reader can finish with a snapshot
but cannot store a live row. Loss of the callback cannot turn an active cached
entry into a stale result because no such entry is stored. Duplicate eviction
costs a refill. The simulator remains a test of possible future mutable views.
The real integration uses neither a synthetic revision nor a durable queue.

The PostgreSQL tests hold a reader with a latch across a real purchase, exercise
a rollback with reads inside the transaction, bypass publication to simulate loss,
and round-trip committed values between separate Redis clients. The Docker test
uses real JWTs and checks each result against PostgreSQL and an isolated trigger
that records terminal writes. The test schema and trigger disappear with the lab.
Read errors avoid a second Redis timeout on both population paths. Hot terminal
reads bypass local waiters. Only committed immutable projections are shared.

### C04

The [protection ADR](../adr/ADR-006-overload-protection.md) gives all budgets,
the trusted-peer rule and fail-closed behavior. The overlay keeps the quota and
cache stores separate. Both JVMs trust only the gateway address. Lua atomically
debites the applicable global and individual budgets using Redis time.
No per-user budget is selected until signature, algorithm, expiry and UUID
subject are checked. A rejected arrival is distinct from a full password semaphore
or unavailable dependency. AOT training uses a disposable secret. No production
secret is passed into the image build. Test and dev profiles create their own keys.

### C05 and local C06

[Results](RESULTS.md) separate correctness, fallback, capacity, failover and
performance. [Reproduction and rollback](HANDOFF.md) describe the prerequisites
and commands. Keep local measurements separate from the earlier teams' fixed-machine
experiments. [The consolidated report](../FINAL_REPORT.md) retains that attribution.

## Operational limits

* Best-effort B06 delivery can be lost. Mutable detail caching would require a new
  freshness decision and a tested stale-fill fence.
* Each instance coalesces locally. Two replicas can issue two cold price loads.
  Live pages, live details and counts continue to consume database capacity.
* PostgreSQL and the gateway remain single failure points. The quota Redis is
  required for metered requests when enabled. A cache outage can increase PostgreSQL
  load or produce controlled rejections. Both Redis containers restart on process
  exit. Each store still has a single instance and can lose its volatile state.
* The V3 proxy retries only GET and HEAD. A write can commit before its response
  is lost. Verify the outcome before any client replay, including cancellation.
* Admission ceilings protect a shared machine. Per-IP limits group clients behind
  NAT. [Phase 6](kaggle-phase6-2026-12-18/RESULTS.md) selected the four-vCPU profile.
  Repeat calibration for different hardware, traffic mixes or client populations.

## P3 acceptance review

| Work | Evidence and decision |
|---|---|
| C01 | [QA](QA.md) covers the V2 PostgreSQL boundary, migration and domain tests. Both workers remain enabled in dual deployments. |
| C02 | Cache immutable Dutch parameters on reused keys. Live state and counts stay in PostgreSQL. Keep the terminal projection off. The [cache ADR](../adr/ADR-005-cache-aside.md) records expiry and exclusions. |
| C03 | [Integration results](RESULTS.md) cover concurrent fills, lost callbacks, rollback and replica failure. Phase 7 also probes both Redis processes separately. |
| C04 | [Protection ADR](../adr/ADR-006-overload-protection.md) covers the trusted proxy, signing keys, password concurrency, quota isolation and controlled refusal. |
| C05 | [Calibration](kaggle-phase6-2026-12-18/RESULTS.md) and [matched experiments](kaggle-phase7-2026-12-19/RESULTS.md) separate quota, overload, dependency failure and cache effects. |
| C06 | [Reproduction](KAGGLE.md), [deployment](../../DEPLOYMENT.md) and [release notes](../FINAL_REPORT.md) accompany the measurements. Only complete valid triplets support comparisons. Team review, merge and publication of `phase2-v3` remain pending. |
