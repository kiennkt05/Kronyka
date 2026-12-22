# C05 single-replica login spike

Run started at 20261209T093609Z (UTC). Application commit `f334e4ec02f9`.

The same four accounts and four Dutch auctions were reused. Auction reads ran at 10/s throughout the full profile. Login arrivals rose from 2/s to 20/s during the spike and returned to 2/s for recovery. Each reported phase lasted 60 seconds after a 30-second warm-up. The application was recreated for each run.

## Results by phase

Each cell shows the median [minimum, maximum] of three run-level measurements. Goodput counts successful price reads per second. Latencies are in milliseconds.

| Phase | Bulkhead | Auction goodput | Auction P95 | Auction P99 | Login successes | Login 503/1009 | Dropped GETs | Dropped logins |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| baseline | off | 10.02 [10.02, 10.02] | 5.48 [5.19, 5.66] | 6.7 [6.6, 7.67] | 121 [121, 121] | 0 [0, 0] | 0 [0, 0] | 0 [0, 0] |
| baseline | on | 10.02 [10, 10.02] | 6.74 [4.32, 17.56] | 8.24 [5.33, 28.6] | 121 [121, 121] | 0 [0, 0] | 0 [0, 0] | 0 [0, 0] |
| spike | off | 10.02 [10, 10.02] | 16.07 [11.39, 16.63] | 22.86 [13.9, 25.06] | 1201 [1201, 1201] | 0 [0, 0] | 0 [0, 0] | 0 [0, 0] |
| spike | on | 10 [9.93, 10.02] | 16.77 [14.91, 1460.99] | 30.87 [30.6, 2095.36] | 1200 [1180, 1201] | 0 [0, 0] | 0 [0, 5] | 0 [0, 21] |
| recovery | off | 10.02 [10.02, 10.02] | 3.07 [2.76, 3.22] | 4.02 [3.38, 4.38] | 121 [120, 121] | 0 [0, 0] | 0 [0, 0] | 0 [0, 0] |
| recovery | on | 10.02 [10.02, 10.02] | 3.96 [2.84, 3.98] | 4.76 [3.56, 5.28] | 121 [120, 121] | 0 [0, 0] | 0 [0, 0] | 0 [0, 0] |

## Run integrity

| Run | k6 exit | Unexpected responses | Timeouts | Dropped GETs | Dropped logins |
|---|---:|---:|---:|---:|---:|
| smoke | 0 | 0 | 0 | 0 | 0 |
| pair1-off | 0 | 0 | 0 | 0 | 0 |
| pair1-on | 99 | 0 | 0 | 5 | 21 |
| pair2-on | 0 | 0 | 0 | 0 | 0 |
| pair2-off | 0 | 0 | 0 | 0 | 0 |
| pair3-off | 0 | 0 | 0 | 0 | 0 |
| pair3-on | 0 | 0 | 0 | 0 | 0 |

## Spike comparison by pair

Each delta is enabled minus disabled. A pair qualifies for the matched comparison only when both runs passed all thresholds.

| Pair | Both runs passed | Goodput delta (GET/s) | P95 delta (ms) | P99 delta (ms) | Login 503/1009 off / on |
|---|---|---:|---:|---:|---:|
| 1 | no | -0.08 | 1449.6 | 2081.46 | 0 / 0 |
| 2 | yes | -0.02 | 0.7 | 5.81 | 0 / 0 |
| 3 | yes | 0.02 | -1.71 | 7.74 | 0 / 0 |

The integrity table includes warm-up. A nonzero exit or dropped arrivals flags a run for review. Login capacity rejections are counted separately. Goodput can differ slightly from the target at phase boundaries because it uses the actual completed request count.

The [measurement bundle](measurements.json) contains every phase, both accepted-request latency distributions' P95/P99, sample counts, application flags, resource limits and immutable image identifiers.

## Interpretation

At 20 logins/s, neither mode rejected any login with 503/1009. In the two pairs that satisfied the load target, both modes delivered about 10 valid auction GETs/s. Enabling the bulkhead changed P95 in opposite directions across those pairs and increased P99 in both. These runs do not establish a latency benefit or the rejection capacity of a saturated bulkhead.

During pair 1's enabled run, the host-side coordinator was interrupted. The k6 container continued running and the coordinator recovered its exit code and JSON using the same database and fixture. That run missed 5 scheduled GETs and 21 scheduled logins during the spike. The available evidence does not establish the cause of the missed arrivals. The three-run descriptive table includes the run; the matched interpretation uses pairs 2 and 3.
