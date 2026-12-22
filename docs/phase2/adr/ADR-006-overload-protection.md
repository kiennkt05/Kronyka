# ADR-006 · Admission and authentication isolation

**Implemented and verified on two replicas sharing four CPUs.** Capacity on
other machines requires a new measurement.

The table below records the base policy. The [Phase 5 benchmark profile](../03-scalability/PHASE5.md)
uses the measured four-CPU topology and keeps the same individual limits and burst sizes.

## Context and decision

Login CPU spikes can delay otherwise independent auction reads. A token bucket bounds
arrival rate and allows a short burst. A semaphore bounds concurrent BCrypt operations
per JVM. Enable them independently so that measurements can separate the effects.
Use `compose.admission.yaml` for single-node development or `compose.v3.yaml`
after the scale overlay. Both Redis services stay private. Protect the network from untrusted clients.

| Route | System burst / tokens per second | Individual burst / tokens per second |
|---|---|---|
| Login | Shared auth 30 / 15 | IP 10 / 3 |
| Registration | Shared auth 30 / 15 | IP 3 / 1 |
| Anonymous GET | Shared read 500 / 250 | IP 30 / 15 |
| Authenticated GET | Shared read 500 / 250 | User 60 / 30 |
| Ordinary writes | Shared write 100 / 50 and ordinary 60 / 30 | User 12 / 6 |
| Commit, reveal, Dutch purchase | Shared write 100 / 50 | User 12 / 6 |

The ordinary ceiling reserves global capacity for deadline operations. Every replica
must share the admission backend, namespace and configuration. Keys have one Redis
hash tag per environment. One Lua invocation uses Redis time, fixed-point balances,
all-or-none debits on quota rejection and expiry after a full refill (at most one hour).
An idle or restarted store starts full. Dedicated no-eviction Redis avoids cache pressure
resetting quotas. Local buckets would multiply capacity across replicas. Redis adds a
round trip and a dependency. Validate pooled connections before debiting. Avoid retries
on ambiguous timeouts. The application may reject a request whose debit succeeded.
Compose restarts each Redis process on exit unless explicitly stopped. This
restores service with empty state. No standby takes over during the outage.

## Operation

Set `KRONYKA_ADMISSION_ENABLED=true`, `KRONYKA_ADMISSION_HOST`, port and namespace.
Override both fields of a quota together, for example
`KRONYKA_ADMISSION_LOGIN_BURST=10` and `KRONYKA_ADMISSION_LOGIN_PERSECOND=3`.
Defaults live in AdmissionSettings. Each replica has eight platform workers and
eight pooled connections (`connections`). A worker immediately drains up to
`batch-size` (64) decisions from a bounded queue (`queue-capacity` 1024).
One connection validation covers the pipeline. Every request retains its own
atomic Lua operation and ordered reply. There is no timer to fill the batch.
The queue bounds memory and workers bound concurrent Redis I/O even on overload.

The default `timeout-millis` is 400 ms per socket, connection or pool wait.
`decision-timeout-millis` bounds the caller's total wait at 1200 ms, including
queueing and validation. Skip expired work before dispatch and before writing
each command. A queued cancellation does not cancel other callers' commands.
Once sent, a debit can succeed despite an HTTP timeout. Never replay an
ambiguous batch. A Redis command error affects only the corresponding reply.
Queue exhaustion, timeout and transport failures fail closed with 503/1011.
Only a confirmed quota refusal returns 429/1010 and Retry-After.

Track `kronyka.admission` by group and result, `kronyka.admission.failure`
by reason, queue depth and wait, pipeline size and duration, BCrypt wait,
auction goodput, P95/P99 and dropped iterations. Failure reasons are diagnostics
for queue and backend events. Count HTTP outcomes with the decision counter.
The k6 audit checks 429 separately and flags unavailable decisions during
timed traffic. The dedicated Redis outage probes still require 503/1011.

Leave server forwarded-header handling disabled. Configure exact proxy IPs via
`kronyka.admission.trusted-proxies` only when they overwrite or append the observed
peer to X-Forwarded-For. Walk from the trusted socket peer right to left until the
first untrusted address. Ignore other forwarding headers. Missing or ambiguous input
falls back to the peer. By default only the direct peer counts. Shared NAT may
penalize multiple clients. IP digests are pseudonymous and expire with the bucket.

