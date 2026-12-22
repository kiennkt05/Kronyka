# P3 local integration QA

The [handoff](HANDOFF.md) contains the current deployment and test commands.
See the [Kaggle evidence](kaggle-phase7-2026-12-19/RESULTS.md) separately.

## Final regression, December 19

The integrated application passed 358 tests in each cache mode including 89
PostgreSQL tests per mode, with zero skips. See [XML totals](kaggle-phase7-2026-12-19/gradle.json).
Docker lost connectivity during the first enabled run and 86 tests failed.
After Docker recovered, the entire enabled suite passed against fresh services.
Both runs used JDK 25, PostgreSQL 18.7, Redis 7.4.2, the environment from the
[handoff](HANDOFF.md) and the JVM options below. The enabled namespace was
`phase7-regression`. No production database was used.

```sh
./gradlew --offline --max-workers=2 --console=plain test --rerun bootJar
python -X utf8 -m unittest discover -s deploy/v3
python -X utf8 -m unittest discover -s src/test/k6/profile
```

## December 13 review regression

Both [JUnit XML summaries](evidence/review-2026-12-13/gradle.json) have 330 passes,
including 85 PostgreSQL tests, with zero failures, errors or skips. The same
disposable PostgreSQL 18.7 and Redis 7.4.2 services were used on loopback ports
55432 and 56379. Both runs used JDK 25, Gradle 9.8.0, `C02_MEASURE=true` and
`JAVA_TOOL_OPTIONS=-XX:ActiveProcessorCount=4 -Dspring.test.context.cache.maxSize=6`.

| Local command | Result |
|---|---|
| `gradlew.bat --offline --console=plain --max-workers=2 test --tests 'example.kronyka.integration.postgres.*' --rerun bootJar` | 85 tests. The CI evidence collector found zero skips. Both CI jobs now provide a health-checked Redis service. No hosted job was triggered locally. |
| `gradlew.bat --offline --console=plain --max-workers=2 build bootJar --rerun-tasks` | Build passed with default cache flags. |
| `gradlew.bat --offline --console=plain --max-workers=2 test --rerun` | Both caches enabled, namespace `p3-reviewfix`. The warm Dutch test observed zero database loads in 128 requests. |

The two new PostgreSQL/Redis cases failed against the original implementation.
With the fix, 48 concurrent warm terminal reads bypassed a blocked local fill
after a peer published a sale. A waiting reader reused a committed sale without
another Redis read. A waiting reader of a live snapshot fetched current state
after a concurrent purchase. The existing timeout, rollback and corruption
tests remained enabled.

The isolated Nginx regression covers six HTTP methods and four faults. The
old gateway retried DELETE and PUT after a lost response, 502 or 504. The
V3 gateway limits failover to GET and HEAD. All methods preserve 503 responses.
The fixture uses two fault responders. It does not infer commit success from
transport behavior.

The runtime build used `python -X utf8 deploy/v3/build_local.py kronyka-app:p3reviewfix`.
The JAR hash matches the runtime image label. The offline AOT script in
[the handoff](HANDOFF.md) passed training, key rotation, missing-key refusal
and dev startup. The private two-replica run used
`python -X utf8 deploy/v3/verify.py p3reviewfix` with subnet `172.29.245.0/24`
and gateway `172.29.245.10`. See the [verification record](evidence/review-2026-12-13/verification.json).

The first outage probe tried to sample a stopped service. Its replacement skips
only that container in the fault probe. The first automatic-restart check ran
the Redis client inside the terminating container, which killed the client
with exit 137. The corrected probe requests shutdown from the other container.
Both incomplete runs are excluded. A complete rerun required new process IDs,
fresh data, successful requests and a passing terminal audit. An explicit
Compose stop still uses a manual restart in the separate outage case.
The standalone `compose.redis.yaml` and `compose.admission.yaml` services
also passed an isolated process exit check. Both returned a new Redis run
ID and PONG without operator intervention.

The [latest comparison](COMPARISON.md) comes from the [post-review measurements](evidence/review-2026-12-13/measurements.json).
All 15 runs passed the shared runner and report checks. Two replicas together
admitted 125 + 140 authentication requests in the first limiter trial. k6 counted
61 warm-up, 188 spike and 16 recovery successes. Both sources recorded 712 rejections.
An in-memory copy of the third limiter trial changed to 900 successes and one
rejection failed validation even when the counter totals were changed to match.
The original file was preserved. See [results](RESULTS.md) for latency and caveats.

