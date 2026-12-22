# Local five-mode comparison

Image `sha256:47e7004e4c375b72679f4cb4d7184a1237367921b8efec6111b507cfae9b8fba`. JAR SHA-256 `fbbf894fdc15a3f554b1d2f8e7ff42be601283b7465c8ca01d0df40927d9660d`.

Each of three valid repetitions per mode requests 15 logins/s and 10 auction reads/s for 60 seconds. Cells show the median [minimum–maximum] of run values. Latency is for accepted auction reads.

| Mode | Reads/s | P50 ms | P95 ms | P99 ms | Login OK | 429/1010 | 503/1009 |
|---|---:|---:|---:|---:|---:|---:|---:|
| direct | 10.00 [10.00–10.02] | 3.43 [3.23–4.26] | 4.95 [4.14–6.55] | 5.70 [5.18–37.34] | 901 [901–901] | 0 [0–0] | 0 [0–0] |
| cache | 10.02 [10.02–10.02] | 2.75 [2.41–3.74] | 4.50 [4.27–6.02] | 26.25 [6.12–49.94] | 901 [901–901] | 0 [0–0] | 0 [0–0] |
| limit | 10.00 [10.00–10.00] | 4.31 [3.81–5.62] | 6.30 [5.03–9.95] | 8.08 [6.09–13.23] | 188 [188–188] | 712 [712–713] | 0 [0–0] |
| bulkhead | 10.02 [10.02–10.02] | 3.43 [3.37–4.31] | 5.97 [4.41–6.36] | 23.98 [5.20–58.67] | 900 [899–901] | 0 [0–0] | 1 [0–2] |
| final | 10.02 [10.02–10.02] | 3.32 [3.12–4.45] | 5.22 [5.10–7.92] | 6.38 [5.83–10.94] | 188 [188–189] | 712 [712–713] | 0 [0–0] |

The following counters cover the whole trial including warm-up and recovery. SQL includes worker scans and multiple statements per page. Cache counters are Redis lookups. DB loads count requests for price terms. End memory is a cgroup snapshot.

| Mode | Auction SELECTs | Price loads | Hits | Misses | App CPU cores | Redis CPU cores | DB CPU cores | Proxy CPU cores | Total service MiB |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| direct | 981 [980–986] | 721 [720–722] | 0 [0–0] | 0 [0–0] | 0.677 [0.667–0.759] | 0.031 [0.031–0.032] | 0.017 [0.017–0.017] | 0.012 [0.011–0.012] | 747 [717–754] |
| cache | 260 [260–266] | 0 [0–2] | 721 [720–721] | 0 [0–4] | 0.663 [0.663–0.754] | 0.032 [0.032–0.033] | 0.015 [0.014–0.016] | 0.012 [0.011–0.012] | 755 [735–776] |
| limit | 981 [980–985] | 721 [720–721] | 0 [0–0] | 0 [0–0] | 0.291 [0.258–0.426] | 0.036 [0.034–0.037] | 0.015 [0.015–0.017] | 0.011 [0.010–0.012] | 739 [721–763] |
| bulkhead | 982 [981–984] | 722 [721–722] | 0 [0–0] | 0 [0–0] | 0.683 [0.676–0.766] | 0.032 [0.032–0.032] | 0.017 [0.017–0.018] | 0.012 [0.011–0.012] | 742 [719–752] |
| final | 262 [260–264] | 0 [0–2] | 722 [720–722] | 0 [0–4] | 0.269 [0.244–0.362] | 0.036 [0.036–0.037] | 0.012 [0.012–0.013] | 0.011 [0.010–0.011] | 758 [746–764] |

Maxima across the three runs and both processes. Gauges and locks are sampled. An empty queue between samples can hide short waits. Timer maxima may roll across repetitions.

| Mode | Active DB | Pending DB | Waiting locks | Active BCrypt | Waiting BCrypt | Wait ms | Execution ms |
|---|---:|---:|---:|---:|---:|---:|---:|
| direct | 0 | 0 | 0 | n/a | n/a | n/a | n/a |
| cache | 0 | 0 | 0 | n/a | n/a | n/a | n/a |
| limit | 1 | 0 | 0 | n/a | n/a | n/a | n/a |
| bulkhead | 1 | 0 | 0 | 1 | 0 | 100.32 | 241.77 |
| final | 0 | 0 | 0 | 1 | 0 | 52.24 | 201.78 |

Every included run has zero unexpected responses, timeouts, dropped iterations and pool timeouts. Both peers receive traffic and recovery admits at least 16 logins.
With admission enabled, the single-IP budget allows a burst of 10 and refills at 3/s. The spike includes BCrypt refusals in its token count. The bound uses time through the last response and one token for rounding. Both JVMs' total auth counters reconcile with k6 across all phases.

* Cache-only change in median P95 versus direct reads was -9.1%.
* Cache-only change in median auction SELECTs versus direct reads was -73.5%.
