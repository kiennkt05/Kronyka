# Dutch price admission under mixed traffic · 2026-12-15

**Local diagnostic, performance targets partially met.** The change removes Redis I/O
from the price DB permits. Saturation still returns HTTP 503 with code 2013.
The dominant remaining limit was the wait for a DB permit. The fixed arrival
case completed without these refusals on both builds.

## Paired workload

The [per-run measurements](measurements.csv) include threshold exits, counts,
accepted latencies, error codes, sample peaks and resource use. Each value below
is a median of three runs, before → after. The refusal denominator is all checked
`dutch_price` requests in the work phase, including unsuccessful ones. Successful
price reads match HTTP 200, result code 1000, the requested ID and the fixture
price. Goodput uses successful work per scheduled second. Price percentiles
exclude failures and use linear interpolation within each run.

| Mixed workload | Price 503/2013 (%) | Price reads/s | Business completions/s | Price P95 (ms) | Price P99 (ms) |
|---|---:|---:|---:|---:|---:|
| 20 VUs | 2.51 → 0.10 | 88.20 → 118.65 | 320.90 → 424.10 | 84.82 → 77.53 | 102.39 → 89.38 |
| 100 VUs | 13.59 → 10.92 | 152.23 → 169.43 | 605.13 → 657.63 | 70.36 → 78.11 | 191.74 → 200.79 |
| 500 VUs | 20.64 → 18.44 | 127.75 → 147.43 | 541.70 → 612.32 | 66.89 → 68.14 | 820.93 → 698.63 |
| 1,000 VUs | 20.94 → 21.45 | 118.07 → 141.25 | 493.92 → 583.43 | 69.00 → 67.34 | 1683.32 → 1396.85 |
| Spike to 500 | 16.95 → 16.66 | 132.80 → 146.55 | 544.07 → 599.26 | 66.74 → 66.40 | 705.32 → 630.72 |
| Arrival 100/s | 0 → 0 | 28 → 28 | 100.02 → 100.02 | 2.92 → 3.09 | 3.70 → 3.93 |

| Workload | All accepted work P95 / P99 (ms), before → after | App CPU seconds | Peak app RSS (MiB) | Per-node peak pending Hikari requests |
|---|---:|---:|---:|---:|
| 20 VUs | 110 / 192 → 96 / 114 | 152.02 → 136.90 | 740 → 754 | 5 → 4 |
| 100 VUs | 294 / 399 → 276 / 372 | 93.16 → 88.64 | 737 → 730 | 45 → 44 |
| 500 VUs | 1704 / 2217 → 1512 / 1990 | 87.03 → 82.53 | 839 → 873 | 245 → 245 |
| 1,000 VUs | 3786 / 4950 → 3372 / 4097 | 87.12 → 87.41 | 1039 → 1028 | 496 → 495 |
| Spike | 1616 / 2287 → 1496 / 1978 | 105.12 → 99.51 | 1024 → 1030 | 246 → 245 |
| Arrival | 10 / 12 → 11 / 14 | 14.00 → 14.74 | 990 → 1031 | 0 → 0 |

## Acceptance and interpretation

- **20 VUs failed the zero-refusal target.** The three runs dropped from
  42, 136 and 141 refusals to 8, 7 and 7.
- **100 VUs failed the 90% reduction target.** The median ratio fell by 19.7%
  relative. Both accepted price percentiles increased.
- **500 VUs met the directional target.** Refusals fell as a fraction of reads
  and both goodput measures increased. **1,000 VUs missed it** because the
  fraction increased despite higher goodput.
- Both builds had three k6 exits of 0 (arrival) and fifteen exits of 99
  (checks and unexpected failures). Missing prerequisites also failed thresholds
  in two baseline cases and one patched case. No thresholds were relaxed.
  Both builds recorded zero dropped iterations, Hikari timeouts and DB deadlocks.
  k6 request timeouts fell from 123 to 2. No wrong price was observed.
- Across unequal request volumes, 21,484 → 23,153 work requests returned
  503/2013. Counts reconcile with the application in every run. Of the 23,153
  patched refusals, 23,049 hit the 50 ms DB wait and 104 found the queue full.
  No flight or follower cap was hit. Redis read errors fell from 211 to 104,
  and write errors from 2 to 0. A Redis error can also trigger a DB fallback.
- The highest observed price gauges per node were 2 active, 9 queued and
  11 in-flight keys. The gauges drained to zero on both nodes in every run.
  Five-second sampling can miss short bursts. The queue-full counter captures
  saturation between samples. Hikari pending includes all traffic. A price
  reader can hold a DB permit while waiting for a connection from the shared
  pool. The slowest aggregate SQL included deep filtered list queries.
