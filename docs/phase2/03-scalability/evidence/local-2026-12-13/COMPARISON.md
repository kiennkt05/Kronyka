# Local five-mode comparison

Image `sha256:a2c6a3ca8590b9b2b9210139d9c5982023727c01284d67cf30f9c05f6f6a0ca2`. JAR SHA-256 `8434a452923d661ae995b47bf20c5d95fb00914183b681b5f1096dac51a57bec`.

Each of three valid repetitions per mode requests 15 logins/s and 10 auction reads/s for 60 seconds. Cells show the median [minimum–maximum] of run values. Latency is for accepted auction reads.

| Mode | Reads/s | P50 ms | P95 ms | P99 ms | Login OK | 429/1010 | 503/1009 |
|---|---:|---:|---:|---:|---:|---:|---:|
| direct | 10.02 [10.02–10.02] | 3.76 [3.52–5.91] | 5.25 [4.90–9.47] | 7.28 [5.94–65.19] | 901 [900–901] | 0 [0–0] | 0 [0–0] |
| cache | 10.02 [10.02–10.02] | 2.79 [2.60–4.29] | 4.68 [4.50–6.86] | 5.97 [5.82–15.35] | 901 [900–901] | 0 [0–0] | 0 [0–0] |
| limit | 10.02 [10.02–10.02] | 5.22 [4.76–6.18] | 8.78 [8.17–10.37] | 11.27 [11.12–25.19] | 188 [188–188] | 713 [713–713] | 0 [0–0] |
| bulkhead | 10.02 [10.02–10.02] | 4.44 [3.17–4.93] | 8.58 [5.19–10.21] | 47.63 [20.84–1455.81] | 893 [854–901] | 0 [0–0] | 8 [0–46] |
| final | 10.00 [10.00–10.02] | 3.56 [3.19–4.03] | 5.97 [5.60–7.11] | 9.14 [9.05–9.22] | 188 [188–188] | 713 [712–713] | 0 [0–0] |

The following counters cover the whole trial including warm-up and recovery. SQL includes worker scans and multiple statements per page. Cache counters are Redis lookups. DB loads count requests for price terms. End memory is a cgroup snapshot.

| Mode | Auction SELECTs | Price loads | Hits | Misses | App CPU cores | Redis CPU cores | DB CPU cores | Proxy CPU cores | Total service MiB |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| direct | 982 [982–985] | 722 [721–722] | 0 [0–0] | 0 [0–0] | 0.727 [0.701–0.969] | 0.034 [0.032–0.037] | 0.020 [0.019–0.022] | 0.012 [0.012–0.015] | 740 [721–759] |
| cache | 262 [260–264] | 0 [0–2] | 722 [720–722] | 0 [0–4] | 0.678 [0.673–0.773] | 0.034 [0.033–0.035] | 0.016 [0.016–0.016] | 0.012 [0.012–0.013] | 753 [736–758] |
| limit | 982 [982–983] | 722 [721–722] | 0 [0–0] | 0 [0–0] | 0.322 [0.297–0.451] | 0.040 [0.039–0.042] | 0.018 [0.017–0.020] | 0.013 [0.013–0.013] | 738 [726–756] |
| bulkhead | 986 [986–986] | 722 [722–722] | 0 [0–0] | 0 [0–0] | 0.846 [0.733–0.860] | 0.036 [0.034–0.044] | 0.020 [0.019–0.033] | 0.014 [0.013–0.018] | 750 [731–750] |
| final | 260 [260–262] | 0 [0–0] | 721 [721–722] | 0 [0–0] | 0.286 [0.282–0.296] | 0.041 [0.039–0.042] | 0.014 [0.013–0.015] | 0.012 [0.011–0.013] | 769 [762–770] |

Maxima across the three runs and both processes. Gauges and locks are sampled. An empty queue between samples can hide short waits. Timer maxima may roll across repetitions.

| Mode | Active DB | Pending DB | Waiting locks | Active BCrypt | Waiting BCrypt | Wait ms | Execution ms |
|---|---:|---:|---:|---:|---:|---:|---:|
| direct | 0 | 0 | 0 | n/a | n/a | n/a | n/a |
| cache | 0 | 0 | 0 | n/a | n/a | n/a | n/a |
| limit | 1 | 0 | 0 | n/a | n/a | n/a | n/a |
| bulkhead | 1 | 0 | 0 | 1 | 1 | 1800.42 | 2714.43 |
| final | 1 | 0 | 0 | 1 | 0 | 100.91 | 287.65 |

Every included run has zero unexpected responses, timeouts, dropped iterations and pool timeouts. Both peers receive traffic and recovery admits at least 16 logins.

* Cache-only change in median P95 versus direct reads was -10.8%.
* Cache-only change in median auction SELECTs versus direct reads was -73.3%.
* Excluded final-1 with k6 exit 99. Dropped iterations = 0, timeouts = 0, unexpected outcomes including timeouts = 1.
