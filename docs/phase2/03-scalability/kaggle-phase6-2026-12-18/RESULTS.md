# Phase 6 acceptance on Kaggle, 18 December 2026

[Private notebook version 1](https://www.kaggle.com/code/nguyenphihung7a/kronyka-phase6-f405372/versions/1)
ran both policies on the same four-vCPU, 30 GiB worker. Two application replicas,
PostgreSQL, Redis cache, Redis admission, Nginx and k6 shared the machine.
[Provenance](provenance.json) includes software versions, application and bundle
hashes, effective settings, UTC intervals and private archive hashes.

## Decision

Keep the [Phase 5 profile](../PHASE5.md) for this topology. All four repetitions at
each operating point passed. No timed 503, quota rejection, dropped iteration,
timeout or failed verification occurred at those points after tuning. Higher
loads still cause refusals. The four operating points are separate experiments.
Do not sum them into a simultaneous service guarantee.

| Offered load per second | Goodput/s before → after | P95 ms | P99 ms | 429 total | CPU seconds | Redis EVAL µs | SQL calls/s | Recovery observation s |
|---|---|---|---|---|---|---|---|---|
| Read 300 | 258.30 → 300.01 | 26.85 → 27.35 | 29.62 → 30.71 | 10,008 → 0 | 123.80 → 134.68 | 79.07 → 83.97 | 422.68 → 483.61 | 6.61 → 6.54 |
| Write 70 | 31.41 → 70.00 | 8.73 → 8.00 | 11.41 → 9.97 | 9,272 → 0 | 40.70 → 52.09 | 85.47 → 88.46 | 193.43 → 426.72 | 4.26 → 4.73 |
| Mixed 200 | 172.07 → 200.01 | 21.06 → 19.67 | 23.99 → 22.77 | 6,676 → 0 | 102.10 → 108.43 | 90.00 → 88.31 | 424.60 → 598.31 | 5.63 → 5.75 |
| Login 15 alongside price 10 | 15.02 → 15.01 | 125.60 → 108.65 | 137.94 → 117.36 | 0 → 0 | 103.70 → 103.05 | 91.29 → 83.38 | 36.85 → 36.90 | 13.48 → 13.42 |

Both 503/1011 and 503/2013 were zero in **every** measurement, including
overload. At 300 reads/s more requests reached the database and read latency
rose slightly. At 70 writes/s the extra completions more than doubled SQL calls.
The higher goodput comes from admitting more work. At 250 reads/s, which both
policies passed, P95 rose from 25.66 to 26.41 ms. The experiment does not
establish a universal latency improvement.

## Overload and recovery

| Offered load/s | 429 before → after | 503/1009 before → after | Goodput/s before → after |
|---|---|---|---|
| Read 350 | 22,010 → 10,010 | 0 → 0 | 258.30 → 308.31 |
| Write 90 | 14,095 → 5,824 | 0 → 0 | 31.28 → 65.73 |
| Mixed 250 | 10,451 → 799 | 0 → 0 | 206.49 → 246.67 |
| Login 20 | 1,087 → 1,088 | 4 → 0 | 15.48 → 15.48 |
| Login 40 | 5,886 → 5,887 | 87 → 31 | 15.13 → 15.37 |

All 429s matched code 1010, Retry-After validation and per-quota counters.
At 40 offered logins/s, login P99 rose from 188.90 to 213.23 ms while the price
stream held 10.02/s and price P99 moved from 9.15 to 9.24 ms. Busy responses
remain a cost of this overload point. The 90/s write stream completed fewer
operations than at 70/s because rejected prerequisites can prevent later calls.

All price probes succeeded. The probe waits two seconds after analysis begins
its recovery check. Its own duration is near 2.00 s in both configurations.
The table gives a conservative bound from the last measured HTTP timestamp
through point completion, allowing one second for timestamp truncation. For
login it gives time to the first successful recovery response including the
planned 12 s pause. Exact earliest readiness between probes is unknown.
At 40 logins/s the first recovery success took 13.47 → 13.28 s. All 248/248
before and 249/249 after recovery logins passed across measured points.

## Evidence and interpretation

- [Direct comparison](comparison.csv) covers 12 targets per policy with four
  repeats, 30 s warm-up and 60 s measurement. [Point ledger](points.csv) also
  includes ten ramp points. The separate smoke passed. The raw streams and
  checkpoints were audited against both replicas. The 96 target windows
  contain 451,795 before and 485,022 after HTTP attempts with zero drops.
- Keep runner outcomes intact. Before tuning 24/48 windows passed all thresholds.
  After tuning 36/48 passed. The other 12 are the three deliberate non-login
  overload levels repeated four times. The generic k6 check treats a 429 as
  failure. These and the 24 baseline failures are rejection diagnostics only.
  They are excluded from clean capacity claims. For the first three operating
  rows baseline latency describes only accepted requests in rejected traffic.
  The login scenario explicitly allows validated overload responses.
- Counts are totals. Other figures are medians of four run statistics.
  Goodput counts completed business operations. P95/P99 cover accepted work
  requests. Login rows here isolate login from price. CSV work metrics include
  both streams and provide endpoint columns separately. CPU seconds sum sampled
  process deltas including the generator and monitor, excluding the cgroup row.
  Redis latency is mean server command time per run, excluding transport.
  Database load includes monitoring queries. SQL calls are not CPU utilization.
- [Business checks](business.csv) ran after mixed load under each profile.
  Each of four Dutch races per policy produced one winner among eight buyers
  and seven expected conflicts. All four five-auction Vickrey batches per
  policy verified the winner, second price and settlement. These dedicated
  checks are separate from the arrival-rate measurements.
- The [driver](../../../../src/test/k6/profile/phase6.py) ran inside the private
  notebook. Read and mixed ran baseline first, write and login tuned first.
  Use the archived bundle and notebook for exact replay. The notebook adds the
  driver and hashes the effective profile before each group. The pinned JAR
  is identical. Keep raw archives private. Validate extracted directories with
  python src/test/k6/profile/audit_calibration.py PATH_TO_CALIBRATION_RESULTS.
