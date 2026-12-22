# Phase 5 tuning for two JVMs sharing four CPUs

The [Phase 4 measurements](kaggle-calibration-2026-12-17/RESULTS.md) support a
separate [benchmark profile](../../../deploy/v3/phase5.env). Keep the base policy
on other topologies. One-CPU containers in particular need their own BCrypt test.
All rates below are requests per second across both JVMs unless scoped to an identity.

## Admission decisions

| Budget | Base refill | Phase 5 refill | Burst kept | Evidence and tradeoff |
|---|---:|---:|---:|---|
| Read | 250 | 300 | 500 | 106,486 read rejections. Direct sustained 500/s four times. At 400/s only two of four local probes passed. The 300/s refill passed all four at 300/s. |
| Anonymous GET per IP | 15 | 15 | 30 | Zero IP rejections. Preserve the shared NAT allowance and cap one anonymous source. |
| Authenticated GET per user | 30 | 30 | 60 | Zero reader rejections. Keep the higher polling allowance tied to a verified JWT. |
| Write | 50 | 100 | 100 | 30,490 global write rejections. The 100 operations/s direct run sustained 140 mutations/s four times. Target about 71% of that tested load. |
| Ordinary write | 30 | 60 | 60 | 356 rejections. Keep the 60% share and leave 40 mutations/s available to commit, reveal and purchase when ordinary traffic saturates. |
| Write per user | 6 | 6 | 12 | Zero writer rejections. Keep short action sequences possible while limiting repeated writes by one account. |
| Authentication | 15 | 15 | 30 | 10,289 rejections. With two slots at 30 and 40 offered logins/s even this cap saw 3 and 12 busy responses respectively. Retain CPU margin for auctions. |
| Login per IP | 3 | 3 | 10 | No per-IP pressure measured. Protect the password check while allowing retries. |
| Register per IP | 1 | 1 | 3 | No dedicated registration capacity sweep. Keep the stricter account creation budget. |

The margins are design choices. Phase 4 did not establish physical saturation.
Five successful write operations generate seven mutations including four ordinary
requests and two additional verification GETs. At 70 operations/s those consume
98 write, 56 ordinary and 28 read tokens/s. The ordinary budget is a subset of
the global write budget. Unused capacity is shared, with no priority guarantee
between individual bidders. An empty global write bucket now refills in one second.
Do not infer sustained capacity from a short burst.

Phase 4 measured distributed traffic. Zero identity rejections gives no evidence
about a school or office sharing a NAT, account farming or real retry patterns.
Revisit identity limits with representative traffic before a public rollout.

## Dutch price and Redis

Across 280 non-smoke, non-injection Phase 4 points, diagnostic counters recorded
zero cache connection errors, cache timeouts, price refusals and admission
unavailability. This includes excluded points for fault accounting only. The
[resource samples](kaggle-calibration-2026-12-17/b/resource-usage.csv) can miss
short peaks. The maxima of per-run means below are not latency percentiles.

| Setting | Decision | Evidence |
|---|---|---|
| Price TTL and jitter | Keep 600 s minus 0–60 s | Same-key 500/s used a median of two DB loads per run. Hot 10/s used zero. No longer TTL can create reuse for unique keys. Only immutable inputs are stored and the price uses request time. |
| Cache Redis timeout | Keep 100 ms | Eight induced timeouts and eight connection errors recovered with five fallback loads. |
| DB read concurrency | Keep half of the five-connection pool, rounded down to two per JVM | Sampled maximum two, zero price DB wait timeouts. Leave three connections for other queries. |
| DB queue and timeout | Keep 16 and 200 ms per JVM | Zero queue-full events and zero sampled waiting reads. Keep same-key follower wait at 200 ms. |
| Price batch size and wait | Keep opportunistic grouping within 32 in-flight keys, 3,000 ms follower deadline | The batch closes on connection acquisition. No intentional fill delay. Maximum mean 1.087 keys, maximum mean wait 36.68 ms and zero batch timeouts. |
| Admission timeout | Keep 400 ms native and 1,200 ms decision deadline | Zero socket timeouts or deadline failures in normal operation. The fault point accounted for all 16 injected 503/1011 responses. |
| Pipeline size and wait | Keep 64 with immediate drain | Maximum mean 1.177 decisions and 0.188 ms mean queue wait. A deliberate wait would penalize single requests. |
| Admission queue | Keep 1,024 per JVM | Maximum sampled depth one, no full queue. A larger buffer could prolong overload. |
| Admission workers and connections | Keep eight per JVM | Zero borrow failures. Maximum mean decision time 1.686 ms. No evidence of pool exhaustion. |

## BCrypt

Keep the 100 ms semaphore wait and the existing BCrypt encoder and cost. In
[notebook B](kaggle-calibration-2026-12-17/b/summary.csv), changing only the slots
from one to two per JVM with admission off at 20 logins/s reduced busy responses
from 24 to zero across four attempts per configuration. Median login P95 fell
from 179.47 to 104.07 ms. Price goodput stayed at about 10/s with P95 moving
from 4.47 to 3.72 ms. With admission on at 20/s the two-slot group had 1,088
quota responses, zero busy responses and zero drops. At 40/s with both controls,
the single probe kept 10.02 price reads/s with P95 5.09 ms and P99 8.79 ms.
All 79 login points recovered. Four parallel hashes can occupy all four CPUs.
Do not infer that a longer wait or a larger authentication quota would be safe.

## Reproduction and rollback

The native [comparison](KAGGLE.md) and [calibration](CALIBRATION.md) runners read
the packaged profile. Each quota requires both burst and refill for Spring binding.
Start from a clean environment without higher-priority Spring overrides. The
checkpoint includes the profile and tooling digest. Use a new output directory
for every control. To reproduce a control change only the indicated profile
values before packaging. Keep the V3 JAR and other inputs fixed.

