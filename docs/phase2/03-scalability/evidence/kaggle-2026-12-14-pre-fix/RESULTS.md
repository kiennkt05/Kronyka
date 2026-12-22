# V3 Kaggle baseline before workload corrections

**Diagnostic evidence only. V3 acceptance remains open.** The first full C06
run used application commit `164342b` and the original workload protocol.
The later protocol 2 runner changes how clients generate traffic and how
success is counted. Repeat both sides under the same protocol before
attributing a performance change to the application.

## Environment and method

The runner recorded 04:38:32–11:02:41 UTC on December 14, 2026 (6 h 24 min 9 s).
The CPU notebook shared 4 vCPUs and 30 GiB across the load generator and
services. It used Temurin 25.0.5.1, PostgreSQL 18.7, Redis 7.4.2, Nginx 1.30.0
and k6 1.6.1. The single JVM had a 1 GiB heap ceiling and 10 database
connections. Each dual JVM had a 512 MiB ceiling and five connections.
Regular workloads used 30 seconds of warm-up and 60 seconds of measurement.
Functional tests, ramping loads and recovery used separate schedules.

The private input bundle had SHA-256
`4a379e1e8b863c1c7464e44aac9d5b8d69224da68463c9c77b5d081bf7b89ac8`.
The recorded tooling manifest had SHA-256
`d31a3f082fbe443e47cb5b355be4cee3793e358c8880b690a1d3b83cc4647aad`.
See [session metadata](session.txt) for all application revisions.

## Three rounds of 82 runs

| Mode | k6 exit 0 | k6 exit 99 |
|---|---:|---:|
| V0 | 6 | 0 |
| V1 | 32 | 1 |
| V2 single | 31 | 2 |
| V2 dual | 42 | 0 |
| V3 direct | 42 | 0 |
| V3 cache | 27 | 15 |
| V3 limiter | 3 | 0 |
| V3 bulkhead | 0 | 3 |
| V3 final | 15 | 27 |
| **Total** | **198** | **48** |

The runner completed all 246 attempts. Exit 99 records a threshold breach.
The [audit](audit.json) lists the excluded runs. An empty issues list means
the expected evidence was present. Modes covered different workloads, so
their overall pass rates cannot rank performance. The recorded totals show
zero dropped iterations, zero database deadlocks and ten request timeouts,
all at 1,000 VUs (one V1, two V2 single and seven V3 cache).

## Findings and limits

- V3 cache returned 21,431 HTTP 503/2013 responses across mixed VU and spike
  tests, including 309 at 20 VUs. The cache rejection counter matched this
  total. It combines several rejection paths. Instrument the individual
  causes before tuning concurrency or wait limits.
- V3 final returned 2,155,269 HTTP 429/1010, 3,625 HTTP 503/1011 and 36
  HTTP 503/2013 responses. Investigate admission availability separately
  from quota denials. Shared identities and unpaced traffic drove quota
  pressure. Each backlog run completed only 13 of 60 lifecycle attempts.
  This does not establish the throughput of the settlement workers.
- V3 bulkhead returned 46 HTTP 503/1009 responses across three login spikes.
  Protocol 1 classified these controlled refusals as failures. Retest
  saturation, auction goodput and recovery separately.
- Across modes, 258 verification requests received HTTP 429. Protocol 1
  could count a successful write as incomplete when its subsequent read
  failed. Client-observed settlement lag includes sequential polling.

| Median of three accepted Dutch price P95 values (ms) | Cold | Hot |
|---|---:|---:|
| V3 direct | 2.873 | 2.815 |
| V3 cache | 3.984 | 2.112 |
| V3 final | 4.587 | 3.096 |

The cold and hot streams used different key distributions. Repeat with
identical keys before choosing a TTL. The initial resource measurements
also include preparation and warm-up.

## Evidence

The [recomputed report](benchmark.txt) separates accepted latency and
rejections by phase and endpoint. It uses the original session's exported
aggregates. It does not reclassify protocol 1 failures. The [per-run review](run-review.csv)
counts all request phases. See [accepted latency](accepted-latency.csv) and
[response codes](rejection-codes.csv) for phase-specific measurements.
Keep raw archives and original k6 summaries private because setup data
contains benchmark tokens.