Admission runs after centralized JWT verification and before BCrypt. Invalid tokens
never select a user bucket. Invalid GET credentials consume anonymous capacity before
a 401 if admitted. Unverified writes remain unauthorized. Non-API routes including
health, info and documentation bypass buckets and retain existing access rules.
Protect operational routes separately at the edge. Keep one random deployment signing
key across replicas as described in [deployment](../../DEPLOYMENT.md).

| Outcome | Response |
|---|---|
| Quota exhausted | HTTP 429, code 1010, Retry-After rounded up in seconds |
| Admission Redis unavailable | HTTP 503, code 1011, fail closed for metered requests |
| BCrypt capacity exhausted | HTTP 503, code 1009, strength unchanged |

A cache outage alone still allows bounded PostgreSQL reads. Admission failure trades
availability for a predictable ceiling. Disable admission only with external protection
or in controlled benchmarks. The V3 proxy overwrites forwarding headers, preserves
the socket address and passes application 503 responses without retry. It can
retry GET and HEAD on a different instance after transport failure, 502 or 504.
It sends each write at most once, including DELETE and PUT. Only its
configured address is trusted. Keep the network private and terminate TLS at the edge.

Compose maps `V3_<GROUP>_BURST` and `V3_<GROUP>_RATE` to the table above. Group
names are AUTH, LOGIN, REGISTER, READ, ANONYMOUS, AUTHENTICATED, WRITE, ORDINARY
and WRITER. All clients behind a single NAT can exhaust one IP bucket. The V1
50 reads/s experiment and P2's database saturation at high concurrency inform
the read ceiling. The smaller write budget reserves 20 of the 50 tokens/s for
deadline operations when ordinary writes saturate. It does not guarantee scheduling
for any individual bidder. The global auth rate is 15/s, below the 22/s pilot
that dropped work locally. A single source gets 3 logins/s after its burst.
Use one permit per one-CPU JVM, four virtual-thread carriers and a 100 ms wait.
The permits cover BCrypt only. No JDBC transaction surrounds the wait.
These settings are starting values for the measured local topology. Keep monitoring
per-operation wait, waiting, active, execution, rejected and per-group admission counters.
No JWT parsing shortcut was introduced.

## Calibrated policy and alternatives

Use the [checked profile](../../../deploy/v3/phase5.env) on the benchmark host.
Keep all burst sizes and individual quotas above. Raise shared read refill from
250 to 300/s, write from 50 to 100/s and ordinary from 30 to 60/s. The latter
leaves 40/s for deadline operations under sustained ordinary traffic. It cannot
guarantee a particular bid. Shared NAT and account farming remain limitations.
Raising individual limits would weaken fairness without addressing the global
rejections measured in [Phase 4](../03-scalability/kaggle-calibration-2026-12-17/RESULTS.md).
The local 400/s candidate passed only two of four attempts. The 300/s candidate
passed four. Keep admission isolated from cache eviction. Local fallback buckets
could double the budget and allow one client to exploit failover.

Keep 15 auth requests/s and allow two simultaneous hashes per JVM with a 100 ms
wait. With quotas off at 20 logins/s, two slots removed 24 busy responses over
four runs and reduced median login P95 from 179.47 to 104.07 ms. Four simultaneous
hashes can occupy the entire host. More permits or a longer backlog risk starving
auction requests. Preserve the encoder strength. With both controls enabled at
40 offered logins/s, [Phase 6](../03-scalability/kaggle-phase6-2026-12-18/RESULTS.md)
recorded 31 busy responses across four runs versus 87 before tuning. Login P99
rose from 188.90 to 213.23 ms while auction price goodput held at 10.02/s.
Track 429, 503/1009 and 503/1011 independently. Recalibrate if the number of
replicas or the CPU allocation changes.

See [BCrypt settings](../../BCRYPT_BULKHEAD.md) and [verification](../03-scalability/QA.md).
