# V3 local handoff

This is the integration on `minhnq44_dev` over `7e80d65`, including P2's accepted main merge
`a7175bb` and the first-commitment retry fix `e4b3534`. See [P2's handoff](../02-reliability/HANDOFF.md)
and [B06 v0.2](../02-reliability/NOTIFICATION-CONTRACT.md). No new table or migration is required.
For benchmark reproduction see [Kaggle](KAGGLE.md) and the [acceptance review](REPORT.md).

## Run the two-node topology

From the repository root, use Docker Compose with support for `!reset` and `!override`.
Supply a fresh deployment password and a separate JWT secret. For a persistent environment
inject the same saved secrets on each start and both replicas. Never use the dev profile
for a cluster. Only the gateway should accept client connections.

For the four-CPU [Phase 5 experiment](PHASE5.md), add `--env-file deploy/v3/phase5.env`
after `docker compose` in the function below. The table describes the base deployment.

```bash
export POSTGRES_PASSWORD="$(openssl rand -hex 24)"
export JWT_SECRET="$(openssl rand -hex 32)"
export V3_NAMESPACE=kronyka-local-01
v3() {
  docker compose -p kronyka-v3 -f compose.yaml -f compose.scale.yaml -f compose.v3.yaml "$@"
}
v3 config --quiet
v3 up -d --build --wait
v3 ps
v3 logs migrate
curl -fsS http://127.0.0.1:8080/gateway-health
curl -fsS http://127.0.0.1:8080/api/auctions
v3 exec -T redis redis-cli INFO stats
v3 exec -T admission-redis redis-cli INFO memory
v3 down
```

P2's migration service applies `001_baseline` and `002_auction_pagination` if missing
before either application starts. Exposed DDL generation is disabled. Back up persistent
databases before migrations. Keep the same project name to reuse the correct volume.
`down` without `-v` retains named PostgreSQL data. The acceptance lab below creates
its own project, networks, secrets and disposable volumes. Never reuse it on live data.

| Setting | V3 default and operational meaning |
|---|---|
| `V3_CACHE` | true, shared Dutch terms |
| `V3_TERMINAL` | false, requires cache enabled and immutable terminal states |
| `V3_LIMITER` / `V3_BULKHEAD` | true / true, independent admission and password CPU controls |
| `V3_PERMITS` / `V3_WAIT` / `V3_CARRIERS` | 1 per JVM / 100 ms / 4 virtual-thread carriers per JVM |
| `V3_TTL_SECONDS` / `V3_JITTER_SECONDS` | 600 / 60, subtract a random 0–60 s |
| `V3_CACHE_TIMEOUT_MS` / `V3_ADMISSION_TIMEOUT_MS` | 100 per operation on the respective Redis |
| `V3_SUBNET` / `V3_PROXY_IP` | 172.29.246.0/24 and 172.29.246.10. Change both if that subnet is occupied. |
| `V3_NAMESPACE` | Same across both processes. Rotate after a data restore. This also resets quota state. |
| `V3_<GROUP>_BURST` / `V3_<GROUP>_RATE` | [Admission policy and quota units](../adr/ADR-006-overload-protection.md) |
| `KRONYKA_POOL_SIZE_PER_INSTANCE` | 5 per process, 10 total |
| `KRONYKA_APP2_SETTLEMENT_ENABLED` | true. Disabling it leaves only the first worker. |

Use `SPRING_PROFILES_ACTIVE=benchmark` to expose authenticated Actuator metrics on
loopback port 9091 **inside** each JVM container. The default profile exposes health
on 8080. Do not publish the management port. The Nginx health route checks only the
gateway. Check readiness on each app and an actual API response as well. Keep both
Redis ports private. Data cache uses allkeys-lru. Admission uses a separate noeviction
store. Both have a 64 MiB Redis limit, no snapshots and a 128 MiB container ceiling.
Both stores use `restart: unless-stopped`. A process exit triggers a restart.
An operator stop requires a manual start. A hung process requires separate intervention.
Restarting admission Redis resets budgets. Review [deployment security](../../DEPLOYMENT.md).
The V3 proxy retries only GET and HEAD on connection errors, timeouts, 502 and 504.
It forwards application 503 responses unchanged. Treat a disconnected write as
ambiguous and check PostgreSQL-backed state before attempting it again.

## Verify from a checkout

Use JDK 25, the Gradle wrapper, Python 3.11+ and a working Docker engine. The test
fixture ports 55432 and 56379 must be free. P2's guard requires a disposable database ending
in `_test`. The race suite clears it. The commands below use only that private database.

```powershell
$env:C02_REDIS_PORT = '56379'
docker compose -p p3-regression -f deploy/postgres-test/compose.yaml up -d --wait
$env:KRONYKA_PG_TEST_URL = 'jdbc:postgresql://127.0.0.1:55432/kronyka_test'
$env:C02_MEASURE = 'true'
.\gradlew.bat build bootJar --rerun-tasks
$env:KRONYKA_CACHE_DUTCHPRICE_ENABLED = 'true'
$env:KRONYKA_CACHE_DUTCHPRICE_PORT = $env:C02_REDIS_PORT
$env:KRONYKA_CACHE_DUTCHPRICE_NAMESPACE = 'p3-regression'
$env:KRONYKA_CACHE_TERMINAL_ENABLED = 'true'
.\gradlew.bat test --rerun --max-workers=2
docker compose -p p3-regression -f deploy/postgres-test/compose.yaml down
python -X utf8 -m unittest discover -s deploy/v3
```

Use a clean shell for the first pass. The price HTTP contract explicitly tests both
modes, and `CommittedCacheTest` explicitly activates both caches. The rest of the
suite follows the selected defaults. Admission is disabled during correctness races.

Build the local image from the tested JAR. The helper extracts the same layers and
uses the production runtime and AOT training stage from the Containerfile. The JAR
digest is an image label. A separate signing-key/AOT check runs without networking.

```powershell
$jar = (Get-Item build/libs/*.jar).FullName
$check = (Get-Item src/test/aot/verify.sh).FullName
docker run --rm --network none --mount "type=bind,src=$jar,dst=/app.jar,readonly" --mount "type=bind,src=$check,dst=/verify.sh,readonly" eclipse-temurin:25-jre sh /verify.sh
python -X utf8 deploy/v3/build_local.py kronyka-app:p3local
python -X utf8 deploy/v3/verify.py p3local
python -X utf8 deploy/v3/measure.py p3local --full --rate 15 --modes direct cache limit final bulkhead --saturate
```

The scripts print their private `build/v3/v3-*` directory. A fresh database is used
per invocation. The only host port is a random loopback gateway port. Run the suites
sequentially on an idle system for quantitative comparisons. The short mode exercises
the wiring. The full mode requires three valid runs per requested configuration.
The saturation case uses a further 60 s spike at 60 logins/s with the bulkhead
enabled alone. To regenerate the tables, replace RUN with the printed directory
name and run `python -X utf8 deploy/v3/report.py build/v3/RUN/measurements.json build/v3/RUN/comparison.md`.
See [results](RESULTS.md) for interpretation and the published local evidence subset.
The harness assumes default local budgets and quota settings. Use a shell without
unrelated Compose overrides. Use synthetic test accounts only.

The single-IP login budget is checked on both JVMs before each mode. The local
gate counts successful and BCrypt-refused attempts against burst plus refill
through the last spike response, with a one-token rounding allowance. It compares
admitted warm-up, spike and recovery attempts and rejections with both Actuator
deltas. Missing quota evidence invalidates a protected run. The historical
pre-review measurements lack these fields. Keep them separate from new runs.
In `verify.py`, an intentional quota-store outage must fail the k6 thresholds
with exit 99. Each unexpected response is grouped by scenario, route, final
replica, HTTP status and application code. The expected failed probe is excluded
from all performance comparisons.

## Operational response and rollback

* Inspect per-replica `kronyka.dutch.price.cache`, `kronyka.terminal.cache`,
  `kronyka.cache.committed`, `kronyka.auction.change.publish.failures`,
  `kronyka.auth.bcrypt.*`, `kronyka.admission`, `hikaricp.connections.*` and
  `kronyka.settlement.*`. Compare Redis evictions, expiry, memory and PostgreSQL
  query volume with valid business completions. The B06 counter measures callbacks
  and cannot determine bid counts or winners.
* For cache degradation set `V3_TERMINAL=false` and `V3_CACHE=false`, recreate
  both apps with the same Compose files and check database capacity. Namespace a
  cold restart separately when data may have been restored. Avoid global flushes.
* For admission failure expect 503/1011. Restore the quota store and verify refill.
  Only disable admission with an external limit or in a controlled lab. Keep BCrypt
  enabled for real traffic. A 429/1010 includes whole seconds in `Retry-After`.
  A 503/1009 means BCrypt capacity, 2013 price capacity and 2014 detail capacity.
* To return to the earlier application, drain traffic, stop the V3 stack without
  deleting volumes and start the reviewed V2 image with the same project, database
  and credentials using only the base and scale files. Recheck migrations, both
  workers and health. Do not roll back the V1 pagination index for a V3 rollback.
  A disconnected write can have committed. Check authoritative state before retrying.
* After release review, the team can merge the approved PR and tag the reviewed
  revision. These deployment commands do not publish a release.