- JVM CPU and RSS cover both apps. RSS is the maximum sampled sum. Hikari
  pending is the higher peak of the two nodes. Per-run CPU is sensitive to
  work volume, JVM warmup and host contention.

## Separate wait-budget experiment

One additional round used the patched JAR with
`KRONYKA_CACHE_DUTCHPRICE_DBWAITMILLIS=500` and the same VU cases.
These rows are labelled `after500` and are excluded from the comparison above.

| VUs | 503/2013 | Share | DB wait expired | Queue full | Price P95 / P99 (ms) | k6 exit |
|---|---:|---:|---:|---:|---:|---:|
| 20 | 0/7168 | 0% | 0 | 0 | 78.60 / 94.20 | 0 |
| 100 | 464/11012 | 4.21% | 195 | 269 | 278.76 / 595.65 | 99 |
| 500 | 2081/12172 | 17.10% | 924 | 1157 | 68.26 / 796.19 | 99 |
| 1,000 | 2378/11144 | 21.34% | 1100 | 1278 | 68.72 / 1405.80 | 99 |

Keep the provisional default at 50 ms. The 500 ms trial traded fewer
refusals at 100 VUs for much longer successful reads and a saturated queue.
At 1,000 VUs over a fifth of price requests still failed. Before changing
capacity, measure connection acquisition separately from SQL execution and
isolate the cost of deep pagination under the same traffic mix.

## Protocol 2 integration check

The [separate quick run](revision2.csv) used the same patched JAR, the default
50 ms budget and V3 final mode with both admission controls. The audit recorded
13/13 cases with no evidence issues. Twelve exited 0. The single-IP read-heavy
case exited 99 with 672 HTTP 429/1010 responses and remains excluded. There
were no 5xx responses or dropped iterations in the timed runs. All 60 separate
probes matched the expected responses during expiry, outage and recovery,
including controlled 503/1011 when the admission store was unavailable.

The paced 100-client mixed run completed 1,999 operations in 20 seconds,
including 560 accepted price reads with P95 3.960 ms and P99 5.283 ms.
This offered about 100 iterations/s and cannot establish capacity under
unpaced 100-VU traffic. The cold run loaded the DB 201 times for 201 reads.
The hot run served 200 reads without a DB load.

## Protocol and limits

- Local Docker with networking disabled, a shared 4 CPU quota and 4 GiB limit.
  Two Temurin 25 JVMs, five Hikari connections per JVM, PostgreSQL 18.7, Redis
  7.4.2, nginx and k6 1.4.2 ran together. No remote runs. Cache on, terminal
  cache, limiter and BCrypt bulkhead off for this isolation test.
- Baseline JAR at `164342b`, SHA-256
  `d445676bcc8b3df3680df349f21da7f523e60e9dc870982af095042514311893`.
  Patched working tree based on `bf99224`, SHA-256
  `a87ef5ca89b1b7d7ee25b6a1e3a67ae798aa2c33b04f1307eea5cbd2889e7829`.
  The two commits have identical `src/main` trees before the local changes.
- The local runner selected the six original shared-client mixed workloads
  from the V3 cache mode with extended metric collection. Both sides used
  identical script hashes and seed, 10,000 records, 80% hot selection, empty
  cache at measurement start, 30 s warmup and 60 s measurements. Spike adds
  1 s ramp up and 15 s down. Each round starts new replicas.
- Baseline rounds ran first. The host also performed development and Gradle work
  during part of the baseline, especially its slower first round. Closed-loop
  throughput, query costs and warmed state varied. These measurements describe
  local symptoms and do not establish a causal throughput improvement.
- Regression tests paused Redis recheck and publication separately. Both tests
  reproduced `PriceReadBusy` on the original code and passed on the patch.
  The PostgreSQL and Redis integration test held publication while a separate
  price load, purchase and settlement completed. Gradle ran 346 tests with
  zero failures or skips and built the boot JAR. Fourteen Python tests passed.

Local verification used disposable loopback PostgreSQL and Redis instances,
with `KRONYKA_PG_TEST_URL`, `C02_REDIS_PORT` and `C02_MEASURE=true` set.
The Gradle init script only redirected the output JAR. The lab copies, raw
measurements and local scripts below are ignored build artifacts. The CSVs
contain aggregate results only.

```powershell
.\gradlew.bat --offline --console=plain --max-workers=2 -I build/cache-fix/dest.gradle test bootJar
python -m unittest discover -s src/test/k6/profile
python build/cache-fix/compare.py before after after500
python build/cache-fix/audit.py
python build/cache-fix/quick.py
python src/test/k6/profile/check_c06.py build/cache-fix/revision2/out/kronyka-c06-results.5ltzpxg4
```
