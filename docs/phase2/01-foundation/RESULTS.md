# Phase 1 results

## Codex Cloud environment

The V0 source was `12b4314157a22f0b18f1a0931a61eac363e23cce`. The V1 application
was built from `502da0b5a19bb5c50c02a3f297dd8b292c5cd32a`. The Cloud executor
ran Debian 13 on an AMD EPYC 9V74 with 5 visible logical CPUs, a 4-CPU cgroup quota,
and a 16 GiB cgroup memory ceiling. App and load generator shared this allocation.
Both apps used Eclipse Temurin 25.0.5.1+2, Gradle 9.8.0, and a 256 MiB initial and
1 GiB maximum JVM heap. PostgreSQL 18.7 used `postgres:18-alpine` at
`sha256:0115267ab5a509022df9319c77be365cef335adb71556c75f60f5360ee247e71`.
The load generator was k6 v1.6.1.

## Kaggle comparison

The run manifests record an Intel Xeon at 2.20 GHz with four logical CPUs, a
4-vCPU cgroup quota and a shared 30 GiB memory ceiling. The notebook ran native
PostgreSQL 18.7 from conda-forge (build `h11d9da8_3`, collation `C`), Temurin
25.0.5.1+2 and k6 v1.6.1. The V0 application came from
`12b4314157a22f0b18f1a0931a61eac363e23cce`. The V1 application and the benchmark
harness used `ab2d64b20e27f430ee470e44790ce6ab18206a8d`.

All six read-heavy repetitions used 100,000 auctions, an 80% hot-key ratio,
20 allocated VUs, a 30 s warm-up, a 60 s measurement and a fixed arrival rate
of 50 operations/s. The seed file checksum matched the harness commit and was
identical across repetitions. Both smoke tests and all six warm-ups and measured
runs exited successfully. V0 completed 9,001 measured operations, and V1
completed 9,002, with zero failed checks, dropped iterations, request timeouts
or unexpected failures.

The following percentiles are from the raw k6 work-phase samples. The latency
CSV and counters reproduced exactly from those samples.

| Version | Repeat | Completed | P50 (ms) | P90 (ms) | P95 (ms) | P99 (ms) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| V0 | 1 | 3,001 | 3.059 | 170.499 | 185.810 | 242.680 |
| V0 | 2 | 3,000 | 2.316 | 167.532 | 181.401 | 217.952 |
| V0 | 3 | 3,000 | 2.170 | 166.322 | 179.678 | 202.176 |
| V1 | 1 | 3,001 | 2.849 | 60.707 | 171.704 | 189.400 |
| V1 | 2 | 3,000 | 2.190 | 64.060 | 164.261 | 180.323 |
| V1 | 3 | 3,001 | 2.191 | 59.477 | 169.341 | 181.984 |

Each table value below is the median of the three run-level percentiles in milliseconds.

| Workload / endpoint | V0 P50 | V1 P50 | V0 P95 | V1 P95 | V0 P99 | V1 P99 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| All measured reads | 2.316 | 2.191 | 181.401 | 169.341 | 217.952 | 181.984 |
| Auction list | 92.266 | 26.978 | 204.463 | 179.520 | 276.111 | 191.248 |
| Auction detail | 2.237 | 2.085 | 3.306 | 2.701 | 7.663 | 5.944 |
| Dutch price | 2.152 | 2.089 | 2.674 | 2.485 | 5.490 | 3.146 |

Overall P95 decreased by 6.6%, overall P99 by 16.5%, and auction-list P99 by
30.7%. All six runs sustained the configured arrival rate, so the comparison
measures latency at that load. The measured improvement applies to V1 with
both the pagination index and quieter SQL logging.

The PostgreSQL statement timings below are the medians of the three per-run
mean execution times from `pg_stat_statements`, in milliseconds.

