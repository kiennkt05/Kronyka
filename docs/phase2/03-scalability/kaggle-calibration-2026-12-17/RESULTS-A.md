# Kaggle calibration A, 17 December 2026

[Private run A, version 1](https://www.kaggle.com/code/nguyenphihung7a/kronyka-calibration-f405372) ran for about 3 h 4 min. The smoke test and 105 load measurements generated 1,512,469 HTTP attempts. Of 106 points, 82 passed and 24 were excluded. All records, including excluded points, passed the independent data audit.

## What the system sustained

The final configuration enabled admission, the Dutch price cache and one BCrypt slot per replica. All four attempts at each reported clean boundary passed. The next tested level triggered HTTP 429 in all four attempts. The grid brackets the onset of rejection. It does not determine an exact maximum between steps.

| Workload | Clean operations/s | HTTP attempts/s | Median P95 / P99 (ms) | First affected operations/s | Median goodput there |
|---|---:|---:|---:|---:|---:|
| Read | 250 | 250.02 | 21.96 / 24.24 | 300 | 258.32 |
| Write | 30 | 54.01 | 6.71 / 9.43 | 40 | 35.64 |
| Mixed | 100 | 124.02 | 14.33 / 16.01 | 150 | 140.34 |

Latency is the median of four per-run percentiles for successful work responses. The 60 s window follows a 30 s warm-up. Write operations include prerequisite auction creation and verification reads. Each five successful write iterations issue seven writes and two verification GETs. Thus 30 write operations/s mean about 42 write requests/s plus 12 verification reads/s. Mixed contains 70% read operations. At 150 operations/s it offers about 63 writes/s before rejections.

Without admission or caching, all four attempts passed at the top of each grid (500 reads/s, 100 write operations/s, 500 mixed operations/s). These are lower bounds on sustainable rates under those conditions. The cache-only mode passed all four top read and write trials. Two cache-only mixed 500 repeats started 30,003 and 30,005 operations versus the accepted 30,000 or 30,001. Both remain excluded even though the runner labeled the discrepancy "incomplete arrival schedule". No iterations were dropped.

## Admission and overload

The following matched probes change admission alone. The percentages use (cache-only goodput minus final goodput) divided by cache-only goodput. Rejected probes are diagnostic only. Differences include the effect of policy and cannot isolate the CPU cost of admission.

| Offered workload | Cache-only ops/s | Final ops/s | Goodput reduction | HTTP 429 |
|---|---:|---:|---:|---:|
| Read 500 | 500.02 | 258.30 | 48.34% | 14,502 |
| Write 100 | 100.02 | 31.28 | 68.72% | 4,124 |
| Mixed 500 | 500.00 | 293.37 | 41.33% | 12,709 |

The read bucket refills at 250/s and starts with 500 tokens. A fresh 60 s run therefore allows up to about 258.33/s on average. The write bucket refills at 50/s with a burst of 100. The ordinary write bucket refills at 30/s with a burst of 60. Short-window averages should not be used as continuous limits.

| Source | Read quota | Write quota | Ordinary quota | Total HTTP 429/1010 |
|---|---:|---:|---:|---:|
| Read | 33,013 | 0 | 0 | 33,013 |
| Write | 0 | 8,885 | 0 | 8,885 |
| Mixed | 7,449 | 21,605 | 356 | 29,410 |
| Total | 40,462 | 30,490 | 356 | 71,308 |

Counts include probes and repeats and depend on the chosen rates. Mixed 400 and 500 had 8 and 310 verification GETs rejected respectively. A rejected verification leaves the outcome of that check unknown. Avoid interpreting it as evidence of a failed database write.

No HTTP 503, client timeouts or dropped iterations were observed. The first seeded read after the mandatory two-second delay passed in all runs (at most 2.03 s including the delay). This establishes availability at the check, not a precise recovery time. The largest sampled k6 CPU cost was 49.15 CPU seconds per 60 s of work, approximately 0.82 cores on a 4-vCPU machine. Peak sampled k6 RSS was 239.42 MiB. No sustained load-generator bottleneck was evident within this grid. Short peaks and shared CPU contention remain possible.

## Reproduction and evidence

The tested application and input scripts came from f4053720beefd4d6bd39ed3c9261ec115217c5a4, including P01, P02 and P03. The notebook built Redis 7.4.2 serially from the pinned archive before bootstrap. Both JVMs ran Temurin 25.0.5.1 with a five-connection pool each. The container had a 4-CPU quota and 30 GiB RAM. PostgreSQL 18.7, Nginx 1.30.0 and k6 1.6.1 were used.

Use the experiment and point columns together when joining files. The smoke key is also present in the full read run. The independent audit checked data hashes, HTTP status, business counters, drops, latency, rejection codes, quota deltas and activity on both replicas. The four raw ZIPs remain private. Their checksums and session timestamps are in [provenance](a/provenance.json).

[All points](a/summary.csv) · [Quotas](a/quota-breakdown.csv) · [Errors](a/rejection-codes.csv) · [Resources](a/resource-usage.csv)
