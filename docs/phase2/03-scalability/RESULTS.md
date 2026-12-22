# V3 verification and measurements

The [December 14 Kaggle baseline](evidence/kaggle-2026-12-14-pre-fix/RESULTS.md)
records the first full V3 run before workload corrections. See the
[Phase 7 acceptance report](kaggle-phase7-2026-12-19/RESULTS.md) for the calibrated comparison.

The measurements below concern local integration on December 13, 2026 in Vietnam.
The [handoff](HANDOFF.md) gives the run commands.

## Post-review local checks

The [two-replica verification](evidence/review-2026-12-13/verification.json) and
[Gradle runs](evidence/review-2026-12-13/gradle.json) used the same JAR.
Both 48-client Dutch races produced one committed sale and 47 conflicts.
Cross-node cancellation went through the V3 gateway. All six B06 event types
were observed. A repeated commitment left one bidder and the Vickrey winner
paid 50,000 VND. The audit counted exactly eight terminal transitions.

| Fault or workload | Observed result |
|---|---|
| Hot and cold keys | 80 warm price requests made zero auction SELECTs. 40 concurrent cold reads took two loads across the two JVMs. |
| Data Redis paused or stopped | 48/48 correct prices. 21 fallback loads, zero pool timeouts and one recorded B06 failure after a committed sale. |
| Process exits without Compose stop | Redis SHUTDOWN NOSAVE from the other container triggered automatic restart. New run IDs, correct prices and fresh state were observed within 2.234 s for data and 1.010 s for quotas. This exercises process exit without host or network failure. |
| Quota Redis explicitly stopped | The intentional k6 negative control exited 99. All 67 unexpected outcomes were 503/1011, attributed to one of two peers, four routes and five scenarios. No iteration dropped. After manual start the first successful price was observed within 0.593 s. |
| Two-peer budgets | 40 anonymous and 87 authenticated reads passed. 50 and 73 requests respectively received 429. A sold-auction write burst produced 13 conflicts and 25 quota rejections. |
| First JVM offline and rejoining | 118/118 correct gateway reads, both peers back within 16.803 s. Settlement observed 3.984 s past deadline. |
| Second JVM offline and rejoining | 112/112 correct gateway reads, both peers back within 15.788 s. Settlement observed 17.032 s past deadline. |

The settlement observations are upper bounds. The harness issues reads and
Docker commands before checking the settled row. It does not capture the
commit timestamp. Neither surviving JVM reported a connection pool timeout.

### Matched runs with the revised quota checks

The [comparison](COMPARISON.md) uses [15 runs](evidence/review-2026-12-13/measurements.json)
from one project and image. The run order was limit, final, direct, cache,
bulkhead. Each mode had three valid trials with the workload and Docker limits
described below. There were 9,010 accepted auction reads, no unexpected
responses, no dropped iterations, no timeouts and no connection pool timeouts.
The intentional 503/1011 diagnostic probe belongs to the fault suite only.

The limiter-only and combined modes admitted 188–189 logins per measured
minute from one IP. They limited 712–713 requests per run. Admission deltas
on both JVMs matched all three phases, including warm-up and recovery.
The combined mode had a median 10.02 successful reads/s, P95 of 5.22 ms
and P99 of 6.38 ms. The direct reference had P95 of 4.95 ms and P99 of
5.70 ms. The combined mode used 0.269 CPU cores across both apps versus
0.677 for direct, with considerably fewer BCrypt tasks admitted.

Cache alone reduced median auction SELECTs from 981 to 260 (73.5%) and
P95 from 4.95 to 4.50 ms (9.1%). P99 ranged from 6.12 to 49.94 ms with
a median of 26.25 ms. Direct P99 ranged from 5.18 to 37.34 ms. The third
cache trial had 26.25 ms P99 despite zero origin loads for price terms and
no recorded cache read errors. Neither these counters nor the sparse JVM
samples establish the cause of the tail variation. The exploratory SQL
target was met. The 30% latency target was missed.

The separate [saturation run](evidence/review-2026-12-13/saturation-result.json)
offered 60 logins/s for 60 s with only the BCrypt bulkhead enabled.
There were 1,671 successful logins and 1,929 responses with 503/1009.
The JVM refusal counters increased by 964 and 965. All 601 auction reads
succeeded, with P95 of 35.27 ms and P99 of 37.25 ms. All 17 recovery logins
succeeded. No iterations dropped, timed out or returned unexpected outcomes.

## Original local series before review

The original matched run and the fault
suite use the same application image identified by SHA-256 in
[verification.json](evidence/local-2026-12-13/verification.json).
The base is `7e80d65820364433b46f96c28874a615f5929a77` plus uncommitted P3 changes.

### Correctness and recovery

