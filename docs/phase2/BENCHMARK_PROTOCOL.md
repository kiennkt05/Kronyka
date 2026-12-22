# Phase 2 benchmark protocol

Use the same CPU allocation, memory ceiling, JVM heap, PostgreSQL image digest,
database settings, app configuration, k6 build, and seed version for each pair of runs.
For the coursework comparison, select a Kaggle CPU notebook and record its actual
allocation. Record resource limits and the budget shared by the app, database, load
generator, and monitoring. Give each later architecture the same aggregate budget.

## Final V0 to V3 comparison on Kaggle

Follow the [Phase 7 instructions](03-scalability/KAGGLE.md) to reproduce
protocol 3. Core, Scale and Login ran in separate CPU sessions with the same
input bundle, four vCPUs and 30 GiB each. Compare versions within a session.
Reset the same fixtures per workload and rotate version order over three rounds.

* V0 covers smoke and anonymous reads. V1, V2 Single, V2 Dual, V3 Direct,
  V3 Cache and V3 Final share the main read and scaling comparisons. Direct
  disables all three features. Measure cold and warm prices separately.
* V3 Limiter and V3 Bulkhead each add one control to Cache for login tests.
  Keep single-source login separate from distributed login. The latter uses
  four accounts and 20 configured source addresses alongside 10 price reads/s.
* Anonymous read-heavy traffic uses 20 loopback addresses. Authenticated client
  workloads use distinct seeded identities. Count completed operations per work
  second and compute latency from accepted work responses.

Report the median and range only for comparisons with three eligible rounds
per version. Keep failed warm-ups, threshold failures, dropped iterations and
incomplete checks in the [evidence](03-scalability/kaggle-phase7-2026-12-19/RESULTS.md).
Label incomplete groups as diagnostic and separate overload from normal traffic.

## Original V0 and V1 Kaggle run without Docker

Create an x86-64 CPU notebook, enable internet, and attach the Git bundle for the
Phase 1 branch as a private dataset. Paste this into a notebook cell.

```bash
%%bash
set -euo pipefail
cd /kaggle/working
bundle=$(find /kaggle/input -type f -name 'kronyka-phase1-kaggle.bundle' -print -quit)
[[ -n "$bundle" ]] || { echo 'Attach the Phase 1 Git bundle as a notebook input.'; exit 1; }
git clone --branch phase2/01-foundation "$bundle" Kronyka
Kronyka/src/test/k6/run_kaggle.sh
```

The script installs Temurin 25 and k6 v1.6.1 in the notebook's working directory,
and installs PostgreSQL 18.7 in an isolated local prefix. It starts a fresh loopback-only database, builds the pinned V0
and V1 applications, and runs smoke and three read-heavy repetitions per version.
The comparison uses the same database installation, JVM heap, fixture counts,
and rate for both versions. The run manifest records the native PostgreSQL build
and collation. Treat this as a separate comparison from the Cloud Docker runs.

Download `kronyka-results.*.tar.gz` from the notebook output. It contains the
latency CSV, raw k6 samples, manifests, PostgreSQL statistics and server logs.
If a run fails, the script saves the available artifacts with the exit code.
To rerun within the same session, execute `Kronyka/src/test/k6/run_kaggle.sh`
from `/kaggle/working` again.

## Build the applications for a Docker run

Install Eclipse Temurin 25, Docker, k6 v1.6.1, Python 3, and Git. The Gradle wrapper
pins 9.8.0. Confirm Docker is running before using the steps below.

From the Phase 2 checkout, build the exact baseline in a separate checkout.

```sh
: "${JAVA_HOME:?Set JAVA_HOME to a Temurin 25 installation}"
git worktree add --detach ../kronyka-v0 12b4314157a22f0b18f1a0931a61eac363e23cce
(cd ../kronyka-v0 && ./gradlew test bootJar)
./gradlew test bootJar
export K6_BIN=${K6_BIN:-k6}
export OUTPUT_DIR="$PWD/build/benchmarks"
```

