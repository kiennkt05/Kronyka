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
  documented 400/409 contract (`AGENTS.md` vs OpenAPI). Decision: keep the statuses and correct
  `AGENTS.md` (REPORT.md, section 5).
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

### Race suite reworked after the independent review (2026-12-09)

An independent review of the race suite (before any fix) found that it would pass some wrong fixes and
fail some correct ones. Changes, one commit each (`dd522d9` to `9485849`):

| Review finding | Change |
|---|---|
| A fix that only re-checks before writing (no lock) passed | Pause points after an uncommitted write (`UncommittedWriteRaceTest`); free-running commit vs cancel, 200 iterations |
| "Exactly one worker succeeds" failed a correct idempotent settlement | Outcomes judged from the database: a trigger records every committed terminal write; "settled once" = one write |
| Harness built services by hand; real wiring untested | Races call the application's beans (since B02: the `AuctionUseCases` bean); `AuctionWriteWiringTest` checks controller and scheduler delegation |
| Agreed rules untested | Deadline after a lock wait; different bidders do not block; first lock wins (cancel vs settlement) |
| Database safety check too late and bypassable | URL guard before Spring starts; datasource pinned against `SPRING_DATASOURCE_*` |
| JVM clock vs database clock | Deadlines set and awaited with the database clock; skew checked (< 200 ms) |
| Evidence script mixed errors with violations | FAILED vs ERROR, git revision, warnings for skips |

Before-fix run of the reworked suite on unfixed V1: 68 runs, 43 failed (every Vickrey scenario, every run;
free-running commit vs cancel: 200 of 200 iterations both succeeded), 0 errors; Dutch 19/19 and
"different bidders do not block" 3/3 pass. Raw output: [evidence/v1-reworked-suite-run.txt](evidence/v1-reworked-suite-run.txt).

### After B02 (2026-12-09, commit `1624a50`)

Fix: commit and reveal hold the auction with `FOR SHARE` and then the bid row with `FOR UPDATE`; cancel and
settlement hold the auction with `FOR UPDATE`; deadlines are read from the database clock after the locks;
every write runs in one transaction behind `AuctionUseCases` (ADR-003).

| Test class | Runs | V1 (reworked suite) | After B02 |
|---|---|---|---|
| VickreyCommitCancelRaceTest | 6 | 6 failed | pass |
| UncommittedWriteRaceTest | 12 | 12 failed | pass |
| AgreedConcurrencyRulesTest | 7 | 4 failed (deadline after lock wait 3/3, free-running 200/200 violations) | pass (free-running: 0 violations) |
| VickreyConcurrentCommitTest | 4 | 3 failed | pass |
| VickreyRecommitRevealRaceTest | 3 | 3 failed | pass |
| VickreyRevealSettlementRaceTest | 3 | 3 failed | pass |
| VickreyCancelSettlementRaceTest | 6 | 6 failed | pass (the operation holding the lock first wins) |
| ConcurrentSettlementTest | 6 | 6 failed | pass (one committed write; losers fail with "already settled") |
| DutchMultiInstanceRaceTest | 19 | pass | pass (statuses unchanged: buyer 409, seller 400) |
| PostgresEnvironmentTest, DatabaseClockPostgresTest | 2 | pass | pass |

All 272 tests pass with PostgreSQL enabled; `bootJar` builds. A test whose competing operation waits on a
lock takes about 3 s per run (the harness holds the first operation that long before releasing it).
Raw output: [evidence/b02-after-locking-run.txt](evidence/b02-after-locking-run.txt).

Known limits after B02: settlement of an already settled auction still failed with a domain error instead
of a safe no-op, and the scheduler still selected due auctions with the JVM clock (both fixed in B03). Dutch
prices are still computed with the JVM clock; the Dutch purchase relies on its version check, not on a lock.

### After B03 (2026-12-09)

Fix (ADR-004): a worker settles through `AuctionUseCases.settleVickreyAuction`, which returns a
`SettlementAttempt`: `Settled` (this attempt wrote the transition) or a no-op (`AlreadySettled`,
`AlreadyCancelled`, `NotDue`). No-ops write nothing and announce nothing. The scheduler selects due auctions
with the database clock, retries failed auctions on its next run, and records `kronyka.settlement.*`
metrics. Equal bids committed at the same instant are ordered by bid id, so the winner never depends on
read order. Both instances of the scale overlay now run the scheduler.

