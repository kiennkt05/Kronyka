# Phase 1 implementation report

Phase 1 establishes the single-instance reference implementation for the next
two coursework stages. The exact V0 code was built and tested from its own checkout.
The corrected k6 harness is reusable across versions, exercises valid lifecycle
phases, and records business outcomes separately from transport success.

The domain no longer has a dependency on Spring HTTP error codes. Its authentication
failures carry typed domain meaning and controller advice translates them to the
existing status, code, and envelope. A compiled-bytecode dependency test guards
the boundary. Existing auth tests cover registration and login and an added
test covers an authenticated profile whose user record is absent.

The new PostgreSQL pagination index uses the existing timestamp and ID sort.
The settlement index and top-two query were evaluated and deferred. Query plans
and performance trade-offs are in [Results](RESULTS.md), and the reasoning is
in the [database ADR](../adr/ADR-002-database-optimization.md).

The benchmark profile isolates Actuator on a loopback listener, disables
automatic DDL, and exposes reproducible Hikari and scheduler settings. The
profile and migration workflow retain the existing Exposed SQL DSL, H2 regression
suite, Compose service, and AOT container design. GitHub Actions tests and builds
with Temurin 25.

The database and app startup steps, release status, remaining transaction races,
and rollback procedure are in the [handoff](HANDOFF.md). Both the Cloud and Kaggle
comparisons are documented in [Results](RESULTS.md). The Kaggle archive confirms
a shared allocation of 4 vCPUs and 30 GiB. At about 50 checked operations per
second, median run-level read-heavy P95 went from 181.40 ms to 169.34 ms, and
auction-list P99 went from 276.11 ms to 191.25 ms. The [shared protocol](../BENCHMARK_PROTOCOL.md)
covers reproduction.
