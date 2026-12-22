# Dutch price read cache

For V3 use the [integrated handoff](phase2/03-scalability/HANDOFF.md) and
[B06 matrix](phase2/adr/ADR-005-cache-aside.md). The standalone settings and
historical measurements below cover price parameters only. V3 also supports
optional committed SOLD and SETTLED projections. Reads in an enclosing transaction
bypass Redis. A Redis read failure skips the cache write on that request.

The public price endpoint shares five immutable price parameters across readers. Each GET computes the price for its own request time. Details, status, bid counts, lists, purchases and settlement still read their authoritative data. The default build runs with caching disabled and needs no Redis connection.

## Run and compare

Supply [deployment secrets](DEPLOYMENT.md) and start the local app, PostgreSQL and Redis with `docker compose -f compose.yaml -f compose.redis.yaml up -d --build`. The overlay enables the cache and keeps Redis on the Compose network. For a direct-read comparison run the same image with the base Compose configuration and the same seed. Set `DUTCH_PRICE_NAMESPACE` to a unique environment and seed identifier before starting the overlay. Change it when restoring a data set that may reuse auction IDs.

All properties below are under `kronyka.cache.dutch-price`.

| Setting | Default | Purpose |
|---|---:|---|
| enabled | false | Route GET price through Cache-Aside |
| host / port | localhost / 6379 | Private Redis endpoint |
| namespace | kronyka-local | Environment and dataset scope |
| ttl-seconds / jitter-seconds | 600 / 60 | Subtract a random 0–60 seconds on fill |
| timeout-millis | 100 | Redis connect, socket and pool acquisition timeouts |
| wait-millis | 200 | Maximum wait for a concurrent fill before trying a bounded independent DB read |
| max-waiters | 32 | Concurrent followers permitted per key per replica |
| max-flights | 32 | Distinct price keys being filled per replica, including the Redis recheck and publication |
| max-loads | Half the database pool, minimum one | Optional lower ceiling on concurrent origin reads per replica |
| db-queue-capacity | 16 | Waiting origin reads per replica across all keys, zero for immediate refusal when busy |
| db-wait-millis | 200 | Maximum wait for a DB slot after the immediate attempt, also applied to fallback |
| batch-wait-millis | 3000 | Maximum wait for another key's loader to finish the shared query |

A missing or invalid auction is never cached. When Redis fails, the reader uses its share of DB capacity. A failed Redis write leaves a successful DB response usable. A saturated loader returns HTTP 503 with application code 2013. Redis entries are versioned by representation; change the key version if the stored schema changes.

## Verification and measurement

For the optional Redis integration tests, point `C02_REDIS_PORT` at a disposable localhost Redis service. For example, launch one with `docker run --rm -d --name kronyka-c02-test -p 127.0.0.1:16382:6379 redis:7.4.2-alpine`, then run:

```powershell
$env:C02_REDIS_PORT = '16382'
$env:C02_MEASURE = 'true'
.\gradlew.bat test bootJar --rerun-tasks
```

Remove the disposable container with `docker stop kronyka-c02-test`. The local measurement uses MockMvc and H2, issues the same 128 GETs twice per mode and reports repository loads and P95 in the Gradle test XML under `build/test-results/test`. The first pass uses new IDs; the second repeats them. Use the shared PostgreSQL/k6 benchmark protocol for release comparisons.

Micrometer counter `kronyka.dutch.price.cache` has a bounded `event` tag. Read `hit` and `miss` as Redis lookup counts: a load leader rechecks a cold miss before reading the DB. Compare `db_load` with successful GETs for origin reads per request. Track `read_error`, `write_error`, `decode_error`, `invalidated`, `fallback_db_load`, `coalesced`, `wait_fallback` and `rejected` to distinguish outages and overload. Use before/after deltas of `expired_keys` and `evicted_keys` from `docker compose -f compose.yaml -f compose.redis.yaml exec redis redis-cli INFO stats`; those two counters cover the whole Redis instance.

The gauges `kronyka.dutch.price.db.active`, `kronyka.dutch.price.db.waiting` and
`kronyka.dutch.price.flights` should drain to zero after the load stops.
At rest, the delta of `rejected` equals the sum of `flight_limit`, `waiter_limit`,
`db_queue_full`, `db_wait_timeout`, `batch_timeout` and `interrupted`. Each affected caller counts
once. A follower reaching its time limit increments `wait_timeout` and increments
`wait_fallback` only when it starts another DB read. Neither is a refusal reason.

Distinct cold keys can share one SQL query while a connection is pending.
`batch_join` counts joins, `db_load` counts requested IDs at query time and
`db_query` counts query attempts. A join can time out before a query starts.
Only valid terms are cached. See [ADR-005](phase2/adr/ADR-005-cache-aside.md)
for the bounds and failure behavior.
The [local batching comparison](phase2/03-scalability/price-batching-2026-12-15/RESULTS.md)
records the effect on refusals and accepted latency at each load.

## Docker-backed C02 results · 2026-12-08

PostgreSQL 18 and Redis 7.4.2 ran in Docker. The application and MockMvc ran in the host Gradle test JVM. Each cache mode used 128 seeded Dutch auctions. Pass 1 read each ID once, then pass 2 repeated the same IDs in the same order. All 512 sequential GETs returned HTTP 200 and the expected price of 50,000 VND. All 10 C02 tests passed.

| Price cache | Pass | GETs | Database loads | P95 (ms) |
|---|---|---:|---:|---:|
| Disabled | 1 · first reads | 128 | 128 | 6.0010 |
| Enabled | 1 · cold cache | 128 | 128 | 10.9614 |
| Disabled | 2 · repeated reads | 128 | 128 | 3.7248 |
| Enabled | 2 · warm cache | 128 | 0 | 4.8103 |

On repeated reads, the warm cache eliminated all 128 repository loads. P95 increased by 1.09 ms (29.1%) compared with repeated direct reads. Across both passes, enabling the cache halved total loads from 256 to 128. The load counter measures calls to fetch Dutch price parameters from the repository. P95 covers MockMvc request processing and response assertions. This single local run measured sequential latency; concurrent throughput and k6 release benchmarks remain unmeasured.

The four samples are recorded in the Gradle XML reports for `DirectDutchPriceHttpTest` and `CachedDutchPriceHttpTest` under `build/test-results/test/`. Both reports include a PostgreSQL JDBC connection in the startup log.