A new Compose project applied both migrations and skipped them on a second pass.
A token issued before replacing both processes authenticated on each new process.
The following observations come from the final two-node verification run.

| Case | Observed result |
|---|---|
| 48 concurrent purchases with admission off | Direct and cached runs each had one sale, 47 conflicts (409/2012), one audited terminal transition and a matching winner and price on both replicas. |
| Cold and warm price key | First GET made one auction SELECT. B reused A's entry. Another 80 concurrent requests hit the same key. The 80-request window had zero auction SELECTs. Initial TTL was 596 s. |
| Cold stampede | 40 reads of one new key caused two PostgreSQL loads across the two JVMs. |
| Warm A, mutate B, reread A | Purchase and cancellation matched the PostgreSQL row. Both retained the V2 price endpoint behavior. The losing buyer did not evict the sale. |
| Vickrey lifecycle | Commit and recommit left one stored commitment. A wrong reveal gave 400/2003. Retry succeeded. The only valid bidder paid 50,000 VND. Settlement was observed 2.173 s after the deadline. |
| B06 scoped lifecycle window | One create, one cancel, one purchase, two commitments, one reveal and one settlement. The count window excludes the separate races and failure injection. |
| Cache paused, then stopped | 24/24 prices succeeded in each case. The 12-client batches took 0.439 s and 0.288 s. There were 27 fallback loads and zero connection pool timeouts. A purchase committed during the outage and one failed callback was recorded. A new cache entry was observed within 0.964 s of restart initiation. |
| Anonymous GET with changing forwarding headers | Both peers served the burst. 38 successes and 52 documented rate rejections in 0.582 s. Only one normalized IP bucket. |
| Authenticated GET | Both peers served the burst. 88 successes and 72 rejections in 0.965 s. A malformed JWT was separately refused with 401/1004. |
| Authenticated writes on an already sold auction | 13 legitimate 409 conflicts and 25 rejections with 429/1010 in 0.278 s. No second sale. |
| Quota Redis stopped | Read and purchase each received 503/1011 without retry. The auction remained active. Gateway and JVM readiness stayed available. First successful read after restart took 0.613 s. |
| First JVM stopped | 127/127 successful GETs across outage and rejoin. First renewed two-peer traffic after 18.472 s. The other worker settled a no-bid auction within 4.283 s of the deadline. |
| Second JVM stopped | 125/125 successful GETs. Traffic returned after 21.439 s. The first worker settled within 4.234 s. |
| Audit trigger | Eight expected terminal transitions in total. No duplicated terminal write. No Hikari timeout on either surviving node. |

Recovery times include Docker command overhead and polling. Worker delay is an
upper bound. The test stops replicas individually and checks gateway reads during
downtime and rejoin. It does not cover the loss of an in-flight POST. A successful
read requires the expected business value. A rejected admission never counts as goodput.

### Matched local load

Three valid cache-only repetitions reduced the median number of auction-table
SELECTs from 982 to 262 (73.3%). Median accepted read P95 fell from 5.25 ms
to 4.68 ms (about 11%). The local SQL reduction exceeded the 50% exploratory
threshold. The latency reduction fell short of 30%. All three hot loads ran
at the same offered rate. These results support a lower origin load for
repeated terms. They do not show higher maximum throughput. In this workload
only two price keys are accessed. The first cache trial needed two term loads
and the following trials needed none. Lists and live details still use SQL.
The Redis lookup, network and JWT/auth CPU costs remain on the request path
where applicable. Timing spread is material relative to the P95 difference.

The combined configuration sustained 10.00 successful reads/s at median P95
5.97 ms and P99 9.14 ms. The direct reference was 5.25 ms and 7.28 ms.
At the same offered load the combined mode admitted 188 logins and limited
713 in the median trial. Median aggregate app CPU fell from 0.727 to 0.286 cores
while total Redis CPU increased from 0.034 to 0.041 cores. Lower CPU coincides
with fewer admitted BCrypt tasks. The combined mode did not improve tail latency
over direct reads in this experiment. The extra terminal probe stays disabled
by default. No active detail or filtered list cache is recommended from these results.

The [original tables](evidence/local-2026-12-13/COMPARISON.md) use [per-run measurements](evidence/local-2026-12-13/measurements.json).
A separate [saturation case](evidence/local-2026-12-13/saturation-result.json) raises
only the login rate to 60/s with the BCrypt bulkhead alone. It recorded 1,465
successful logins and 2,136 capacity rejections (503/1009). The two JVMs reported
1,055 and 1,081 rejections respectively. Sampled active BCrypt peaked at one
per process with up to four waiting. All 600 auction reads succeeded, with P95
27.59 ms and P99 30.93 ms. All 17 recovery logins succeeded. There were zero
drops, timeouts, 429 responses or unexpected errors.