| Database query | V0 ms | V1 ms |
| --- | ---: | ---: |
| Unfiltered first-page data | 29.591 | 0.054 |
| Unfiltered deep-page data | 78.609 | 17.580 |
| Filtered deep-page data | 142.701 | 136.927 |
| Filtered exact count | 40.923 | 27.671 |
| Unfiltered exact count | 10.084 | 9.189 |

Filtered deep pagination remained the most expensive statement by execution
time. PostgreSQL reported zero shared block reads for these five query shapes
in every measured run.

The source archive is `kronyka-results.QhqQco.tar.gz` with SHA-256
`00f3659a94283607a4d638700339f5e802e3efd3ea690c32ccbb7135979a6e6e`.
It contains the manifests, raw points, summaries and database snapshots for
the eight runs. The separate failed legacy Docker cell is outside the measured
comparison.

## Codex Cloud comparison

The selected repeat used the read-heavy suite, 100,000 auctions, 80% hot-key ratio,
50 scheduled iterations per second, 20 allocated VUs, a 30 s warm-up, and a 60 s
measurement. Each load iteration performed one checked API request. SQL logging
was on for V0 and off for V1, with a separate V0 run with logging disabled. V1
used the pagination index. Each version used the same heap, instance, seed, and
workload. The numbers are Cloud results under this particular load and dataset.

The valid repetitions were `v0-r2`, `v0-r3`, `v0-r4`, `v1-r1`, `v1-r2`,
and `v1-r3`. All six completed 3,001 operations (approximately 50/s) with
zero dropped iterations, missing prerequisites, timeouts, or unexpected failures.
The initial V0 repetition reached its k6 gates but the runner exited during
artifact collection after a script edit. It is retained as `v0-r1` and excluded
from the comparison.

Values below are the median of the three run-level percentiles in milliseconds.

| Workload / endpoint | V0 P50 | V1 P50 | V0 P95 | V1 P95 | V0 P99 | V1 P99 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| All measured reads | 2.15 | 1.90 | 100.66 | 97.72 | 125.95 | 116.59 |
| Auction list | 58.15 | 14.05 | 120.91 | 111.26 | 143.67 | 131.67 |
| Auction detail | 2.07 | 1.75 | 6.13 | 4.23 | 13.61 | 10.72 |
| Dutch price | 1.64 | 1.58 | 4.17 | 3.05 | 11.51 | 7.75 |

The overall P95 ranges overlap (95.82–105.13 ms for V0 and 93.74–99.74 ms for V1).
The list P50 ranges were 54.46–63.98 ms for V0 and 13.82–15.23 ms for V1.
The V0 logging-off control had a list P50 of 57.51 ms and all-read P95 of
97.58 ms. A single logging-off run cannot establish a logging latency effect.
The workloads were rate-limited at 50 per second, so these results do not
measure a new throughput ceiling.

The query statistics distinguish the operations combined under `auction_list`.
The numbers below are medians of PostgreSQL's per-run mean execution time.

| Database query | V0 ms | V1 ms |
| --- | ---: | ---: |
| Unfiltered first-page data | 15.40 | 0.17 |
| Unfiltered deep-page data | 53.12 | 7.71 |
| Filtered deep-page data | 83.63 | 80.42 |
| Filtered exact count | 15.21 | 15.98 |
| Unfiltered exact count | 4.69 | 4.72 |

Filtered deep pagination remains the largest measured SQL cost. The index changes
the execution of the unfiltered sort, and the exact count still runs separately.

## V0 authentication profile

With 20 VUs, an isolated 60-second registration/login run completed 3,156
checked operations (52.3/s) with 658.68 ms P95, zero timeouts, and zero
unexpected failures. BCrypt's key schedule accounted for 98.61% of sampled
hot methods. Process CPU peaked at 97.7% of the effective allocation. The
Hikari pool reached its 10-connection limit with up to 7 pending connections
and no observed connection timeouts. The 12 measurements included idle
samples and showed roughly 187–319 MB of JVM memory in use and a maximum
observed GC pause of 16 ms.