The load command was `python -X utf8 deploy/v3/measure.py p3reviewfix --full --rate 15 --modes limit final direct cache bulkhead --saturate`.
The [60/s spike](evidence/review-2026-12-13/saturation-result.json) recorded
964 + 965 JVM refusals and 1,929 corresponding k6 responses. All 17 recovery
logins succeeded. The Python suite passed nine tests with
`python -X utf8 -m unittest discover -s deploy/v3`, including the report gates
and the 24-case Nginx retry matrix.

## Original integration run before review

The following evidence uses the earlier image and measurement schema.

| Gate | Evidence |
|---|---|
| C01 | The disposable two-node project applied migrations, verified safe repetition, authenticated a token across both JVMs and exercised each worker in isolation. |
| C02 | The three public query routes use the new application reader. Full HTTP tests cover terminal prices, unknown IDs and wrong auction types. Tests on both sides of deadlines recalculate the original formula and phase. |
| C03 | [CommittedCacheTest](../../../src/test/kotlin/example/kronyka/integration/postgres/CommittedCacheTest.kt) checks real transactions and Redis, late fill, loss, rollback, duplicate delivery, rejected loads and corrupt projections. [Docker evidence](evidence/local-2026-12-13/verification.json) checks purchase and settlement across replicas, stampede, pause, disconnect and recovery. |
| C04 | HTTP tests verify JWT algorithm, subject, signature, expiry and documented errors. The Docker suite verifies IP, user and writer budgets, forwarded headers, 429, 503 and gateway health. AOT training, reload with a different key, missing key refusal and dev startup passed on the JDK 25 image. |
| C05 | [Original comparison](evidence/local-2026-12-13/COMPARISON.md) covers 15 accepted runs on one image. [Saturation](evidence/local-2026-12-13/saturation-result.json) separately exercises 503/1009. The audit trigger observed eight terminal writes. The two failure/rejoin probes returned 252 successful price reads in total. |
| C06 | [Consolidation](../FINAL_REPORT.md), [architecture](REPORT.md), ADRs, [benchmark reproduction](KAGGLE.md) and deployment rollback. Release publication remains with the team. |

### Regression method

Both earlier passes completed with **328 executions, 328 passed, zero failures,
errors or skips**, including 83 PostgreSQL executions each. The [JUnit XML
summary](evidence/local-2026-12-13/gradle.json) includes counts by class and
the cold/warm MockMvc samples. Both passes used JDK 25, Gradle 9.8.0,
`C02_REDIS_PORT=58104`, `C02_MEASURE=true` and
`KRONYKA_PG_TEST_URL=jdbc:postgresql://127.0.0.1:55432/kronyka_test`.

| Pass | Actual command and additional environment |
|---|---|
| Cache off | `.\gradlew.bat --offline build bootJar --rerun-tasks --console=plain` |
| Cache on | `.\gradlew.bat --offline test --rerun --max-workers=2 --console=plain`, both cache flags true, price port 58104, namespace `pg-v3-full` |

The first cache-on attempt ran alongside Docker tests and stopped on a native
memory allocation failure. That partial run is excluded. The successful repeat
ran after k6 with `JAVA_TOOL_OPTIONS=-XX:ActiveProcessorCount=4 -Dspring.test.context.cache.maxSize=6`.
These settings limit test-runner resources. The test class lists and counts match.
No release timing inference uses the MockMvc samples. Warm terms saved all 128
DB loads per pass but were slower than direct in-memory H2 in both passes.
The local JAR SHA-256 matches the label on the image used for the complete
Docker checks. The extracted-JAR AOT verification and the Alpine runtime build
both passed. No separate lint task is configured in this Gradle build.

The Docker commands used `python -X utf8 deploy/v3/build_local.py kronyka-app:p3gate`,
`python -X utf8 deploy/v3/verify.py p3gate` and the full measurement command
from [HANDOFF.md](HANDOFF.md) with tag `p3gate`. The protected rerun used
`python -X utf8 deploy/v3/measure.py p3gate --full --rate 15 --modes limit final`.
Both measurement projects used subnet `172.29.245.0/24` and proxy `172.29.245.10`.
The source checks used `python -X utf8 -m compileall -q deploy/v3`, the report
generator, local Markdown link checks and `git diff --check`.