For [Compose](HANDOFF.md), export the deployment secrets separately and run

```sh
docker compose --env-file deploy/v3/phase5.env -f compose.yaml -f compose.scale.yaml -f compose.v3.yaml config --quiet
```

Compose retains its existing 100 ms admission socket timeout and CPU limits.
The native Docker tests below use the Kaggle JVM launcher with 400 ms. Avoid
comparing the two as identical environments. Remove the env file option for
base Compose settings. For a native rollback repackage with refills 250, 50,
30 and one permit. Change both JVMs together to avoid mixed budgets in Redis.
Keep the original Phase 4 bundle for exact historical reproduction.

## Independent Docker checks

See the [point ledger](phase5-local.csv). Join by experiment and point. The local
container shared a four-CPU quota between two JVMs, k6 1.4.2, PostgreSQL, Nginx
and both Redis processes. Phase 4 used k6 1.6.1 on Kaggle. The V3 JAR in both
environments has SHA-256 `99edbc6c1f06a9f5468dd75787fc963a7e041ee2ad8abc66c15faf0c2beb7747`.
Local results verify policy behavior. They cannot certify Kaggle or production capacity.

For each series use the native calibration command in a fresh directory with
`--modes calibration-final --groups GROUP --rates RATES --limit N`.
The runner warms up for 30 s and measures 60 s per point. Repeats retain the
same JVMs and reset fixtures and quotas. Independent series start new JVMs.
Use `python src/test/k6/profile/audit_calibration.py PATH_TO_CALIBRATION_RESULTS`
on private raw outputs. CSV files alone cannot reconstruct raw samples.

| Experiment | Group | Rates | N | Profile change |
|---|---|---|---:|---|
| r250 | read-heavy | 50 150 250 300 | 4 | Base read refill 250 |
| r300 | read-heavy | 50 150 250 300 | 7 | Final profile |
| m300 | mixed | 50 100 150 200 | 7 | Final profile |
| w300 | write-heavy | 30 70 | 5 | Final profile |
| wcheck | write-heavy | 30 50 70 | 6 | Final profile, independent restart with an intermediate step |
| a300 | authentication | 5 15 20 | 9 | Final profile |
| global, ordinary, writes | write-heavy | 70 | 1 | Read 400 throughout. Write and ordinary refill pairs of 50/30, 100/30, 100/60 respectively |
| readgrid | read-heavy | 50 100 150 200 250 300 400 | 13 | Read 400 |
| mixedgrid, writegrid, authgrid | Same as corresponding final series | Same | 10, 8, 9 | Read 400 |

At 300 GET/s, changing only the read refill removed 2,502 global rejections
from a control with 18,000 requests. Goodput rose from 258.30/s to about 300/s.
At 70 write operations/s, the first control rejected 2,251 global and 88 ordinary
requests. Increasing only global write left 1,041 ordinary rejections. Increasing
only ordinary next removed those rejections. Goodput was 31.02, 52.67 and 70.02
operations/s respectively. The controls crossed k6 thresholds. Use their counters
to explain rejections and exclude their latencies from performance comparisons.

The 400/s read candidate produced two clean attempts out of four at 400/s.
The other two dropped 1 and 431 iterations. The first also had seven anonymous
IP rejections. Neither had a global read refusal. The evidence cannot attribute
the drops to the global limiter. Keep the individual policy and use the lower
repeatedly clean point. Early direct jumps (`reads` and `mixed`) failed warm-up
even though their measurement windows returned exit zero. `readbase` used the
same 50 to 400 jump at a refill of 250. Three six-second diagnostics (`read0`,
`write0`, `write1`) used the earlier runner with one slot. The cold read jump
dropped 1,362 iterations and recorded three flight-limit 503/2013 responses.
The quick write change also doubled the burst. Exclude these short runs from
the independent comparisons. No failed attempt was reclassified.

## Final profile results

All 83 local points were checked against the raw streams, Actuator and checkpoint
hashes. The runner accepted 70 and excluded 13 across all profiles. The final
profile accounted for 34 points, 32 accepted and two excluded, with 267,276
measurement requests. There were no 503s, request timeouts or failed business
verification reads in these 34 windows. All 1,088 quota responses were global
authentication refusals at 20 offered logins/s. Recovery succeeded 188/188.

| Target | Accepted / attempted | Median goodput/s | Median P95 ms | Median P99 ms |
|---|---:|---:|---:|---:|
| 300 GET/s | 4/4 | 300.01 | 10.63 | 12.25 |
| 200 mixed operations/s | 4/4 | 200.02 | 8.43 | 9.81 |
| 70 write operations/s | 6/8 | 70.02 | 6.80 | 8.92 |
| 10 price GET/s alongside 20 login attempts/s | 4/4 | 10.02 | 3.75 | 5.34 |

Medians use accepted runs only. Latencies cover accepted work requests or the
price endpoint in the last row. Login goodput was 15.48/s including initial burst.
In w300 the first repeat dropped 33 iterations with P95 320 ms and sampled
Hikari pending depth 12 on JVM A. The next warm-up dropped 69. Neither measured
window had quota refusals. The independent wcheck series passed all four 70/s
attempts. The extra step and fresh JVMs prevent attributing recovery to either
factor. Treat 70/s as a validation target with observed variability.

The four-JAR local bundle used the Phase 4 binaries and 35 checksummed inputs.
The final tooling digest is `ac87ca94d367ac60ffed97e8c8993457cccf3b7e9ae6598f418197fdaa78f300`.
Repeat on Kaggle before using these results as a release comparison.
