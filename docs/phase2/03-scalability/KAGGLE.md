# C06 on a private Kaggle CPU session

## Reproduce Phase 7

Use the [Phase 7 results](kaggle-phase7-2026-12-19/RESULTS.md) and the matching
private version 1 notebook outputs for exact replay. The input is the four-JAR
bundle from Phase 6. Verify its SHA-256 against `BUNDLE` in
[phase7.py](../../../src/test/k6/profile/phase7.py). A fresh build can have a
different digest. Review all JAR and file hashes before pinning a new bundle.

For each family create a separate private CPU notebook with Internet access,
attach only the approved private input, paste the driver source and append
`run("core")`, `run("scale")` or `run("login")`. The driver checks the four-CPU
and 30 GiB cgroup limits. Each session rotates the participating versions over
three full rounds. Core and scale partition all 106 protocol 3 cases. Login
adds 18 cases per round with 20 configured source addresses. Compare versions
within a family. Keep the single-source auth and multi-source experiments separate.

Download the complete output for each family. Retain the original split archives
privately. Run the following in a fresh location for each family, substituting its
name for core. Scratch must be absent before extraction.

```sh
python src/test/k6/profile/audit_phase7.py exports/core scratch/core reports/core
# After auditing all three families
python src/test/k6/profile/aggregate_phase7.py reports
```

Inspect exit.txt, the audit, the recorded order and the individual threshold
outcomes. The audit streams the raw archive, checks part hashes and decompresses
each k6 stream. The scratch directory holds metadata and summaries. To recompute
from raw data, concatenate each archive's numbered parts in ascending order,
then extract the raw tarball into the corresponding scratch directory and run
the summary and comparison commands below. The standalone check_c06 command
expects an unsplit matrix. Use the family audit for Phase 7. Never combine
partial rounds from different families to reach three valid runs.

## Single-session runner

For V3-only rate sweeps, fault probes and checkpoint recovery, follow the
[calibration protocol](CALIBRATION.md) with an instrumented V3 JAR.

## Inputs

Use JDK 25, the Gradle wrapper, Git and Python 3.12 or newer on the build host. Run from
the repository root. A local build can add `--offline` when the Gradle dependencies are cached.

```sh
python src/test/k6/profile/package_kaggle.py
python -m unittest discover -s src/test/k6/profile
```

The default V3 application pin matches Phase 4. The runner applies the
[Phase 5 profile](PHASE5.md) to V3 only. It includes the profile in the tooling
hash and records its values in the results. Remove any earlier notebook overrides
such as `SPRING_APPLICATION_JSON` before running. For another application revision,
run `python src/test/k6/profile/package_kaggle.py --v3-ref HEAD` or specify its commit.
The packager resolves that revision for every V3 mode and prints the full SHA.
Uncommitted application changes are excluded. Record the resolved SHA with the
results and use the same ref when reusing jars.

For builds with price admission gauges, the report prints sampled maxima per JVM.
The checker verifies that active reads, queued reads and in-flight keys return to
zero and that rejection reasons sum to the total refused reads. Sampling can miss
short peaks. Historical builds without these gauges report unavailable maxima.

The packager exports only the build inputs of each exact commit to a temporary directory.
It builds four Spring Boot jars, then packages the jars and a list of allowed benchmark
scripts, SQL and gateway configuration. It records SHA-256 digests in `inputs.json`.
The tooling digest identifies the script snapshot independently of the V3 application
commit. Keep the dataset and CPU notebook private. Upload only
`build/kaggle-v3/revision3/kronyka-v3.bundle` to a **new private dataset** for the next run.
Leave the original dataset and running notebooks unchanged. Keep API credentials on the local host.

## Notebook

Use one x86-64 CPU notebook with Internet access for the pinned tool downloads.
Attach the private dataset. Set `expected` to the hash printed by the packager.
Run this with `suite = "quick"` for a rehearsal and `suite = "full"` for the comparison.
The full list includes the two additional login-only control modes.