The profile supports keeping BCrypt unchanged and identifies password hashing
as the CPU cost in this auth-only workload. It does not establish the cost of
repeated JWT parsing in a protected business workload or exclude pool pressure
under other mixes. The default pool, coroutine boundaries, and scheduler delay
are unchanged.

## SQL probes

The query harness reproduces first and deep pages, the filtered page and exact
count, the settlement scan in custom and generic prepared plans, index storage,
and WAL for 1,000 representative inserts. It uses distinct PostgreSQL benchmark
containers and also probes the top-two query and its tie behavior. These are
median PostgreSQL execution times from three probes in milliseconds.

| Auctions | First page V0 → indexed | Deep page V0 → indexed | Filtered deep V0 → indexed |
| ---: | ---: | ---: | ---: |
| 1,000 | 0.277 → 0.046 | 0.388 → 0.114 | 0.274 → 0.346 |
| 10,000 | 2.184 → 0.058 | 3.481 → 0.700 | 2.273 → 2.634 |
| 100,000 | 16.679 → 0.093 | 35.998 → 6.396 | 30.504 → 34.660 |

PostgreSQL replaced the sort with an index scan for unfiltered pages. The
filtered probe still sorted with the existing type/status index. At 100,000
auctions the new index took about 4.1 MB and increased measured insert WAL
from 349,360 to 451,380 bytes per 1,000 rows. Median execution time for that
insert probe rose from 10.43 to 11.10 ms. That trade-off and the mixed
filtered-page results support a targeted index, with exact counting retained.

At 100,000 auctions the partial settlement candidate reduced median custom
plan execution from 9.409 to 0.052 ms when added to the pagination index. The
generic prepared plan still used the type/status scan, at 13.094 ms with the
candidate versus 10.960 ms without it. The partial settlement index was
excluded from the migration.

The top-two bid probe reduced median query time from 0.105 to 0.034 ms at
100 bids, from 0.388 to 0.053 ms at 1,000 bids, and from 4.418 to 0.054 ms at
10,000 bids. The fixtures also had three revealed bids with the same leading
amount and exact creation timestamp. Neither query has a defined winner at
that tie boundary, so the V1 code retains the full domain calculation.

## Regression and release

The Gradle `test` and `bootJar` commands passed for both versions. V0
had 183 passing and 5 skipped tests. V1 had 185 passing and 5 skipped tests.
Run the test suite with its normal H2 configuration in a clean shell. The
deployment's exported benchmark profile would otherwise override test settings.

V0 and V1 passed smoke against PostgreSQL. The `/v3/api-docs` documents have
the same 12 API operations and match after excluding the listener URLs.
The PostgreSQL migration test observed the index as valid, absent after
rollback, and valid again after reapplying. Anonymous Actuator metrics
returned 401 on the loopback management listener.

All seven V1 scenarios passed. The Dutch race observed one sale and seven
expected HTTP 409 responses. The 60-auction Vickrey backlog passed every
winner, runner-up, and second-price assertion. The median observed settlement
lag was 2.74 s and the maximum was 7.91 s. Short 5-second mixed probes passed
at 20, 100, 500 and 1,000 VUs, and a 100-VU spike passed. These probes check
scenario behavior and are separate from the sustained comparison.

The unmodified Compose build encountered Cloud proxy CA and network restrictions.
Both images built and produced training caches using the existing AOT runtime
stages with a temporary build setup for the trusted CA and a populated Gradle
cache. V1 started under Compose with PostgreSQL and returned healthy, OpenAPI,
and Scalar responses.

The Cloud evidence archive includes raw k6 points, per-run manifests and
summaries, PostgreSQL plans and statistics, a sanitized JFR recording, and
the Actuator samples. The working branch is local. The team can use the Phase 1 handoff to review and
merge it after acceptance. The V1 release tag belongs on that accepted merge.
