# C05 login spike and Dutch auction reads

Run from the repository root with JDK 25, Python 3 and Docker Compose:

```powershell
.\gradlew.bat bootJar
python -X utf8 src/test/k6/scenarios/run_auth_spike.py
```

The runner creates a fresh Compose project, binds the built jar into the same Java 25 runtime image for every run, and exposes the application only on a dynamically assigned loopback port. PostgreSQL is private to the project. It seeds four real accounts and four constant-price Dutch auctions once. Credentials are supplied to the containers at runtime. The runner removes its project and disposable database on exit. It does not use the development database or rebuild the jar between modes.

## Workload

One arrival-rate workload sends valid logins while the other independently reads prices. Each phase has its own named executors so k6 can attribute dropped arrivals to the phase and endpoint. A request that spans a phase boundary is counted in its starting phase. Each GET must return its fixture ID and the expected price of 100,000 VND. A successful login must return a token. Only HTTP 503 with application code 1009 counts as a BCrypt capacity rejection.

| Profile | Phase durations in seconds (warm-up / baseline / spike / recovery) | Read requests/s | Login requests/s |
|---|---|---:|---|
| Smoke | 5 / 10 / 10 / 10 | 2 | 1 / 1 / 5 / 1 |
| Full | 30 / 60 / 60 / 60 | 10 | 2 / 2 / 20 / 2 |

The default protocol inspects the script, runs smoke with the bulkhead enabled, then runs three pairs in off/on, on/off and off/on order. Each run recreates the single application replica. Cache is disabled in both modes. The enabled configuration uses two BCrypt permits and a 100 ms wait per replica. Keep the settings fixed throughout a comparison.

## Reading the results

Each run writes JSON and a console log under `build/c05/<project>/`. The manifest records the image IDs, jar and script hashes, fixture IDs, limits, inspected application flags and individual k6 exit codes. Open a run's JSON for per-phase counts and accepted-request P95/P99 in milliseconds. Auction goodput is validated GETs divided by phase duration. Login rejections are counted separately from unexpected responses. Timeouts are a subset of unexpected responses. Zero dropped iterations means the generator did not skip scheduled arrivals due to lack of VUs.

Smoke requires valid auction and login traffic in every phase, zero unexpected responses and zero dropped arrivals. Full runs retain the same integrity thresholds and preserve failed runs for diagnosis. No minimum number of capacity rejections or latency improvement is required. For each mode/phase, report the median and min–max of the three run-level values, including the two drop counters separately. Raw per-run percentiles should not be averaged into a pooled request percentile.

For a standalone Docker run, mount the script read-only and attach k6 to the target application's private network. Pass `BASE_URL` (including `/api`), `FIXTURE_USERS`, `FIXTURE_IDS` (comma-separated lists of four), and `FIXTURE_PASSWORD` via the environment. Use a writable output mount for `RESULT_PATH`. Example for an existing prepared fixture:

```powershell
docker run --rm --network $env:C05_NETWORK -v "${PWD}/src/test/k6/scenarios:/scripts:ro" -v "${PWD}/build:/output" -e BASE_URL -e FIXTURE_USERS -e FIXTURE_IDS -e FIXTURE_PASSWORD -e PROFILE=smoke -e RESULT_PATH=/output/smoke.json grafana/k6:1.4.2 run /scripts/auth-spike-auction.js
```

Standalone runs can set `READ_RPS`, `LOGIN_RPS`, `SPIKE_RPS`, `PRE_VUS` and `MAX_VUS` before initialization. Compare runs with identical rates and VU budgets.

After the six measured runs, run `python src/test/k6/scenarios/report_auth_spike.py build/c05/<project>` to generate a Markdown comparison and a single JSON evidence bundle in the same directory.

## Replacement pairs and saturation

Use the same application JAR, script, CPU limits and image IDs as the original run.
Preserve the original evidence. Recreate the entire affected pair and run a separate
saturation experiment. The following commands reproduce the December 13 protocol.

```powershell
python -X utf8 src/test/k6/scenarios/run_auth_spike.py --repeat-pair 1 --saturate 60
python -X utf8 src/test/k6/scenarios/run_auth_spike.py --saturation-only --saturate 60 --carriers 4
python -X utf8 src/test/k6/scenarios/run_auth_spike.py --saturation-only --saturate 60 --carriers 4 --spike-vus 40
python -X utf8 src/test/k6/scenarios/verify_auth_spike.py <original-measurements.json> <replacement-folder> <saturation-folder> <output-folder> --diagnostic <first-carrier-folder>
```

The first command retains the pair even if the additional saturation run fails.
The second changes only the scheduler parallelism of the saturation app. The third
increases k6 preallocation from 12 to 40 per scenario in the saturation run and leaves
the maximum at 64. These commands leave the deployment JVM unchanged.
Saturation requires positive 503/1009 during the
spike, zero in baseline and recovery, successful traffic and all k6 integrity checks.
The verifier selects pair 1 from the replacement and pairs 2 and 3 from the original.
It checks exact JAR and workload hashes across runs. Use the verifier on one build only.
