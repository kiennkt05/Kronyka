# V3 capacity calibration

Use this diagnostic suite before changing production limits. It runs two JVMs, a local
gateway, a disposable PostgreSQL database and the enabled Redis processes on loopback.
No request supplies a forwarding header. It uses the existing seed, admission settings,
cache TTL, BCrypt cost, database pool and heap budgets. The comparison runner remains
available through the same bootstrap without the `calibration` argument.

## Preparing a run

Build the [private package](KAGGLE.md) with `python src/test/k6/profile/package_kaggle.py`.
The current pin includes quota instrumentation. Calibration records the [Phase 5](PHASE5.md)
settings in the plan. Keep the printed digest and exact bundle for every resume.
An older JAR without quota instrumentation fails validation. Use the archived inputs
for a historical run. A new profile requires a fresh directory.
Use the hash verification and extraction steps in the private CPU notebook instructions.
Inside the temporary extraction context, replace the comparison invocation with

```python
subprocess.run(["bash", "src/test/k6/run_kaggle_v3.sh", "calibration",
                "--quick", "--limit", "3"], cwd=tmp, check=True)
```

The initial check runs three new points. Reuse the same inputs and pass
`--quick --resume` to continue. Quick uses 3 s warm-up and 6 s work windows and
only the first rate per stream. Start the full sweep in a fresh working directory
with no `--quick` flag. On Linux with the tools already installed, the equivalent
entry point is `python3 src/test/k6/profile/calibration.py`. Set `KAGGLE_WORK_DIR`
to a separate writable directory for each independent experiment.

| Mode | Price cache | Limiter | BCrypt bulkhead | Groups |
|---|---|---|---|---|
| calibration-direct | off | off | on | all |
| calibration-cache | on | off | on | all |
| calibration-final | on | on | on | all and Redis faults |
| calibration-auth-unprotected | on | off | off | authentication |
| calibration-auth-limiter | on | on | off | authentication |

Use `--modes` and `--groups` to select subsets. Compare direct with cache for
the cache effect, cache with final for admission, and matched authentication
pairs with identical limiter flags for the bulkhead. Use the same JAR, host
limits, timing and offered traffic throughout a comparison.

| Group | Offered rates per second |
|---|---|
| read-heavy | 50, 100, 150, 200, 250, 300, 400, 500 GETs |
| write-heavy | 10, 20, 30, 40, 50, 75, 100 operations |
| mixed | 50, 100, 150, 200, 250, 300, 400, 500 operations, 70% reads |
| authentication | 5, 10, 15, 20, 30, 40 logins plus 10 independent price GETs |
| dutch-price | hot and cold at 10 GETs/s, same and distinct keys at the read-heavy rates |

A single non-price group accepts `--rates` with ascending positive integers.
For example, use `--groups authentication --modes calibration-final --rates 40`.
Each full point has 30 s of warm-up and 60 s of constant arrival. Login warm-up
limits the login stream to 2/s. After timed login work a separate k6 process
checks recovery at 2 logins/s for 10 s after a 12 s drain. Each point also
checks a seeded price after the work snapshots. The database and quota buckets
are reset between warm-up and work and between points. Hot and cold price
streams prime identical keys. The cold run clears the cache after priming.
The other two price streams start empty. The fault check uses eight simultaneous
requests after expiration, during pauses and disconnects, and after restarting
each isolated Redis child. It runs outside throughput measurements.

The runner allocates authenticated principals up to the VU ceiling for mixed
and write traffic. Each VU owns disjoint commit and reveal slots. Anonymous
readers and login clients use multiple real loopback addresses. The runner
checks observed address hashes in disposable admission Redis and records counts.
Setup identities, credentials and JWTs stay in the private temporary directory.
Only the single business attempt is counted. A failed prerequisite stops that
operation. No write is retried.

## Interpreting the sweep

Probe rates in ascending order per mode and stream. Repeat the first impaired
rate and its predecessor three additional times. Impairment means any failed
check, a 429 or 503, or goodput below 98% of the target. If every probe stays
clean, repeat the highest tested point and consider extending the range.
The runner stops escalating a stream at 20% combined HTTP 503 and request
timeouts, 10% dropped work or failed recovery. It repeats the preceding
safe range if available. A severe repeat ends that stream. A process guard
aborts the experiment at 90% anonymous cgroup memory, less than 384 MiB
available host memory, less than 512 MiB free disk or a measurement over
60 s beyond the work window. These are experiment guards. They do not set
application quotas. A threshold breach remains a failed point even with a
complete raw stream. Use only valid repetitions for a capacity claim.

## Evidence and resume

The runner updates `calibration-results/` after each point. It records the plan,
JAR and tooling digests in `manifest.json`, process versions and session limits
in `session.json` and individual states in `progress.json`. The per-group folders
contain the raw k6 data, logs, database samples, Actuator snapshots and result
JSON. `report.md` shows interim results.

- `summary.csv` separates scheduled operations/s, nominal HTTP requests/s on
  the successful path, actual HTTP requests/s and completed operations/s.
  Five successful writes generate nine HTTP calls including setup and checks.
  Work percentiles use successful work responses. Login and price latencies
  are separate. Cache rates use lookup counts, including a leader's recheck.
- `quota-breakdown.csv` attributes each 429 to the budget with the longest
  wait. Equal waits use the first budget in policy order. The nine columns
  must reconcile with k6 and both replicas. A zero means no observed refusal
  for that quota. Registration is covered by Redis tests, outside the login sweep.
- `rejection-codes.csv` preserves phase, endpoint, HTTP status, API code and
  count, including recovery. Login load accepts documented 429/1010 and
  503/1009 only with their corresponding protections enabled. Inspect these
  counts even when k6 passes.
- `resource-usage.csv` records process CPU seconds, sampled maximum RSS,
  JVM heap and GC, pool use, query rate, lock waiters, queue and batch metrics,
  and Redis command counters. EVAL microseconds come from Redis commandstats.
  The application timer measures pipeline preparation through reply receipt,
  excluding connection borrow. Redis server time and application time differ.
  GC, queue and cache samples can miss short peaks. PostgreSQL query counts
  include the benchmark's observation queries.

Keep `calibration-checkpoint.zip` as a private notebook output after each
session. It is atomically replaced after points and at shutdown. Save the raw
result directory separately for audits. The small archive contains only the
resume state, aggregate reports and per-point result JSON. Copy this archive
out of the session before discarding it. The runner never uploads results.

To continue on a new CPU session, attach the original bundle and the trusted
checkpoint as private inputs. Restore into an empty working directory before
invoking the same runner with the original flags plus `--resume`.

```python
import zipfile
archive, = pathlib.Path("/kaggle/input").rglob("calibration-checkpoint.zip")
with zipfile.ZipFile(archive) as z:
    z.extractall("/kaggle/working")
```

The runner verifies the JAR, scripts, plan and completed result hashes. Both
successful and failed measurements are preserved. Missing and interrupted
points get a fresh attempt. Use `--limit N` for planned session boundaries.
A changed application, rate list or profile requires a fresh comparison.
A checkpoint cannot recover work lost before it was saved outside the notebook.
