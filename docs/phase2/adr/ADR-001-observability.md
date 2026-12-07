# ADR 001 — Benchmark observability

**Status** Accepted for Phase 1.

Use Spring Boot's existing Actuator and Micrometer registry. The benchmark profile
serves health, info, and metrics on a separate loopback management listener. The existing
Spring Security chain requires a valid bearer token for metrics. Health and info retain
their existing access. The default profile exposes health and info only.

Collect per-operation results and per-endpoint latency in k6. Tag authentication
preparation and record verification and preparatory requests independently from
the workload. Keep JFR, Hikari, and PostgreSQL sampling optional so the evaluator
can run paired tests with the same profiler overhead. The PostgreSQL statistics
extension is enabled by the disposable database helper.

Keep the default Hikari ceiling at 10 and connection timeout at 30 seconds.
These are explicit controls for reproducing the benchmark and preserve Hikari's
baseline defaults. Keep the scheduler's 5 s fixed delay and 50-item batch.
SQL logging is quiet by default and remains available with the `dev` profile
or by setting `BENCHMARK_SQL_LOGGING=true` for a controlled test.

This configuration requires access to the local management listener for profiling.
The runners keep tokens out of output, and the operational endpoint is not included
in the public API documentation.
