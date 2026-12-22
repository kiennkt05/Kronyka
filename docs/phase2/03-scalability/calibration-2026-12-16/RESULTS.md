# Local verification of phases 1 and 2

The [point extract](points.csv) preserves diagnostic failures from the
[calibration suite](../CALIBRATION.md). This is a functional check on a
four-CPU, 4 GiB Docker container with two application JVMs and an isolated
loopback network. It does not establish production capacity.

## Build and regression checks

- Working tree based on `2b3aff7`. The application includes uncommitted
  instrumentation. Its JAR SHA-256 is
  `ef8702c5f2dca2b05cf6b6f66f09d348e0308067630934b9e8ade4f163a6cc09`.
- The last local diagnostic bundle including portable checkpoints has SHA-256
  `8941d09bae8d6ca8927b4dcc806bbae8453903cf3ba4be785507c9fab983f73f`.
  Earlier diagnostic invocations used intermediate runner revisions.
- `gradlew.bat --offline --max-workers=2 test bootJar` with PostgreSQL and
  Redis completed 358 tests with no failures, errors or skips.
  `python -m unittest discover -s src/test/k6/profile` passed all 29 tests.
  Bash syntax checks passed. The archived C06 checks found no structural
  issues across protocols 1, 2 and 3 (246, 13 and 13 recorded runs).
  Preserved exclusions still apply.

## Identity and fault tests

The five-mode quick sweep recorded 27 points including fault injection.
26 passed. At 5 logins/s the limiter-only check saw four of five login IP
hashes in a single snapshot. The login TTL can be shorter than the five-second
Actuator interval. Independent one-second scans retained the five-IP
requirement. The rerun saw all five. Restoring the ZIP in a fresh output
directory preserved that result and ran only the outstanding final mode.
Both checks passed.

The fault drill returned 16 expected 503/1011 responses. The two replicas
reported 8 connection errors, 6 socket timeouts and 2 decision deadlines.
Cache probes recorded 8 timeouts and 8 connection errors. The price endpoint
continued through DB fallback. Both Redis stores passed recovery probes.

## Full-length diagnostic points

At 40 logins/s plus 10 price GETs/s, 3,001 HTTP calls over 60 seconds included
1,472 refusals, all attributed to the shared auth budget, and 6 separate
BCrypt 503/1009 responses. All 600 price requests succeeded (P95 5.597 ms,
P99 7.576 ms). All 21 recovery logins passed. This was a single probe with
a planned checkpoint.

At 40 write operations/s the probe and all three repetitions each produced
262 HTTP 429/1010 responses, totaling 1,048. All were attributed to the shared
write budget. Each point completed 2,139 operations in 60 seconds (35.65/s).
Five successful operations include seven writes and two verification reads.
Thus 40 operations/s can demand 56 write requests/s against the unchanged
50/s global refill. All four k6 exits were 99. The runner preserved the
failed probe across a ZIP restore, skipped re-executing it and ran the three
missing repetitions. Exclude these points from throughput comparisons.
No write point had dropped iterations or HTTP 503.

## Instrumentation overhead

A matched local C06 quick pair used the same runner with the baseline and
instrumented JARs. Gradle tests had finished. All four k6 exits were zero.

| Workload | Completed per build | Baseline HTTP P95 | Instrumented HTTP P95 |
|---|---:|---:|---:|
| Read-heavy | 1,000 | 13.332 ms | 14.221 ms |
| Mixed 100 VU | 1,999 | 13.586 ms | 11.804 ms |

An earlier pair during development showed changes in the opposite directions.
One matched pair on the final build cannot establish the causal cost of the
new metrics. Repeat on the target host before drawing capacity conclusions.