The test suite uses the private PostgreSQL race database alongside H2 and Redis.
The dedicated contract tests force their own modes. The real integrated correctness
races run with request limiting off. Five Dutch API tests still carried a legacy
disable annotation even though they already supplied bearer tokens. Enabling them
restored coverage of a conflict, missing price, valid and invalid creation and purchase.

An enclosing transaction previously hid whether HTTP reads could safely populate
Redis. The fixture now commits before requests and deletes only its own rows.
The required load counts are unchanged. A separate rollback check requires
that neither price terms nor terminal details be stored before commit.
The outage probe initially observed a 503 during a paused Redis. Price loading
now avoids a write after a failed read. A separate timed-out write case still
verifies that the database response is preserved.

### Integrated change inventory

All Kotlin paths below start at `example/kronyka` in their respective main or
test source trees. The original independent inventory follows this section.
No source file was removed. Changes in GUIDE remain outside the deliverable.

| Area | Added | Updated |
|---|---|---|
| Deployment | `compose.v3.yaml`, `deploy/v3/{build_local.py,compose.test.yaml,lab.py,measure.py,nginx.conf,report.py,spike.js,verify.py}` | `.env.example` |
| Application | `application/AuctionReads.kt` | — |
| Infrastructure | `infrastructure/cache/{AuctionCacheInvalidator,RedisTerminalCache}.kt` | `infrastructure/cache/{DutchCacheConfig,DutchPriceCache}.kt`, `infrastructure/config/{AuctionConfig,AuctionUseCaseConfig}.kt`, `infrastructure/security/BCryptBulkhead.kt` |
| HTTP | — | `presentation/controller/{AuctionController,AuctionApi}.kt`, `presentation/advice/GlobalExceptionHandler.kt`, `presentation/dto/ErrorCode.kt` |
| Tests | `integration/postgres/CommittedCacheTest.kt` | `infrastructure/cache/{DutchPriceCacheTest,DutchPriceHttpTest}.kt`, `infrastructure/security/JwtSecurityTest.kt`, `presentation/controller/{AuctionControllerTest,DutchAuctionControllerTest}.kt` |
| Documentation | `docs/phase2/{MASTER_PLAN,AUDIT,FINAL_REPORT}.md`, `03-scalability/{HANDOFF,REPORT,RESULTS,COMPARISON}.md` and [local evidence](evidence/local-2026-12-13/) | README, deployment and Dutch cache guides, this QA log, ADR-005 and ADR-006 |

## Earlier independent acceptance checklist

| Step | Acceptance evidence required |
|---|---|
| C03.1–2 | Six B06 wire events and explicit target mapping, including scheduler settlement. No sensitive fields. |
| C03.3–4 | No delivery on rollback, refusal or no-op. Duplicates and late messages only evict. Simulate loss, expiry and stale fill fencing. |
| C03.5–6 | Time out and disconnect real Redis, observe fallback and recovery. Concurrent misses share loads and respect the DB cap. |
| C04.1–3 | Redis clients share one atomic decision. Check refill, bounded TTL, global and individual budgets and all routes. |
| C04.4–7 | Reject spoofed identity, preserve JWT validation, bypass operational endpoints, distinguish JSON 429 with retry delay from 503 during outage. |
| C04.8 | Separate test and development keys, reject absent or weak deployment configuration, train and load the JDK 25 AOT cache. |
| C05.1–2 | Three valid matched pairs at 20 logins/s. Separate higher rate must cause 503/1009 and recovery with zero dropped iterations and unexpected responses. |
| C05.3 | Exercise rate limits, cache temperature, Redis faults and mixed traffic against one app and isolated PostgreSQL. |
| C05.4 | Commit only the auth spike suite and measurements after validating files and results. |
| C06.1–2 | Record scope, alternatives, trade-offs, operational limits and integration gates in two proposed ADRs. |

This historical checklist predates V2 integration.

## Single-replica fault experiment

The [stored k6 results](resilience-2026-12-13.json) record 158 passing checks
and zero failures in nine cases. The [runner](../../../src/test/k6/scenarios/RESILIENCE.md)
uses private PostgreSQL and separate Redis instances.

