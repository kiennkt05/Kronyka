# V3 acceptance and final Kaggle comparison, 19 December 2026

## Scope

The [Phase 6 decision](../kaggle-phase6-2026-12-18/RESULTS.md) fixed the
[profile](core/phase5.env) before Phase 7. The four independent operating
points were 300 reads/s, 70 writes/s, 200 mixed iterations/s and 15 logins/s
with a separate price stream. They do not constitute a combined capacity claim.
See [cache policy](../../adr/ADR-005-cache-aside.md) and
[admission policy](../../adr/ADR-006-overload-protection.md) for defaults,
TTL, burst and refill choices, BCrypt limits and rollback.

| Private version 1 output | Workloads | Evidence |
|---|---|---|
| [Core](https://www.kaggle.com/code/nguyenphihung7a/kronyka-phase7-core/versions/1) | Smoke, normal traffic, cold and hot price, single-source login | [Runs](core/measurements.csv), [audit](core/audit.json), [hashes](core/hashes.json) |
| [Login](https://www.kaggle.com/code/nguyenphihung7a/kronyka-phase7-login/versions/1) | Multi-source login and independent price reads | [Runs](login/measurements.csv), [audit](login/audit.json), [hashes](login/hashes.json) |
| [Scale](https://www.kaggle.com/code/nguyenphihung7a/kronyka-phase7-scale/versions/1) | VU sweep, spike, fixed arrival, writes, race, settlement backlog | [Runs](scale/measurements.csv), [audit](scale/audit.json), [hashes](scale/hashes.json) |

[Reproduction](../KAGGLE.md) uses the private input
`nguyenphihung7a/kronyka-phase6-f405372-inputs`. The SHA-256 of the bundle is
`1804f58fa5ef8e0a1e730d73ee7fdbf95d1bf226466e2f90975171a200a80fb3`.
The [input manifest](core/inputs.json) pins all JARs, workload files and reset SQL.
[Session](core/session.txt) and [driver](core/environment.json) distinguish
the checkout e404502 plus the Phase 7 driver from the tested application.
The three families use the same inputs and cgroup limits. Each rotates the
version order by one position per round on one worker. Comparisons stay within
a family. Separate Kaggle sessions can have different host contention.
The split keeps the full matrix and raw streams within notebook limits.

* Temurin 25.0.5.1, PostgreSQL 18.7, k6 1.6.1, Nginx 1.30.0 and Redis 7.4.2
  share four vCPUs and 30 GiB with the application. Single uses one 1024 MiB
  maximum heap and ten DB connections. Dual uses two 512 MiB heaps and five
  connections each, with a settlement worker per JVM. No external generator.
* Protocol 3 resets the database per case. Equal fixtures, deadlines and offered
  load apply within each comparison. Values generated at runtime such as UUIDs,
  JWTs and timestamps vary. Timed tests use 30 s warm-up and 60 s work except
  the longer spike. Race, lifecycle and smoke use their own completion checks.
* V0 12b4314 retains SQL logging and the default profile. It covers smoke and
  anonymous reads only. V1 64f0d0a includes PostgreSQL changes. V2 a7175bb
  runs single and dual. V3 f405372 uses the same dual JAR in all five modes.
  Direct disables the three features. Cache enables only Dutch parameter caching.
  Limiter and Bulkhead each add one control to Cache in the auth experiments.
  Final enables both. V0 to V1 includes profile differences.

## Reading the results

[Triplets](triplets.csv) gives minimum, median and maximum across three attempts.
Use only matched rows with three eligible rounds on both sides for comparisons.
Diagnostic rows describe all three attempts, including failures. A blank means
missing or inapplicable. Per-family reports include the V1/V2-style
`endpoint-latency.csv`, `runs.tsv`, `run-counters.txt` and C06 text report.
Use the audited tables for exclusions. A successful notebook exit alone says
nothing about k6 thresholds. The private numbered archives retain raw k6 samples,
manifests, SQL, resource snapshots and logs. The audit checks archive hashes,
order, seed, limits and accepted sample counts and recomputes pooled work
percentiles per run from raw samples.

Goodput counts completed business operations per scheduled work second.
Accepted percentage uses successful work responses over observed work requests.
Prerequisites, verification and recovery can add HTTP traffic, including 429s.
Invocation counters include those phases. Dropped iterations have no HTTP
response. The login scenario counts 429 as expected while the mixed and
write scenarios count it as unexpected. Do not add 429 to the 4xx totals.
CPU is sampled process CPU seconds including infrastructure and generator.
Peak memory is sampled cgroup usage including file cache. These cover the
invocation and drain, excluding seeding and warm-up. Lock waiters and pending
connections are sampled maxima. A zero can miss a short wait.

## Normal reads

Anonymous reads use 100,000 auctions at 50/s with 20 configured addresses.
All versions delivered about 50/s. Medians of accepted work follow.

| Version | P95 ms | P99 ms | CPU s | Peak MiB | Auction SELECT calls in top 40 |
|---|---:|---:|---:|---:|---:|
| V0 | 183.470 | 239.567 | 121.08 | 4261 | 3914 |
| V1 | 171.112 | 185.503 | 86.49 | 4261 | 3914 |
| V2 Single | 173.733 | 186.102 | 88.37 | 4213 | 3924 |
| V2 Dual | 173.049 | 188.387 | 85.66 | 4541 | 3950 |
| V3 Direct | 175.707 | 196.679 | 91.81 | 4569 | 3950 |
| V3 Cache | 171.305 | 193.522 | 91.53 | 4593 | 2996 |
| V3 Final | 175.987 | 197.792 | 99.75 | 4641 | 2998 |

V1 reduced P95 by 6.7% and CPU by 28.6% versus V0. Dual replication
added memory with little change in this workload. Final saved about 24% of
the observed auction SELECT calls versus Direct but offered little aggregate
P95 improvement. List and live detail still use PostgreSQL.

| Dutch price at 10/s | Hot P95 / P99 ms | Cold P95 / P99 ms | Hot / cold auction SELECT calls |
|---|---:|---:|---:|
| V2 Dual | 2.663 / 2.925 | 2.519 / 3.025 | 649 / 649 |
| V3 Direct | 2.676 / 3.017 | 2.463 / 2.701 | 649 / 649 |
| V3 Cache | 1.876 / 2.124 | 3.508 / 4.689 | 48 / 649 |
| V3 Final | 2.759 / 3.279 | 4.124 / 4.579 | 52 / 649 |

Cache alone reduced hot P95 by 29.90%, narrowly missing the exploratory 30%
target. The three P95s ranged from 1.822 to 2.043 ms versus 2.605 to 2.764.
Observed SELECT calls fell 92.6%, exceeding the 50% goal on this proxy.
The SQL statistic includes worker queries in the top 40 and cannot establish
total database traffic. Hot Cache saw 601 hits and zero misses at the median.
Cold Cache saw zero hits, 1202 misses and 601 loads. The loader rechecks the
cache. Misses count lookups. Cold P95 rose 42.4% versus Direct. Retain direct
reads for low reuse. Admission overhead consumed the hot latency gain in Final.

## Authentication and auction availability

Login used four real accounts and a parallel stream of 10 Dutch reads/s.
The distributed notebook configured 20 loopback IPs. This experiment did
not record the observed IP histogram. Single-source Core intentionally
exercises the per-IP budget. Do not pool those populations.

| Distributed login/s | Mode | Accepted login/s | Price P95 ms | 429 | 503/1009 | Dropped |
|---|---|---:|---:|---:|---:|---:|
| 15 | V2 Dual | 15.02 | 11.307 | 0 | 0 | 0 |
| 15 | Direct | 15.02 | 12.574 | 0 | 0 | 0 |
| 15 | Cache | 15.00 | 10.703 | 0 | 0 | 0 |
| 15 | Bulkhead | 15.02 | 10.815 | 0 | 0 | 0 |
| 15 | Limiter | 15.02 | 13.357 | 0 | 0 | 0 |
| 15 | Final | 15.02 | 13.595 | 0 | 0 | 0 |
| 20 | Cache | 20.02 | 8.482 | 0 | 0 | 0 |
| 20 | Final | 15.48 | 9.278 | 271 | 0 | 0 |
| 40 | Bulkhead | 28.70 | 11.981 | 0 | 678 | 0 |
| 40 | Limiter | 15.48 | 11.012 | 1471 | 0 | 0 |
| 40 | Final | 15.27 | 9.448 | 1472 | 13 | 0 |

Counts are medians per invocation. With 40/s, Final spent 134.42 CPU seconds
versus 241.57 with Bulkhead. Final traded login throughput for bounded CPU and
kept the price stream running. Limiter used 131.35 CPU seconds. The semaphore
still saturated during bursts in Final. Login refusals differ from Redis
availability failures. At 40/s V2 Dual, Direct and Cache missed the offered
schedule in all three rounds of each notebook. Their distributed median drops
were 669, 685 and 376 respectively. These 18 runs cannot support a latency
speedup claim. See [login codes](login/rejection-codes.csv) and
[accepted endpoint tails](login/accepted-latency.csv).

## Scaling and overload

At a fixed 100 mixed iterations/s, all six versions completed three rounds
with 100% work acceptance. V1, V2 Single, V2 Dual, Direct, Cache and Final
had respective P95s of 14.128, 13.928, 14.702, 14.669, 15.044 and 16.935 ms.
Final used 57.68 CPU seconds versus 46.67 for Direct. At 100 closed-loop
users V2 Single delivered 99.93/s at 18.277 ms P95 and V2 Dual delivered
99.93/s at 19.736 ms. A second replica offers redundancy. This workload
gives no evidence of a throughput gain at fixed total resources.

V3 Final medians across attempts follow. Rows with zero eligible runs are
diagnostic observations only. P95 and P99 cover accepted requests. A fast
rejection cannot improve these percentiles directly, but it changes which
requests reach the application.

| Case | Eligible | Goodput/s | Work accepted | P95 / P99 ms | 429 | CPU s | Peak MiB | Peak pending per node |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Mixed 20 VU | 3 | 20.00 | 100% | 21.45 / 26.53 | 0 | 32.90 | 4747 | 0 |
| Mixed 100 VU | 3 | 99.92 | 100% | 21.29 / 29.44 | 0 | 90.97 | 4866 | 0 |
| Mixed 500 VU | 0 | 358.93 | 78.74% | 491.48 / 937.65 | 7374 | 221.45 | 5499 | 83 |
| Mixed 1000 VU | 0 | 360.07 | 74.35% | 2875.10 / 4842.29 | 9293 | 245.25 | 6121 | 370 |
| Mixed spike | 0 | 331.51 | 78.47% | 189.80 / 341.96 | 8687 | 253.18 | 5647 | 26 |
| Write-heavy 100 VU | 0 | 66.62 | 70.21% | 13.34 / 17.52 | 1988 | 59.03 | 5231 | 0 |

From 500 to 1000 VU observed completions barely changed while pool pressure
and latency rose sharply. The sweep brackets the first failed point between
100 and 500 VU. It does not determine the exact saturation point. The mixed
and write scripts issue extra requests to create and verify auctions. A budget
of 100 writes/s cannot serve 100 such workflows/s plus their prerequisites.

* Scale recorded 81,626 Final quota refusals. Of these 65,138 were work,
  15,241 prerequisites and 1,247 verification requests. The latter exactly
  account for the failed verification counter. These outcomes are unverified.
  The 429 responses do not establish a persisted state mismatch.
* Final returned 44 price busy responses at 500 VU and 365 at 1000 VU
  across three attempts each. Cache alone recorded 59 and 610. Pressure
  on the bounded price path remains a limitation. No timed 503/1011
  appeared in any family. None of the 409 Final price refusals were 429s.
  See [per-phase codes](scale/rejection-codes.csv).
* Scale had 21 measured threshold failures on checks and unexpected failures,
  including 12 with missing prerequisites. Five additional runs had failed
  warm-ups. The 1000 VU runs also contain transport failures outside Final.
  No thresholds were relaxed or failed attempts replaced.

## Correctness, failure and recovery

All 18 eight-buyer races reported one sale and seven expected conflicts each.
The 18 lifecycle runs completed 1,080 settlements, with 60 distinct recorded
auction IDs per run. Median database settlement P95 was 6.878 s on V1,
6.645 s on V2 Single, 4.217 s on V2 Dual, 4.695 s on Direct, 4.769 s on Cache
and 4.589 s on Final. The trigger measures the update before transaction commit.
Polling can observe the result later. The short races finished without pool
gauge samples. Their pending counts are unavailable.

Each family injected cache expiry, a 1.5 s Redis pause, disconnection and
restart independently of timed load. Cache failures preserved correct price
reads. Admission failure returned 503/1011 on all 144 injected outage requests.
Both paths passed the resumed and post-restart probes. Probe duration is request
latency. The runner allows up to 12 s for a successful check after Redis is ready
and does not log exact restart downtime. See [Core](core/probes.json),
[Login](login/probes.json) and [Scale](scale/probes.json).
The separate [Docker failover experiment](../RESULTS.md) recorded 118/118
and 112/112 correct reads while each JVM was down. Both peers returned within
16.803 and 15.788 s. A shared database or gateway outage remains a risk.

## Acceptance decision

| Family | Recorded | Eligible | Excluded |
|---|---:|---:|---:|
| Core | 156 | 147 | 9 |
| Login | 54 | 45 | 9 |
| Scale | 162 | 136 | 26 |
| Total | 372 | 328 | 44 |

All 39 normal and 19 functional groups have three eligible rounds. Of 66
stress groups, 49 have three eligible rounds and 17 are diagnostic only.
This gives 107 complete triplets. Seven eligible attempts in incomplete
groups remain outside matched comparisons. Retain the calibrated profile
for the measured operating points. Do not certify the failed overload points,
unrestricted horizontal scaling or a universal latency improvement.
The exploratory hot P95 goal remains unmet. The fixed CPU budget, loopback
traffic, short windows, generated population, host variability and sample size
limit extrapolation to production. Shared NAT and real password traffic need
separate monitoring. The [C01 through C06 review](../REPORT.md) and
[regression checks](../QA.md) cover the remaining engineering evidence.
Team approval, merge, release tag and production rollout remain separate.
