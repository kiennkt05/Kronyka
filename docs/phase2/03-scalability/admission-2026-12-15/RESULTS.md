# P02 · Admission availability under load

**The local availability target passed in three rounds.** All 3,710,117 measured
HTTP requests received an admission decision. Both k6 and the summed per-node
Actuator deltas recorded zero 503/1011 responses, zero other 5xx responses
and 3,668,379 quota refusals. No request timed out and no iteration was dropped.
The 21 runs all exited 99. The original shared-client workload treats quota
refusals as failures and can miss prerequisites. These are diagnostic runs
for availability, not passing business-load benchmarks.

## Diagnosis

The [historical Kaggle audit](kaggle.csv) reconciles every one of 42 V3 Final
runs at `164342b`. Of 2,209,805 requests, 3,625 received 503/1011, 36 received
503/2013 and 2,155,269 received 429/1010. The 1,000-VU mixed case accounted
for 2,648 unavailable decisions. Server-side admission Redis snapshots showed
no rejected connections, error replies or evictions. The original catch
discarded the Jedis cause, so the precise historical split is unknown.

A diagnostic copy of that commit counted exceptions without changing the
decision. Across [four completed Docker trials](diagnosis.csv), 304,838 of
304,855 unavailable decisions came from connection pool borrow timeouts.
The remaining 17 came from socket read timeouts. Default settings used eight
connections per JVM and a 100 ms borrow wait. One PING per loan plus one EVAL
per request made each caller compete for those connections. Raising the pool
to 32 or increasing the CPU quota to eight alone left many timeouts.
Mean EVAL execution was 38–131 microseconds with no rejected or failed EVALs.
CPU throttling and nginx upstream failures varied. One additional eight-CPU
trial failed during setup with three 502s and was excluded. The local
proportions cannot be extrapolated to Kaggle.

## Intervention

The [admission dispatcher](../../../../src/main/kotlin/example/kronyka/infrastructure/security/AdmissionDispatcher.kt)
bounds the queue at 1,024 callers per replica and drains up to 64 commands
per pipeline, without waiting for a group to fill. Eight workers share eight
connections. The Lua script, identity rules and quotas are unchanged.
Each request gets its own atomic debit decision. The pool validates once per
pipeline and the application never retries an ambiguous debit.

The first pipeline build had zero unavailable decisions under healthy load
but failed the three simulated pause checks. Socket validation could span the
1.5 s pause. The final build bounds the total caller wait at 1.2 s and checks
expiry again after connection acquisition. Individual Redis timeouts are
400 ms. An already-sent command may still take effect if the caller times out.
See [ADR-006](../../adr/ADR-006-overload-protection.md).

## Final verification

[Per-run counts](measured.csv) cover the original mixed and write workloads,
including setup, prerequisite and verification phases. The local harness used
the historical JS and SQL file hashes and the same seed, VUs, ramp and duration.
Two replicas, both Redis stores, PostgreSQL, nginx and k6 shared a single
network-isolated Docker container with a four-CPU quota and 4 GiB RAM. The
Kaggle archive used 30 GiB. Each workload ran three times with a 30 s warmup
and a 60 s measurement plus the spike ramp where applicable.

| Workload | HTTP requests | Allowed | HTTP 429 | HTTP 503/1011 | Pipelines |
|---|---:|---:|---:|---:|---:|
| Mixed 20 VUs | 461,054 | 6,142 | 454,912 | 0 | 256,688 |
| Mixed 100 VUs | 608,049 | 6,143 | 601,906 | 0 | 165,322 |
| Mixed 500 VUs | 596,921 | 6,140 | 590,781 | 0 | 113,419 |
| Mixed 1,000 VUs | 564,542 | 6,137 | 558,405 | 0 | 115,384 |
| Mixed spike | 818,571 | 7,719 | 810,852 | 0 | 160,639 |
| Mixed arrival | 19,328 | 6,102 | 13,226 | 0 | 19,328 |
| Write-heavy 100 VUs | 641,652 | 3,355 | 638,297 | 0 | 180,872 |

- Across all 21 timed runs, Redis recorded 3,710,117 EVALs and 1,011,652
  PINGs. Every run independently reconciled allowed plus limited decisions
  to HTTP requests, EVALs and pipeline items. Queue gauges drained to zero.
- Outside timed traffic, all 180 probes matched the expected results.
  The admission store had to return 503/1011 during timeout and disconnect.
  The cache store had to preserve correct prices through fallback. Both
  stores recovered.
- Gradle `test bootJar` passed with 356 tests and zero skips using disposable
  PostgreSQL and Redis. Fifteen Python tests passed. Tests cover shared quotas,
  atomic debits, ordered replies, command errors, a saturated queue, expired
  callers, no replay, shutdown and recovery.
- Final working-tree JAR based on `bf99224` with SHA-256
  `4ae460a6a0fd7881f8667e6a4121fdfe917ff495f263faec560261432db2f6da`.
  No remote benchmark or deployment was performed.

## Integrated checks

The [protocol 2 run](integrated.csv) used the same final JAR. All 13 cases
recorded zero unavailable decisions, 5xx responses and dropped iterations.
Twelve passed the k6 thresholds. The shared-IP read-heavy case exited 99
with 672 HTTP 429 responses. Paced mixed traffic with 100 distinct clients
completed 1,999 operations with 2,477 HTTP requests and no refusals. The
evidence checker found no issues. Sixty additional outage and recovery
probes passed. These results cover the tested loads and time budgets only.