Record `java -version`, `./gradlew --version`, `k6 version`, CPU and memory limits,
and app JVM flags. Use an independent, random local `JWT_SECRET` for the app. Keep
the secret and tokens out of artifacts.

## Start and reset the disposable database

```sh
db=src/test/k6/seed/benchmark-db.sh
"$db" start
export SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:55432/kronyka_benchmark
export SPRING_DATASOURCE_USERNAME=kronyka
export SPRING_DATASOURCE_PASSWORD=kronyka_local
export JWT_SECRET="$(openssl rand -hex 32)"
export SERVER_ADDRESS=127.0.0.1 SERVER_PORT=18080
export BASE_URL=http://127.0.0.1:18080 HEALTH_URL=http://127.0.0.1:9091/actuator/health
export MANAGEMENT_SERVER_ADDRESS=127.0.0.1 MANAGEMENT_SERVER_PORT=9091
export MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=health,info,metrics
```

The helper creates a labeled local PostgreSQL container with the V0 schema and
`pg_stat_statements`. Its password and seeded user credentials are disposable
fixtures. Reset truncates only the three benchmark tables in that labeled container
and restores deterministic user IDs, auction IDs, price and bid values, and time
offsets. Vickrey windows are relative to the reset so that phases remain valid during a
run. `DATASET_SIZE` is the number of read fixtures. Mixed and write workloads add two
Vickrey fixtures per allocated VU. The runner resets before the warm-up and again
before measurement. Run one benchmark at a time against the database.

Start V0 in one terminal and run the workloads from the Phase 2 checkout in a second
terminal with the same local configuration. Stop V0 when its runs finish.

```sh
# V0 logging is enabled by the pinned baseline default.
java -Xms256m -Xmx1024m -jar ../kronyka-v0/build/libs/Kronyka-0.0.3.jar
```

```sh
export APP_COMMIT=12b4314157a22f0b18f1a0931a61eac363e23cce
export APP_PROFILE=default APP_SQL_LOGGING=true
src/test/k6/run_test.sh smoke
for repeat in 1 2 3; do
  RUN_ID="v0-read-$repeat" DATASET_SIZE=100000 LOAD_MODEL=arrival ARRIVAL_RATE=50 \
    VUS=20 WARMUP_SECONDS=30 DURATION=60s src/test/k6/run_test.sh read-heavy
done
```

To isolate SQL logging, repeat with `SPRING_EXPOSED_SHOW_SQL=false` on the V0 app
and `APP_SQL_LOGGING=false` in the run manifest. Keep all other settings and the
V0 schema identical. Then, with V0 stopped, apply the index to the disposable database
and start V1 using the same JVM options.

```sh
"$db" upgrade
SPRING_PROFILES_ACTIVE=benchmark BENCHMARK_SQL_LOGGING=false \
  java -Xms256m -Xmx1024m -jar build/libs/Kronyka-0.0.3.jar
```

Set `APP_COMMIT` to the exact V1 source SHA, `APP_PROFILE=benchmark` and
`APP_SQL_LOGGING=false` in the runner terminal. Repeat the same scenario,
fixture size, run count, load model, and thresholds. Label the artifacts with unique
IDs. `"$db" rollback` removes the pagination index. `"$db" stop` removes the
disposable container and its volume.

## Workload matrix

| Scenario | Iteration and validation |
| --- | --- |
| `smoke` | All 12 API operations. Verifies register/login/profile, list/detail, Dutch price and winner, a persisted cancellation, and a two-bid Vickrey settlement at the second bid's amount. |
| `mixed` | 70% read iterations and 30% write iterations. Preparation and verification requests are additional and have separate tags. |
| `auth` | Alternating registration with a unique deterministic username and login as one of 50 pre-existing users. BCrypt settings match the app. |
| `read-heavy` | 10% first-page list, 10% filtered deep list, 10% unfiltered deep list, 30% detail, 40% Dutch price. `HOT_PERCENT` defaults to 80. The hot set is the first 20 keys and diverse accesses use a deterministic stride across the full dataset. |
| `write-heavy` | Evenly distributed creation, cancellation, commit, reveal and Dutch purchase. Commit and reveal reuse one fixture per VU and exercise repeated upsert/update behavior. Create and verify the disposable buy and cancel auctions over the API. |
| `dutch-race` | An HTTP batch of 8 distinct eligible buyers by default attempts one auction. Requires one 200 winner, seven exact 409/2012 responses and one stored sale at version 1. |
| `vickrey-lifecycle` | Two separate buyers commit and reveal for each of `BACKLOG` auctions, then poll for each persisted winner, runner-up and price. Settlement lag is an observation upper bound. Requests and polling time contribute to that bound. |

