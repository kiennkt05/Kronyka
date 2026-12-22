# C05 · Replacement pair and saturation trials

All times in the JSON manifests are UTC. The runs started on December 13 in Vietnam.
These tests used the original application JAR from f334e4e, one replica, two CPUs,
1 GiB of RAM, PostgreSQL 18, cache off, and no distributed rate limiter.
The [original run](../auth-spike-2026-12-09/RESULTS.md) remains intact.
The [runner and verification procedure](../../../../src/test/k6/scenarios/README.md)
record the exact commands. The stored hashes identify the original JAR and k6 script.

## Three matched pairs at 20 logins/s

The [replacement](replacement.json) repeats pair 1 in full with fresh fixture IDs.
Pairs 2 and 3 come from the [original bundle](../auth-spike-2026-12-09/measurements.json).
Image IDs, CPU and memory limits, script and application hashes match. All six selected
runs have zero drops, timeouts and unexpected responses. Each spike lasts 60 seconds.
The table reports the median of three run-level values for each mode.

| BCrypt bulkhead | Auction goodput/s | P95 ms | P99 ms | Successful logins | 503/1009 |
|---|---:|---:|---:|---:|---:|
| Off | 10.02 | 16.63 | 25.06 | 1201 | 0 |
| On | 10.02 | 16.77 | 30.87 | 1201 | 0 |

Both modes sustain the target. These results do not establish a latency benefit.
The old failed pair is excluded from these medians.

## Saturation at 60 logins/s

The following trials use the enabled bulkhead with two permits and a 100 ms wait.
They are separate from the matched comparison. Each has an independent price stream
at 10/s. CPU limits, timeouts and the maximum of 64 VUs per scenario are unchanged.

* Default JVM scheduling, 12 preallocated VUs per scenario, in the replacement bundle.
  The spike dropped 14 reads and 1730 logins with 32 timeouts and zero 503/1009.
  Recovery dropped four reads and had three unexpected responses. The k6 exit was 99.
* [Four scheduler carriers, 12 preallocated VUs](diagnostic.json). The spike produced
  2044 responses with 503/1009, zero timeouts and two dropped logins. The k6 exit was 99.
* [Four scheduler carriers, 40 preallocated VUs](saturation.json). All phases passed
  with zero drops, timeouts and unexpected responses. The k6 exit was zero.

| Phase | Auction goodput/s | P95 ms | P99 ms | Successful logins | 503/1009 |
|---|---:|---:|---:|---:|---:|
| Baseline | 10.02 | 4.75 | 6.80 | 121 | 0 |
| Spike | 10.02 | 3.54 | 4.98 | 1767 | 1834 |
| Recovery | 10.02 | 4.28 | 5.18 | 121 | 0 |

The successful trial demonstrates rejection and recovery with the stated test JVM
settings. It does not establish that the default scheduler can handle 60 logins/s.
Deployment scheduler settings remain unchanged.

The first attempt overlapped other local Docker checks. The host was shared during
development. Results support functional diagnosis only. These trials do not isolate
a single cause of the timeouts. Do not extrapolate to two replicas or set production
thresholds from these measurements.