```python
import hashlib, os, pathlib, subprocess, tarfile, tempfile

expected = "REPLACE_WITH_THE_PRINTED_SHA256"
suite = "quick"
bundle, = pathlib.Path("/kaggle/input").rglob("kronyka-v3.bundle")
if hashlib.sha256(bundle.read_bytes()).hexdigest() != expected:
    raise ValueError("Wrong dataset revision")
versions = ("v0 v1 v2-single v2-dual v3-direct v3-cache v3-limiter v3-bulkhead v3-final"
            if suite == "full" else "v3-final")
with tempfile.TemporaryDirectory() as tmp:
    with tarfile.open(bundle, "r:gz") as archive:
        archive.extractall(tmp, filter="data")
    subprocess.run(["bash", "src/test/k6/run_kaggle_v3.sh"], cwd=tmp, check=True,
                   env=dict(os.environ, BENCHMARK_SUITE=suite, BENCHMARK_VERSIONS=versions))
```

The notebook runs local processes with loopback listeners. The load stays in the
notebook. PostgreSQL gets a fresh disposable cluster, the baseline schema for V0
and the V1 pagination index for later applications. The runner uses native Temurin,
k6, PostgreSQL and Nginx from the V2 bootstrap, and builds Redis 7.4.2 from a
checksum-verified release. Redis cache and admission have separate processes with
64 MiB limits and distinct eviction policies. Only modes using those features start
the associated stores. Only the runner's own Redis process IDs pass the reset guard.
The SQL seed reuses auction IDs, so resets clear disposable state between runs.

## Comparison

| Mode | Application | JVMs | Dutch price cache | Limiter | BCrypt bulkhead |
|---|---|---:|---|---|---|
| v0 | `12b4314` | 1 | off | off | off |
| v1 | `64f0d0a` | 1 | off | off | off |
| v2-single | `a7175bb` | 1 | off | off | off |
| v2-dual | `a7175bb` | 2 | off | off | off |
| v3-direct | `f405372` | 2 | off | off | off |
| v3-cache | `f405372` | 2 | on | off | off |
| v3-limiter | `f405372` | 2 | on | on | off |
| v3-bulkhead | `f405372` | 2 | on | off | on |
| v3-final | `f405372` | 2 | on | on | on |

V3-direct includes the Dutch post-lock deadline fix. Compare it with V3-cache to
isolate caching. All dual modes share the same local adaptation of the V3 gateway
with no write retries. They share the same total Java heap ceiling and pool size
as the single modes. Each JVM runs settlement. The terminal detail cache remains
off per deployment defaults. The V2 commit includes subsequent fixes to the code
measured in the older B06 notebook.

Protocol 3 runs 106 workload/version pairs per full round. Version order rotates over three
rounds. V0 uses the historical smoke and read-heavy points. The 11 B06 scenarios
remain on V1, both V2 configurations and the three main V3 configurations, with
revised user pacing and fixtures. Compare modes **within the same protocol**.
Every dual configuration starts with the two login probes in the same order.
Only those two probes run on the limiter-only and bulkhead-only controls.
The normal load window uses a 30 s
warm-up and 60 s measurement. Functional races and the Vickrey backlog use their
own timings. The 60-auction Vickrey backlog allows 60 s for each bid phase and
120 s for settlement.

| Workload | Offered traffic | Interpretation |
|---|---|---|
| read-heavy | 50 reads/s across 20 anonymous loopback IPs | Check the source addresses observed by admission |
| read-clients | 50 reads/s, 20 accounts | Same read stream with verified identities |
| mixed-clients | 30 operations/s, 30 accounts | 70% reads and 30% writes |
| write-clients | 15 operations/s, 20 accounts | Includes additional prerequisite and verification requests |
| mixed-vus and write-heavy-vus | At most one operation per user per second | Initial starts spread over one second, then response time and backoff affect offered load |
| mixed-spike and mixed-arrival | 500 peak users or 100 operations/s | Explicit overload probes, including a 1 s ramp up and 15 s ramp down for the spike |
| price-cold and price-hot | 10 reads/s, identical ordered IDs | Prime both streams including the boundary request, then clear only the cold cache |
| login-spike and login-stress | 20 or 40 logins/s plus 10 independent price reads/s | A 12 s drain after the main window, then 2 logins/s for 10 s |

