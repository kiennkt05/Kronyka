# P03 client distribution check on Docker

The [aggregate evidence](clients.csv) covers the identity-sensitive workloads.
Both quick runs used the same V3 application JAR as the [admission check](../admission-2026-12-15/RESULTS.md).
The SHA-256 was `4ae460a6a0fd7881f8667e6a4121fdfe917ff495f263faec560261432db2f6da`.
The isolated Linux container had a four-CPU quota, 4 GiB RAM, two JVMs, Nginx,
PostgreSQL, Redis and k6 sharing those resources. All V3 Final protections were on.
No quota, proxy trust rule, pacing or k6 threshold was adjusted.

## Quick control

At 50 anonymous reads/s over 20 seconds on 10,000 fixtures, protocol 2 used
one IP and returned 672 HTTP 429s out of 1,001 requests. Protocol 3 returned
zero out of 1,001. Redis observed all 20 intended sources and no others.
The historical row leaves the observed count empty because protocol 2 did
not sample source identities. The protocol 3 quick audit recorded 13/13
successful runs with zero exclusions and zero audit issues.

## One local round with full workload windows

A disposable runner copy selected only the eight rows below from the
[protocol 3](../KAGGLE.md) full matrix, restricted to V3 Final and one round.
Warm-up lasted 30 seconds. Measurement lasted 60 seconds plus 16 seconds of
ramps for the spike. Read-heavy used 100,000 fixtures. Counts include all
timed HTTP attempts, including prerequisites and verification. Active counts
come from anonymous Redis key matches or VUs selecting their validated account.
The arrival executor used 20 VUs from a pool of 100. It completed the schedule.
No iterations were dropped in any row. Actuator limited counts matched HTTP 429
counts in every row. Redis recovery probes passed.

| Workload | Active / pool | HTTP attempts | 429/1010 | 429 share | k6 exit |
|---|---:|---:|---:|---:|---:|
| Read-heavy | 20/20 IPs | 3,001 | 0 | 0% | 0 |
| Mixed 20 | 20/20 | 1,488 | 0 | 0% | 0 |
| Mixed 100 | 100/100 | 7,434 | 0 | 0% | 0 |
| Mixed 500 | 500/500 | 31,241 | 12,676 | 40.57% | 99 |
| Mixed 1,000 | 1,000/1,000 | 35,263 | 16,608 | 47.10% | 99 |
| Mixed spike | 500/500 | 33,988 | 11,934 | 35.11% | 99 |
| Mixed arrival | 20/100 | 7,428 | 14 | 0.19% | 99 |
| Write-heavy | 100/100 | 7,978 | 4,360 | 54.65% | 99 |

Exit 99 indicates failed k6 thresholds. Exclude those five runs from performance
comparisons. Mixed 1,000 also recorded 325 HTTP 503/2013 and 21 request timeouts.
The spike recorded 45 HTTP 503/1011 and 24 HTTP 503/2013. These are separate
from the rate-limit totals. The CSV includes failed prerequisites and verification
counts, which can overlap with HTTP failures.

The historical Kaggle run used different traffic and resources. Only the local
quick anonymous control isolates the source-IP change. Protocol 2 already
allocated distinct authenticated clients. Protocol 3 checks that allocation
and participation. Shared read and write budgets still apply. These counts
cannot identify the exact exhausted bucket. Reserve calibration for the final
multi-round benchmark.