| Probe | Observation |
|---|---|
| Cold and hot | Four keys loaded, eight cold misses including the leader recheck, then four hits |
| Mixed | 72 successful checks and zero dropped iterations |
| Cache timeout, disconnect and restart | Four correct prices in each case, including all four keys refilled on restart |
| Admission burst | 22 valid prices and 38 documented 429 responses despite varying untrusted forwarding headers |
| Admission outage | HTTP 503/1011 and health 200 |
| Admission restart | Four successful reads. Before validating pooled sockets on borrow, only three succeeded. |

The [B06 matrix](../adr/ADR-005-cache-aside.md) covers candidate mutable views.
The [admission ADR](../adr/ADR-006-overload-protection.md) describes the configured
policy and remaining operational limits.

## Build and regression

The final build used `gradlew.bat --offline --rerun-tasks build --console=plain`.
The final `python -X utf8 src/test/k6/scenarios/run_resilience.py` run used the JAR
from build/libs. Its SHA-256 matched the stored results. The preceding run also
passed all 158 checks with 24 allowed and 36 limited requests. Refill during the
burst can change this split. The auth spike evidence is in local commit 3644249.

On December 13, Gradle 9.8.0 and JDK 25 ran the full build with
`C02_REDIS_PORT` pointing to a private Redis 7.4.2 instance and `C02_MEASURE=true`.
The XML reports contained 218 tests, 213 passed, zero failures or errors and five
pre-existing disabled cases in the legacy X-User-Id Dutch class. The replacement
JWT-based Dutch tests ran. The warm price test made zero DB loads for 128 reads,
versus 128 loads without caching. The integrated Gradle suite uses H2 for database
tests. The Docker probes use PostgreSQL 18. Exposed deprecation warnings remain in
the existing user repository.

The [AOT check](../../../src/test/aot/verify.sh) trained an extracted JAR using a
disposable key, opened the resulting cache with mandatory AOT, checked that startup
failed without a deployment key and verified the dev profile. This check ran on the
Temurin 25 JRE image, independently of the Alpine image build.

See the [auth spike report](auth-spike-2026-12-13/RESULTS.md) for the selection of
matched runs, failed trials and scheduler settings.

## Change inventory

No tracked source file was removed. The scoped auth spike commit contains its own
scenario, runners, Compose file, README and two measurement folders. The other work
remains in the working tree.

| Directory | Added | Modified |
|---|---|---|
| Repository root | compose.admission.yaml | .dockerignore, .env.example, .gitattributes, .gitignore, Containerfile, README.md, compose.yaml |
| docs | phase2/adr/ADR-005-cache-aside.md, phase2/adr/ADR-006-overload-protection.md | DEPLOYMENT.md |
| docs/phase2/03-scalability | QA.md, resilience-2026-12-13.json, auth-spike-2026-12-09/{RESULTS.md, measurements.json}, auth-spike-2026-12-13/{RESULTS.md, replacement.json, diagnostic.json, saturation.json} | None |
| src/main/kotlin/example/kronyka/infrastructure/config | AdmissionDocs.kt | None |
| src/main/kotlin/example/kronyka/infrastructure/security | Admission.kt, AdmissionFilter.kt, RedisAdmission.kt | JwtTokenProvider.kt, SecurityConfig.kt |
| src/main/kotlin/example/kronyka/presentation/dto | None | ErrorCode.kt |
| src/main/resources | application-dev.yaml, redis/admit.lua | application.yaml |
| src/test/kotlin/example/kronyka/infrastructure/cache | B06Simulator.kt, B06SimulatorTest.kt | DutchPriceCacheTest.kt |
| src/test/kotlin/example/kronyka/infrastructure/security | AdmissionHttpTest.kt, AdmissionTest.kt, RedisAdmissionTest.kt | JwtSecurityTest.kt |
| src/test/resources | None | application.yaml |
| src/test/aot | verify.sh | None |
| src/test/k6/scenarios | RESILIENCE.md, compose.resilience.yaml, resilience.js, run_resilience.py | None |

The previously untracked auth spike suite also includes README.md, auth-spike-auction.js,
compose.auth-spike.yaml, report_auth_spike.py, run_auth_spike.py and verify_auth_spike.py
in src/test/k6/scenarios. The runner, README and Compose settings gained retry and
saturation options. The original workload and measurements are unchanged.