Protocol 3 binds read-heavy sockets to 127.0.0.2 through 127.0.0.21 using
`K6_LOCAL_IPS` inside the Linux benchmark host. The gateway sees the actual peer.
The runner supplies no forwarded headers. With admission enabled, the runner
samples anonymous Redis keys after the quota reset and saves aggregate matches
in `anonymous.json`. Missing or unexpected addresses invalidate the sample.
Login pressure and cache temperature controls retain their original sources.
The checker still accepts protocol 1 and 2 archives with their original matrices.

Mixed and write workloads allocate one seeded account per possible VU, up to
1,000. The runner validates IDs and unique credentials. The k6 counter
`active_benchmark_clients` counts each VU selecting its own account once.
Closed workloads require full participation. Arrival executors may need fewer
VUs than the pool size. Global quotas still apply and HTTP 429 remains visible.
See the [local client distribution check](benchmark-clients-2026-12-15/RESULTS.md)
for observed participation and the remaining overload failures.

Distinct clients authenticate with seeded accounts before warm-up. Tokens are private
temporary inputs. Vickrey writes use fresh fixture slots, with separate participants
per backlog auction. An accepted purchase or cancellation is counted independently
of its verification GET. Failed verification still invalidates the comparison.
Closed-loop clients respect valid Retry-After values. Open-loop traffic keeps its
scheduled rate. No writes are retried. Only the protected login load accepts
429/1010 with a positive integer Retry-After or 503/1009 with the bulkhead enabled.
Recovery requires successful logins. Keep every rejection in the report. A run with
no 503/1009 does not demonstrate bulkhead saturation.

After the timed workloads, test the disposable cache and admission stores independently.
Probe eight concurrent reads after expiration, during timeouts, after disconnect
and after recovery. Cache fallback must return the correct price. Admission failure
must return 503/1011. Only the cache store has an expiration test.

## Evidence

The runner prints each workload and its exit code and writes per-run evidence
under a fresh directory in `/kaggle/working`. `runs.tsv` records finished attempts.
There is no automatic continuation across sessions. An abrupt platform shutdown
can lose unpublished files. Never merge partial results into another run.
Keep both C06 archives in the private notebook output. The smaller archive follows
B06 with `session.txt`, `apps.tsv`, `runs.tsv`, `resources.tsv`, `locks/`, console logs,
`endpoint-latency.csv`, `run-counters.txt`, per-run manifests, k6 summaries and SQL
statistics. It also holds accepted latency, rejection codes, process-specific Actuator
snapshots, Redis statistics and recovery probes. The second archive contains each
run's `raw.json.gz`. Extract the two archives into the same fresh directory to
recompute the CSV files and the text report.

```sh
python src/test/k6/profile/summary.py --c06 "$RESULTS" "$RESULTS"/r[0-9]*-*/ \
  > "$RESULTS/endpoint-latency.csv" 2> "$RESULTS/run-counters.txt"
python src/test/k6/profile/compare_versions.py "$RESULTS" > "$RESULTS/c06-kaggle-benchmark.txt"
python src/test/k6/profile/check_c06.py "$RESULTS"
```

For the summary command supply only directories containing raw samples. Exit 99
records a threshold breach. Count those separately from execution failures and
report 429, 503, other errors and dropped iterations. A clean artifact audit
alone does not establish runtime correctness. The report excludes failed warm-ups,
threshold breaches and dropped iterations from aggregate comparisons. Require three
valid rounds. Use validated responses per scheduled work second for endpoint goodput.
This counts completions from the offered cohort including the graceful drain.
Never use the k6 summary rate across login and recovery as auction goodput.
Client settlement lag includes sequential polling. `settled.csv` measures the
database update in an AFTER trigger before commit, not transaction visibility.
Resource samples cover the measured k6 invocation including setup, drain and recovery
where applicable. They omit seed and warm-up. CPU deltas for short-lived processes
are approximate. PostgreSQL RSS can count shared pages repeatedly. Cgroup memory
is sampled total usage and can include other processes. Do not sum it with RSS.
The local Docker rehearsal validates the harness only. Use the pinned Linux tools
and compare the recorded CPU and memory limits before publishing Kaggle numbers.
