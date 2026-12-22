# Kaggle Phase 4 calibration, 17 December 2026

[Notebook A](https://www.kaggle.com/code/nguyenphihung7a/kronyka-calibration-f405372) and
[notebook B](https://www.kaggle.com/code/nguyenphihung7a/kronyka-calibration-f405372-auth-price)
ran sequentially in two private CPU sessions. All times below use UTC+7.
The run used the original quotas. No deployment setting was changed.

## Decisions from the ten calibration questions

| Question | Measured result and interpretation |
|---|---|
| Stable read rate | With cache, admission and BCrypt protection enabled, 250 GET/s passed four of four attempts. The next step, 300, was rejected in part on all four. Without admission, 500 GET/s passed four of four. |
| Stable write rate | 30 business operations/s passed four of four with admission. This workload sends about 42 mutation requests/s and 12 verification GETs/s at that level. At 40 operations/s, 429s appeared in every attempt. Without admission, 100 operations/s passed four of four. |
| Mixed saturation | Admission constrained goodput between 100 and 150 operations/s. At 150, the median was 140.34 completed operations/s. The direct mode passed 500 operations/s four times. Physical saturation was not established in this grid. |
| Impact of limiting | At the top offered rate in each stream, paired probes with admission produced 48.34% less read goodput, 68.72% less write goodput and 41.33% less mixed goodput than cache alone. These diagnostics include deliberate rejection and lost prerequisites. They do not measure limiter overhead alone. |
| Most rejections | The read quota led with 106,486, followed by write 30,490, auth 10,289 and ordinary 356. All 147,621 quota rejections were 429/1010. The mix and number of repetitions affect these absolute counts. |
| Admission timeout onset | No spontaneous admission timeout or 503/1011 in the timed grid. Eight socket timeouts and eight connection failures produced 16 controlled 503/1011s during fault injection only. No onset rate can be inferred above the tested range. |
| Price saturation | No 503/2013. Same-key and distinct-key streams each reached 500 GET/s with cache alone. With admission, the highest clean step was 250, so the higher offered rates do not establish cache capacity under admission. |
| BCrypt concurrency | Prefer two slots per replica as the next candidate on this four-vCPU topology. It sustained 20 login/s plus 10 price GET/s without a limiter in four trials. With one slot the 20 login/s group had 24 busy responses. With admission active both sustained 15 login/s. Validate the candidate again if the CPU budget or auth quota changes. |
| Recovery | Every one of 1,637 recovery logins succeeded, and the first seeded price check passed within 2.03 s including its two-second delay. The job waits 12 s before the login recovery stream. Faster recovery was not measured. Both Redis stores passed the post-fault checks. |
| Load generator | No drops in A or Dutch price sweeps. The unprotected 40 login/s point exhausted 160 login VUs, dropped 300 iterations and recorded 117 request timeouts. Exclude it from capacity comparisons. k6 was constrained by occupied VUs at that point. Sampled CPU usage did not establish a k6 CPU bottleneck. |

## How to interpret the figures

A clean boundary requires the probe and three repeats at the offered rate, no failed gate, no dropped iterations, no rejections, no timeouts and at least 98% goodput. The runner's success flag also permits some controlled authentication rejections. Those points contribute to overload analysis only. Use measured bounds instead of extrapolating beyond the largest tested rate. P95/P99 refer to successful work responses. Medians of run percentiles are reported separately from single probes. Every full point has a 30 s warm-up and 60 s measurement. The short smokes do not establish capacity.

A ran approximately 12:14–15:19, followed by B at approximately 15:25–21:04. The environment used two application replicas with five PostgreSQL pool connections each, 4 vCPU, 30 GiB of cgroup memory and about 19.5 GiB free at launch. The JVMs, k6, PostgreSQL 18.7, Redis 7.4.2 and Nginx 1.30.0 share the host. Both sessions used Temurin 25.0.5.1 and k6 1.6.1. Neither is an isolated production capacity test.

| Stage | Points | Runner success | Excluded by runner |
|---|---:|---:|---:|
| A smoke, read, write, mixed | 106 | 82 | 24 |
| B smoke | 1 | 1 | 0 |
| B authentication | 55 | 52 | 3 |
| B authentication with two slots | 24 | 24 | 0 |
| B Dutch price including Redis faults | 97 | 85 | 12 |
| Total | 283 | 244 | 39 |

The 2,925,939 scheduled-window HTTP attempts include both smoke tests and 117 transport timeouts. Separate recovery requests and Redis fault probes are outside this count. There were 1,756 controlled 503/1009 login rejections. They are separate from 429/1010 and injected 503/1011.

## Authentication trade-off

The price stream targets 10 GET/s independently of login traffic. Actuator sampled a peak of one and two active BCrypt operations per replica in the respective protected configurations. The table compares matching workload settings. The two-slot 40 login/s and unprotected 40 login/s observations are individual stress probes.

| Limiter | Slots per replica | Login target/s | Attempts | Median login goodput/s | Login P95 ms | Price P95 ms | Price P99 ms | Total 429 | Total 503/1009 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Off | 1 | 20 | 4 | 19.94 | 179.47 | 4.47 | 6.60 | 0 | 24 |
| Off | 2 | 20 | 4 | 20.02 | 104.07 | 3.72 | 6.05 | 0 | 0 |
| Off | 2 | 30 | 4 | 29.83 | 170.15 | 6.60 | 8.98 | 0 | 53 |
| On | 1 | 20 | 4 | 15.45 | 144.16 | 5.56 | 9.17 | 1,087 | 7 |
| On | 2 | 20 | 4 | 15.48 | 107.83 | 5.03 | 8.99 | 1,088 | 0 |
| Off | 2 | 40 | 1 | 31.28 | 247.99 | 7.65 | 11.74 | 0 | 524 |

With both protections off, the failed 40 login/s probe saw price P95 of 1,117.46 ms and login P95 of 9,278.76 ms. The client could not sustain the schedule. The two JVMs consumed about 250 CPU seconds across work and drain while k6 consumed 5.87 CPU seconds. No causal speedup ratio is claimed from that failed comparison. The other two excluded authentication points crossed the 20% overload gate at 30 login/s with one slot and no limiter, each with 543 busy responses. All 79 login measurements passed the subsequent recovery check, including the three excluded points.

## Dutch price and Redis

| Workload | Direct P95 ms | Cache only P95 ms | Median cache-only DB loads per run |
|---|---:|---:|---:|
| Cold 10/s | 4.53 | 5.56 | 601 |
| Hot 10/s | 3.23 | 3.11 | 0 |
| Same key 500/s | 2.37 | 2.09 | 2 |
| Different keys 500/s | 3.15 | 3.96 | 30,001 |

These medians cover four successful samples per cell. The repeated-key case reduces DB reads substantially. Distinct cold keys add lookup work with no reuse. Read-heavy and mixed include other endpoints and cannot substitute for these price measurements.

All 12 excluded price points involved admission at 300–500 GET/s. Six distinct-key rows also say "cache counters do not match request stream". The original check compares DB loads with all attempted HTTP requests, including 429s that never reached the cache. For all six, DB loads equal attempts minus rate-limited requests. At 500/s this was 30,000 minus 14,502, or 15,498 loads. Preserve the original failures. A future validation should use admitted requests and retain the independent quota and scheduling gates.

The Redis fault point induced eight cache timeouts and eight connection failures. Concurrent fallback coalesced into five counted fallback DB loads across both events. Admission faults were counted separately. Cache recovery, expiry and both admission recovery phases were checked against the expected HTTP and business codes.

## Evidence and reproducibility

- [A results and caveats](RESULTS-A.md), [A points](a/summary.csv), [A resources](a/resource-usage.csv), [A quota counters](a/quota-breakdown.csv), [A rejection codes](a/rejection-codes.csv), [A provenance](a/provenance.json)
- [B points](b/summary.csv), [B resources](b/resource-usage.csv), [B quota counters](b/quota-breakdown.csv), [B rejection codes](b/rejection-codes.csv), [B provenance](b/provenance.json)

Join by stage, experiment and point. The two authentication experiments reuse point names. Raw ZIPs are private. The provenance files record environment details, measurement intervals, sizes and SHA-256 digests.

- Application and packaged tooling revision `f4053720beefd4d6bd39ed3c9261ec115217c5a4` includes P01 `d081362`, P02 `edd6e9b` and P03 `2b3aff7`.
- JAR SHA-256 `99edbc6c1f06a9f5468dd75787fc963a7e041ee2ad8abc66c15faf0c2beb7747`.
- Packaged tooling SHA-256 `74ad92f2e9f0a27a330ebc32b882247b46ff96e24f2bcc0b9d1348de5981905a`.
- Bundle SHA-256 `299c90f84f51c463c939c5efc4d6561d7682e45781e2f57dac6a43311683a0b4`.
- The notebook wrappers prebuilt Redis serially from the pinned archive. B additionally set the Spring BCrypt maximum to two for the second experiment only. No admission quotas were tuned.
