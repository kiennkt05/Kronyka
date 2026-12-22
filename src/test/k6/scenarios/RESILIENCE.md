# C05 single-replica resilience checks

Build the application using JDK 25 and run from the repository root with Docker and Python 3.

```powershell
.\gradlew.bat bootJar
python -X utf8 src/test/k6/scenarios/run_resilience.py
```

The runner provisions an isolated application, PostgreSQL 18, k6 and separate Redis
instances for cache and quota. Only the app binds to an ephemeral loopback port.
The runner seeds four real accounts and four auctions through HTTP and removes the
private project and its disposable volumes on exit. It never pauses a development service.

Each case must pass every check. Cold reads must populate all four keys. Warm reads
must cause four Redis hits. Mixed traffic sends five price reads and two logins per
second for ten seconds with zero dropped iterations. During cache pause and disconnect,
the same prices must come from bounded database fallback. Recovery must repopulate
all four keys. A burst from one peer with varying untrusted forwarding headers must
produce both valid prices and 429/1010 with Retry-After. Stopping the quota store must
produce 503/1011 and leave health available. Every price must succeed after restart.

Inspect `build/c05/c05-resilience-*/results.json` and the individual k6 summaries.
The test overlay adjusts anonymous and registration budgets for these fixtures.
These are correctness probes. Use longer dedicated runs to estimate steady-state capacity.