| Test | Result |
|---|---|
| `SettlementWorkerRaceTest`: 3 scheduler instances started at once on 20 due auctions (3 runs) | every run: 20 settled, 40 counted no-ops, 0 errors, one committed write per auction |
| `SettlementWorkerRaceTest`: repeat and early attempts | repeat = `AlreadySettled` with the stored result, early = `NotDue`, no write; lag measured 10 min + ~10 ms for a deadline 10 min old |
| `ConcurrentSettlementTest` (6 runs) | one committed write; exactly one worker reports `Settled`, the others `AlreadySettled` |
| `VickreyCancelSettlementRaceTest` (6 runs) | one committed write; a settlement that loses to a cancel reports `AlreadyCancelled` |
| Domain: `VickreySettleIfDueSpec`; unit: `AuctionWriteWiringTest` (metrics, retries); adapter: no event on a duplicate | pass |

All 281 tests pass with PostgreSQL enabled; `bootJar` builds. Race suite: 72 runs, 0 failed.
Raw output: [evidence/b03-settlement-run.txt](evidence/b03-settlement-run.txt).

Not measured yet: backlog and lag under load (B05).

### B04 rework on V1 (2026-12-09)

The two-instance deployment was built on V0. On V1 it now applies `db/migrations` in a one-shot step
before the instances start (both run with `KRONYKA_GENERATE_DDL=false`, so it has V1's pagination index),
starts in the `benchmark` profile, and splits the V1 benchmark budget between the instances.

| Check | Result |
|---|---|
| First start, empty database | 001 and 002 applied once; both instances healthy in parallel; index valid |
| Restart and every instance recovery | migration step re-ran 9 times, applied nothing |
| Failover, default profile: stop and kill of `app-2`, then of `app` | 4 runs, 0 errors while an instance was down, healthy again after 12.7–13.1 s, both serve traffic |
| Benchmark profile: kill `app`, stop `app-2` | 2 runs, 0 errors, recovery 12.9 s; pool 5, heap 512 MiB, G1 on each instance |

Single sequential client, not a load test. Raw output:
[evidence/b04-v1-scale-smoke.txt](evidence/b04-v1-scale-smoke.txt).

### B05 verification (2026-12-10)

Every scenario of the work plan, on PostgreSQL 18.7. The suite runs real independent transactions on
committed fixtures; the scale scripts (`deploy/scale-test`, README there) drive the two-instance
deployment through Nginx with k6 and check the stored state afterwards. Laptop runs, not the B06 benchmark.

| Scenario | Evidence | Result |
|---|---|---|
| 100 / 1000 buyers for one Dutch auction | `DutchMultiInstanceRaceTest` (100 buyers in the regression; 1000 buyers × 3 with `KRONYKA_PG_TEST_BUYERS=1000`); `dutch-buyers.sh` through the gateway, 100 × 3 and 1000 × 3 | every trial: one purchase, every other buyer HTTP 409; stored SOLD with the winning buyer and price, version 1, one committed SOLD write; 0 deadlocks; up to 9 backends waiting on the row lock. Gateway, 1000 buyers: burst done in 2.3–2.9 s, P95 2.1–2.6 s, P99 2.3–2.7 s |
| Concurrent Dutch buy and cancel | `DutchMultiInstanceRaceTest` (paused both ways, 10 free starts) | one legal terminal outcome, no double sale |
| Vickrey commit vs cancel | `VickreyCommitCancelRaceTest`, `UncommittedWriteRaceTest` | no commitment accepted on a cancelled auction |
| Two first commits by one bidder | `VickreyConcurrentCommitTest` | one row, responses match it, original timestamp kept |
| Recommit vs reveal at the boundary | `VickreyRecommitRevealRaceTest`, `AgreedConcurrencyRulesTest` | no stale overwrite, phase rules hold (database clock) |
| Reveal vs settlement | `VickreyRevealSettlementRaceTest` | settlement includes every accepted reveal; no reveal accepted after it |
| Cancel vs settlement | `VickreyCancelSettlementRaceTest` | one terminal state |
| Two settlement workers | `ConcurrentSettlementTest`, `SettlementWorkerRaceTest`; `settlement-crash.sh` (both instances drain 3000 auctions, 4 runs) | one committed settlement write per auction |
| Worker killed during its transaction | `SettlementWorkerCrashTest` (new, 3 runs): a worker paused after its uncommitted settlement write has its connection terminated; `settlement-crash.sh`: SIGKILL of an instance during the drain, 4 runs (2 confirmed inside an open transaction by the PostgreSQL log, 1 just outside it, 1 untargeted) | the transaction rolls back (nothing committed, auction still due), the next run settles it once in 23–49 ms (no leftover lock), an earlier settlement is unchanged. System level: 3000/3000 settled once with the expected winner and price, none left due, 0 deadlocks; the other instance kept settling (longest pause 1.6–4.1 s) |
| One instance stopped | `failover-load.sh`: k6 at 100 and 300 requests/s, kill and graceful stop of either instance, 10 runs | while one instance is down the other serves everything: 0 errors in 8 runs; 50 and 1 POST errors (502) in the two round-robin runs at 300/s (writes in flight on the killed instance). Restarted instance healthy after 13.3–14.1 s; see the findings below |
| OpenAPI and all existing tests | full regression with PostgreSQL; OpenAPI document compared with V1 | 284 tests pass with PostgreSQL enabled (5 skipped, as before; race suite 75 runs, 0 failed); `bootJar` builds; the OpenAPI document is identical to V1 (14 operations, only the local server URL differs) |

Findings:

1. **Rejoining instance overloaded under round robin.** A restarted instance is slow until its JIT is warm
   (1 CPU). With round robin it received half of the traffic at once: at 300 requests/s, 30–32 % of the
   requests timed out for about 18 s after it rejoined, more errors than during the outage itself
   (P95 9.7 s). At 100 requests/s it stayed error-free, with P95 0.6–1.2 s right after the rejoin. Fix:
   `least_conn` in `deploy/nginx/nginx.conf`, so the slow instance gets fewer requests. Same 300/s runs
   afterwards: 0 errors, P95 44–53 ms after the rejoin, the restarted instance taking 13–14 % of the
   requests in its first 10 s.
2. **A write in flight on a killed instance fails.** Nginx does not resend a POST that reached an
   instance, so it is never executed twice by the proxy; the client gets 502 and does not know whether
   it was applied. Observed: 50 of 10467 requests (0.48 %) at 300/s with a cold instance, 1 with warm
   instances, 0 in the other runs. A graceful stop produced no error.
3. **Time until a restarted instance serves again.** Healthy after 13.3–14.1 s; first response 13.9–15.4 s
   after its start command in most runs, 21.4 s once and more than 24.5 s once (Nginx re-resolves the
   instance name every 10 s and skips a failed instance for 10 s). Capacity is reduced, not lost, in that
   time: one warm instance served 300 requests/s alone (P95 15–665 ms).
4. **Settlement burst.** 3000 auctions due at the same instant were drained in 17–20 s (about 150–175 per
   second with both workers), lag P50 8.6–10.4 s, P95 16.8–19.8 s. Both workers select the same oldest
   auctions, so they mostly wait on each other's row locks (at most 1 backend waiting at a time); a kill
   paused progress for at most 4.1 s.
5. **`docker kill` is not restarted automatically.** `restart: unless-stopped` treats it as a manual stop;
   a process crash (for example OOM) is restarted. Bringing a killed instance back is an operator step.

Raw output: [evidence/b05-scale-load-run.txt](evidence/b05-scale-load-run.txt),
[evidence/b05-pg-crash-1000-buyers.txt](evidence/b05-pg-crash-1000-buyers.txt),
[evidence/b05-full-regression-run.txt](evidence/b05-full-regression-run.txt),
[evidence/b05-openapi-vs-v1.txt](evidence/b05-openapi-vs-v1.txt).

## 4. Benchmarks (V1, V2-single, V2-dual)

One Kaggle notebook session (2026-12-10, `src/test/k6/run_kaggle_v2.sh`, suite `full`) ran the
`BENCHMARK_PROTOCOL.md` workload matrix for the three versions in three rounds, rotating the version
order between rounds. Same machine for all 99 runs: Intel Xeon 2.20 GHz, 4 vCPUs (cgroup quota), 30 GiB,
native PostgreSQL 18.7 (conda-forge `h11d9da8_3`, collation `C`), Temurin 25.0.5.1+2, k6 v1.6.1; k6,
the applications and PostgreSQL share the 4 vCPUs. Seeds are identical per workload across versions.

| Version | Commit | Topology and budget |
|---|---|---|
| V1 | `64f0d0a` | one JVM, `-Xms256m -Xmx1024m`, G1, pool 10 |
| V2-single | `c08e5b8` | one JVM, same budget as V1 |
| V2-dual | `c08e5b8` | two JVMs, each `-Xms128m -Xmx512m`, G1, pool 5, settlement scheduler on both; Nginx 1.30.0 (conda-forge) with the `deploy/nginx/nginx.conf` rules (`least_conn`, passive health) on loopback |

The notification change made after the run (`0959ee9`: payload renames and a failure counter) issues no
SQL and was not re-measured.

### Correctness under load

- 99 of 99 runs completed. No 5xx, no unexpected 4xx, no rate limiting, no dropped iterations and no
  deadlock in any run. The lock sampler (every 0.25 s) never saw more than 2 waiting backends; non-zero
  samples were rare and occurred in all three versions, mostly in read-heavy runs.
- Dutch race (8 buyers on one auction): every run of every version had exactly one sale and seven 409s.
- Vickrey backlog (60 auctions): every run settled all 60 with the correct winner and price.
- Four runs exited 99 (threshold breach, kept as data), all at 1000 VUs: V1 rounds 1 and 2, V2-single
  round 1, V2-dual round 3. Each had 1–3 requests that hit the 10 s client timeout among about 30,000
  operations (V1 round 1 also one missing prerequisite). All three versions breach at this load, so
  it marks the machine's saturation point, not a V2 regression.

### Latency and throughput

Median of the three run-level values; the spread is in the evidence file. Latency is the work phase
over all endpoints in milliseconds; throughput is completed business operations per second.

| Workload | V1 P95 | V2-single P95 | V2-dual P95 | V1 P99 | V2-single P99 | V2-dual P99 | V1 ops/s | V2-single ops/s | V2-dual ops/s |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| read-heavy (100k auctions, 50/s) | 181.8 | 182.4 | 184.6 | 204.5 | 198.5 | 200.9 | 50.0 | 50.0 | 50.0 |
| mixed-arrival (100/s) | 19.8 | 19.3 | 20.1 | 23.3 | 22.3 | 23.4 | 99.5 | 99.5 | 99.5 |
| mixed, 20 VUs | 65.5 | 66.3 | 84.3 | 104.4 | 106.5 | 164.3 | 611.5 | 603.7 | 454.4 |
| mixed, 100 VUs | 275.4 | 281.9 | 271.9 | 383.4 | 398.9 | 362.0 | 584.0 | 582.7 | 545.9 |
| mixed, 500 VUs | 1686.5 | 1501.3 | 1655.9 | 2442.1 | 2240.0 | 2252.9 | 506.1 | 565.3 | 477.9 |
| mixed, 1000 VUs | 3197.6 | 3239.3 | 3230.6 | 4757.8 | 4860.9 | 4356.8 | 546.6 | 533.0 | 493.4 |
| mixed spike (to 500 VUs) | 1478.4 | 1369.3 | 1501.8 | 2158.2 | 2012.5 | 1980.4 | 563.6 | 596.2 | 516.8 |
| write-heavy, 100 VUs | 190.4 | 176.5 | 196.3 | 262.6 | 248.0 | 264.3 | 592.5 | 629.1 | 521.6 |

Vickrey settlement lag for the 60-auction backlog (upper bound: includes polling), median of three:

| Version | P50 (ms) | P95 (ms) |
|---|---:|---:|
| V1 | 4,250 | 9,398 |
| V2-single | 2,230 | 7,359 |
| V2-dual | 2,252 | 3,862 |

CPU seconds per process during a run (median of three):

| Workload | V1 app / PostgreSQL | V2-single app / PostgreSQL | V2-dual app-a + app-b / Nginx / PostgreSQL |
|---|---|---|---|
| mixed, 20 VUs | 132 / 144 | 134 / 140 | 94 + 95 / 7 / 100 |
| mixed, 1000 VUs | 109 / 178 | 108 / 175 | 59 + 63 / 10 / 159 |
| write-heavy, 100 VUs | 144 / 61 | 145 / 63 | 82 + 83 / 14 / 55 |

### Findings

1. **The V2 locks cost nothing measurable.** V2-single matches V1 within the run-to-run spread at
   fixed arrival rates and at 20, 100 and 1000 VUs, including the commit, reveal and cancel endpoints that
   now take row locks. It is ahead at 500 VUs (P95 −11 %, +12 % ops/s), in the spike (P95 −7 %) and in
   write-heavy (P95 −7 %, +6 % ops/s); the spreads overlap only partly, so read this as "not slower",
   not as a speed-up with a known cause.
2. **Two instances on the same 4 vCPUs add overhead, not capacity.** V2-dual completes fewer operations
   than V1: −26 % at 20 VUs, −6 % at 100 and 500 VUs, −10 % at 1000 VUs, −12 % in write-heavy. The two JVMs together use more CPU
   than one (189 vs 132 s at 20 VUs) and Nginx adds a hop, while k6 and PostgreSQL compete for the same
   cores. At high concurrency its tail is shorter (P99 −8 % at 1000 VUs, −8 % in the spike) because
   least-connections spreads queued requests over two pools. The second instance is for availability
   (B05: one instance down, 0 errors); more throughput would need more hardware per instance.
3. **Settlement drains faster with two schedulers.** V2-dual settles the backlog with P95 lag 3.9 s
   against 9.4 s on V1 (−59 %); V2-single is at 7.4 s.
4. **PostgreSQL is the shared limit in mixed loads**: from 100 VUs on, it uses more CPU than the
   application (both instances together for V2-dual) in every mixed run of every version.
5. The V1 read-heavy point (P95 181.8 ms, P99 204.5 ms) is slower than in Member 1's earlier session
   (169.3 / 182.0 ms) on the same notebook type. Different sessions are not comparable; every comparison
   above is within this one session.

Raw output: [evidence/b06-kaggle-benchmark.txt](evidence/b06-kaggle-benchmark.txt) (session, exit codes,
all medians and spreads). The raw k6 samples (709 MB) stay in the notebook output.
