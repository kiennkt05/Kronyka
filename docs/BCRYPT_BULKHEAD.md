# BCrypt concurrency limit

Registration and login share one fair semaphore per application replica. Only password hashing and verification occupy a permit. A request that exhausts its wait budget receives HTTP 503 with application code 1009. An interrupted waiter restores the thread interrupt flag and receives the same capacity error. Both paths leave the user record and JWT issuance untouched.

## Configuration

Spring properties under `kronyka.auth.bcrypt-bulkhead`:

| Property | Default | Meaning |
|---|---|---|
| `enabled` | `false` | Enable the shared BCrypt concurrency limit. |
| `max-concurrent` | `2` | Positive number of active BCrypt calls per replica. |
| `wait-timeout` | `100ms` | Maximum permit wait. Zero rejects immediately when all permits are occupied. |

For example, start the application with `--kronyka.auth.bcrypt-bulkhead.enabled=true`. The limit leaves BCrypt strength unchanged. Two replicas with two permits each can run four BCrypt operations concurrently.

## Metrics and calibration

Use the configured Micrometer registry to read the following series when the bulkhead is enabled. Group by `operation` (`encode` or `matches`).

| Meter | Interpretation |
|---|---|
| `kronyka.auth.bcrypt.active` | Sum the gauges across both operations for current occupied permits on one replica. |
| `kronyka.auth.bcrypt.wait` | Timer for acquisition attempts, including timed-out and interrupted waits. |
| `kronyka.auth.bcrypt.execution` | Timer for admitted work, including delegate failures. |
| `kronyka.auth.bcrypt.rejected` | Counter split by `reason=timeout` or `interrupted`. |

The defaults are development settings. Use V1 CPU and BCrypt timings to choose an initial capacity, then validate V2 with simultaneous authentication spikes and valid auction traffic across both replicas. Compare auction goodput and P95 with the bulkhead enabled and disabled at the same resource budget.