Test read-heavy at 1k, 10k and 100k auctions with several hot ratios
such as 0, 80 and 100. The normal comparator uses a 30–60 second warm-up,
at least 60 seconds of measurement and at least three repetitions per point.
Report the median and spread. Lifecycle deadlines need extra time at large backlogs.
For saturation and spikes use explicit, uniquely named runs. Preserve threshold
failures in the comparison matrix.

```sh
for vus in 20 100 500 1000; do
  RUN_ID="mixed-vus-$vus" VUS="$vus" DATASET_SIZE=10000 src/test/k6/run_test.sh mixed || true
done
RUN_ID=mixed-spike VUS=500 LOAD_MODEL=spike src/test/k6/run_test.sh mixed
RUN_ID=mixed-arrival VUS=20 MAX_VUS=100 ARRIVAL_RATE=100 LOAD_MODEL=arrival src/test/k6/run_test.sh mixed
RUN_ID=vickrey-backlog BACKLOG=60 COMMIT_WINDOW_MS=60000 REVEAL_WINDOW_MS=60000 \
  SETTLEMENT_WAIT_MS=120000 src/test/k6/run_test.sh vickrey-lifecycle
```

These examples use the same runner for short functional checks and longer stress
runs. An intentional threshold breach exits nonzero and writes k6 raw JSON, the
summary, and an exit code to the manifest. When load drops iterations or interrupts
work, measure completed business operations against those started and report the
difference. HTTP counts include prerequisite, setup, and verification traffic.
Only successful checked results count as completed business work. Break out expected
conflicts, unexpected 4xx, 429, 5xx, timeouts, missing prerequisites, and dropped
iterations. Mixed and write workloads count 429 as unexpected. The protocol 3
login workload counts it as expected. Avoid double-counting these responses.

```sh
python3 src/test/k6/profile/summary.py "$OUTPUT_DIR"/v0-read-* "$OUTPUT_DIR"/v1-read-* > endpoint-latency.csv
src/test/k6/profile/run_query_plans.sh "$OUTPUT_DIR/query-plans"
```

## Profiling

Capture JFR and Actuator samples on separate profiling repetitions when comparing
latencies without instrumentation overhead. Run the following commands after a seed
reset and alongside a workload. `jcmd` and the application must run as the same OS
user. The metrics helper logs in once and keeps its token in memory.

```sh
jfr configure --input "$JAVA_HOME/lib/jfr/profile.jfc" --output "$OUTPUT_DIR/benchmark-profile.jfc" \
  'jdk.InitialEnvironmentVariable#enabled=false' 'jdk.InitialSystemProperty#enabled=false'
jcmd "$APP_PID" JFR.start name=kronyka settings="$OUTPUT_DIR/benchmark-profile.jfc" \
  duration=65s filename="$OUTPUT_DIR/auth.jfr"
python3 src/test/k6/profile/capture_actuator.py "$BASE_URL" http://127.0.0.1:9091 \
  --samples 12 --period 5 > "$OUTPUT_DIR/actuator-auth.jsonl"
jfr view hot-methods "$OUTPUT_DIR/auth.jfr"
jfr view allocation-by-site "$OUTPUT_DIR/auth.jfr"
```

Review app CPU saturation, heap, allocations, GC, BCrypt stacks, connection
pool active/idle/pending/timeouts, and database query counts and execution times.
Keep run manifests, raw k6 data, summaries, PostgreSQL statistics and the exact
command line used to launch each application.