The lower-rate bulkhead-only comparison includes an outlying P99 of 1,455.81 ms
in its second repetition. The JVM timer maximum reached 1.80 s of elapsed waiting
and 2.71 s of execution. A timed semaphore cannot guarantee that the thread runs
immediately when the 100 ms wait expires. No causal attribution to scheduling,
GC or host load is established. The trial met the accounting and correctness
criteria and remains in the spread.

* Windows 11, Intel Core i5-11400H, 12 logical CPUs, 16 GiB host memory,
  Docker Desktop engine 29.7.2, Compose 5.4.0, 12 logical CPUs and approximately
  7.64 GiB available to the engine. Development machine with shared host resources.
* PostgreSQL 18.7 with pg_stat_statements, two Temurin 25 Alpine application
  containers at one CPU and 768 MiB each, G1, 128–512 MiB heap, Hikari 5 per JVM,
  four virtual-thread carriers each. Both settlement workers run. PostgreSQL has
  one CPU and 512 MiB. Nginx 1.30.8 has 0.25 CPU and 64 MiB. Both Redis 7.4.2
  containers stay up for all modes with 0.5 CPU and 128 MiB each. k6 1.4.2 has
  one CPU and 512 MiB. The Python observer runs on the host.
* One seed of four real logins and four fixed-floor Dutch auctions. Mode changes
  replace both JVMs and use a new namespace. Repetitions within a mode reuse
  processes. Cache mode enables only price terms. Final mode adds the distributed
  limiter and the per-JVM password semaphore. The simultaneous hot-read stream
  is 10/s and consists of 80% price, 10% detail and 10% list. Seven of ten reads
  target the hottest price key. This is a focused overload experiment.
* Each trial includes 30 s warm-up at 2 logins/s, 60 s at 15 logins/s, a 2 s
  pause in scheduled arrivals and 8 s of login recovery at 2/s. Login and auction
  arrivals are independent. Only accepted auction requests in the measured phase
  contribute to the latency trend and goodput. An arrival at a boundary can add
  one iteration. Rejections require the expected HTTP status and application code.
* CPU and memory include the six long-running services. The generator's allowance
  is fixed. Service CPU uses cgroup CPU time divided by elapsed wall time.
  Metrics are sampled roughly every seven seconds plus collection time. Counters
  use end minus initial readings. Sampled maxima can miss short peaks.
  The SQL counter matches SELECTs from the auction table including worker queries.
  It excludes bid and user queries. Neither SQL nor cache counters isolate the
  spike window. Use the price-load counter for exact term fetches.
* This small dataset, different request mix and separate resource budget cannot
  establish fixed-machine V2 versus V3 speedups. The exploratory 30% P95 and
  50% database query reduction targets need the representative workload.

### Excluded diagnostics for the original series

[Earlier trial summaries](evidence/local-2026-12-13/pilots.json) remain separate.
An unprotected pilot at 22 logins/s dropped 109 and 62 iterations in two trials,
with 90 and 110 timeouts respectively. A third had no drops. In a preliminary
15/s series one warm-up dropped 46 iterations with one timeout. A later k6 run
finished but Docker Desktop failed to dispatch a resource query. These sessions
overlapped other local QA work. Attribution to one cause would be speculative.
The pilot used earlier image builds. The complete comparison uses the final image
throughout.

In the first final-image series, the k6 input variable also changed the Compose
login refill to 15/s. The [six affected runs](evidence/local-2026-12-13/excluded-quota.json)
are excluded even though k6 exited successfully. Direct, cache and bulkhead modes
had admission disabled. Their results come from project `v3-7e109befb5`. The corrected
runner passes `LOGIN_RATE` to k6 directly and checks the configured 10/3 budget
on each JVM before testing. The limiter-only and combined cases use a fresh
project `v3-8b0b7e4a8f` with the same image, seed recipe, budgets and workload.
Fixture IDs and the time of execution differ. Each selected record includes
its project ID. The earlier report generator required some quota rejections.
That evidence lacks the per-phase and admission counters required after review.

The first corrected combined run exited 99 with one unexpected 5xx, zero timeouts
and no drops. Both JVMs counted three BCrypt rejections across the whole trial
while k6 classified two 503/1009 responses in the measured spike. This is consistent
with a capacity rejection outside the measured window. The recorded response
aggregate cannot establish the exact error code or phase. The failed run is preserved
in the raw measurements. Combined repetitions 2, 3 and 4 passed unchanged.

For historical single-process evidence see the [three matched pairs](auth-spike-2026-12-13/RESULTS.md)
and [single-instance fault suite](resilience-2026-12-13.json). Those results do
not enter the two-node median.
