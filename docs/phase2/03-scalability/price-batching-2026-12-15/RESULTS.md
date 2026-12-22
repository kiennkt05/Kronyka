# Dutch price reads under mixed load · 2026-12-15

**Local rejection targets met.** With connection-aware batching and a 200 ms
permit wait, all 57,085 price reads at 20 and 100 VUs succeeded. Overload
refusals remain at higher concurrency. Successful price reads became slower
at the high end, especially at 1,000 VUs.

## Comparison with the original cache

Each column compares the median of three runs on the original JAR with the
median of three runs on the final JAR. The count column sums all three final
runs. The median of the percentages can differ from the pooled percentage.
See the [original measurements](../price-cache-2026-12-15/measurements.csv)
and [batching measurements](measurements.csv).

| Mixed workload | Final 503/2013 / checked price reads | Refusal rate (%) | Accepted price reads/s | Business completions/s |
|---|---:|---:|---:|---:|
| 20 VUs | 0 / 22,835 | 2.51 → 0 | 88.20 → 128.58 | 320.90 → 459.23 |
| 100 VUs | 0 / 34,250 | 13.59 → 0 | 152.23 → 193.60 | 605.13 → 691.43 |
| 500 VUs | 661 / 33,384 | 20.64 → 1.59 | 127.75 → 181.83 | 541.70 → 664.03 |
| 1,000 VUs | 1,267 / 31,858 | 20.94 → 3.66 | 118.07 → 176.22 | 493.92 → 642.67 |
| Spike to 500 | 470 / 44,035 | 16.95 → 1.06 | 132.80 → 191.46 | 544.07 → 689.07 |
| Arrival 100/s | 0 / 5,040 | 0 → 0 | 28 → 28 | 100.02 → 100.02 |

The zero-refusal target at 20 VUs and the 90% relative reduction target at
100 VUs held in each run. Both heavy VU cases and the spike reduced the
median refusal fraction while increasing median goodput. Arrival traffic
retained its successful schedule. The comparisons use the original baseline
(`before`) and the new default (`afterBatch200`). All six directions also
hold against the previous unbatched 50 ms patch for the rejection goals.

## Latency and resource trade-offs

| Workload | Price P95 (ms) | Price P99 (ms) | All accepted work P95 / P99 (ms) | Final app CPU (s) | Final peak app RSS (MiB) |
|---|---:|---:|---:|---:|---:|
| 20 VUs | 84.82 → 76.21 | 102.39 → 90.66 | 110 / 192 → 95 / 116 | 135.86 | 748 |
| 100 VUs | 70.36 → 83.37 | 191.74 → 166.65 | 294 / 399 → 275 / 372 | 86.83 | 729 |
| 500 VUs | 66.89 → 513.57 | 820.93 → 909.91 | 1704 / 2217 → 1478 / 1973 | 83.02 | 853 |
| 1,000 VUs | 69.00 → 1268.07 | 1683.32 → 1772.83 | 3786 / 4950 → 3077 / 4110 | 82.14 | 1047 |
| Spike | 66.74 → 375.47 | 705.32 → 1011.52 | 1616 / 2287 → 1379 / 1742 | 99.80 | 1039 |
| Arrival | 2.92 → 2.83 | 3.70 → 3.50 | 10 / 12 → 10 / 12 | 13.52 | 1037 |

Accepted percentiles omit refusals. The final population includes more
cold reads that waited for a connection. A successful cold read can exceed
the 200 ms permit budget, which covers only one stage. At 1,000 VUs the
median per-node peak pending Hikari count was 495. Connection pressure
remains substantial. CPU and RSS cover both JVMs.

## What changed

One leader per price key rechecks Redis. Distinct leaders share an
Exposed SQL projection while waiting for an available connection. The loader
seals the ID set immediately before the query. Each caller receives its own
terms or domain error and publishes its own valid result after the transaction.
See [ADR-005](../../adr/ADR-005-cache-aside.md).

- The intermediate 50 ms grouped run (`afterBatch`) had two refusals at
  20 VUs in round two. The 200 ms budget cleared this gate. The longer
  setting does not improve every workload. The two configurations recorded
  2,292 and 2,398 total refusals respectively at different request volumes.
- At 100 VUs in round one, PostgreSQL recorded 79 multi-ID queries returning
  802 rows and 13 single-ID queries. This matched the application totals of
  92 queries for 815 IDs. Across the final 18 runs, 3,615 query attempts
  covered 13,161 IDs including independent follower retries. Query counts
  reconcile with PostgreSQL statement statistics plus those retries.
- Of 2,398 final refusals, 1,720 reached the distinct-key limit, 261
  timed out joining a batch, 210 timed out waiting for a DB permit and
  207 found the queue full. HTTP 503/2013 counts matched the counters.
  All active, queued and flight gauges returned to zero after every run.
- Nine k6 measurements passed. All nine 500-VU, 1,000-VU and spike
  measurements exited 99 due to failed checks and unexpected failures.
  Two list requests timed out at 1,000 VUs. No dropped iterations, Hikari
  timeouts, DB deadlocks, wrong prices or other price errors were observed.
  Every accepted price had to match code 1000, the requested ID and price 2000.

## Verification scope

The local Docker [baseline protocol](../price-cache-2026-12-15/RESULTS.md)
was reused. The same JavaScript and seed files ran with extended Actuator
counter sampling. Two replicas shared 4 CPUs and 4 GiB with PostgreSQL,
Redis, nginx and k6. Each replica kept five Hikari connections and two
price DB permits. The shared-client mixed tests used 30 s warmup and 60 s
measurement plus 16 s ramp for spike. The baseline ran earlier on the same
host. Host contention, JIT warmup and different closed-loop request counts
limit causal conclusions. No Kaggle session was used.

- Original JAR SHA-256 `d445676bcc8b3df3680df349f21da7f523e60e9dc870982af095042514311893`.
- Grouped 50 ms JAR SHA-256 `93a09c521f6ce69c38b82184d421ac53c54b0c908f3f13954a3998c9fc0d392e`.
- Grouped 200 ms JAR SHA-256 `03d17e5c26dccc30b0d02f2657a99726ffd967ba4ab4bb76864a76919d06a007`.
- Gradle `test bootJar` ran with disposable PostgreSQL and Redis, including
  349 tests with zero skips or failures. Fourteen Python tests passed.
  The grouped integration test checked two valid prices, one missing ID
  and one non-Dutch ID in a single query. Unit tests exercised group
  failure, removal of a timed-out key, retry and permit release.

## Integrated V3 check

The same 200 ms JAR ran the [13 protocol 2 cases](revision2.csv) with
rate limiting and BCrypt admission enabled. The checker found no missing
evidence or accounting issues. Twelve cases passed. Single-IP read-heavy
exited 99 with 672 HTTP 429/1010 responses and remains excluded. No timed
case recorded HTTP 5xx or dropped iterations. All 60 separate Redis probes
matched the expected results during expiry, outage and recovery.

Paced mixed traffic with 100 distinct clients completed 2,000 operations
in 20 seconds, including 560 accepted price reads with P95 3.885 ms and
P99 4.592 ms. This is a different offered load from the unpaced tests.
Cold and hot price runs each completed 200 reads with 200 and zero DB
loads respectively. The Dutch race produced one successful purchase and
seven expected conflicts. All five Vickrey settlements completed.
