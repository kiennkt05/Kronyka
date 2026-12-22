# Phase 2 delivery plan

The reference is V0 at `12b4314157a22f0b18f1a0931a61eac363e23cce`.
Use one feature branch per owner and review shared files when integrating
the preceding stage. Keep local evidence separate from release measurements.

| Stage | Owner | Gate for the next stage | Evidence |
|---|---|---|---|
| Foundation | P1 | Reproducible baseline and workload, isolated domain, observability and verified database changes | [Handoff](01-foundation/HANDOFF.md), [measurements](01-foundation/RESULTS.md) |
| Reliability | P2 | PostgreSQL races fixed, safe settlement, two-instance startup, committed-change interface | [Handoff](02-reliability/HANDOFF.md), [B06](02-reliability/NOTIFICATION-CONTRACT.md), [measurements](02-reliability/RESULTS.md) |
| Scalability | P3 | Integrated cache and admission, local correctness and resilience gates, operator instructions | [Report](03-scalability/REPORT.md), [results](03-scalability/RESULTS.md), [handoff](03-scalability/HANDOFF.md) |
| Release | Team | Verify release refs, repeat matched fixed-machine experiments, review results and deployment limits, obtain approval and publish from the reviewed merge | [Protocol](BENCHMARK_PROTOCOL.md), [audit](AUDIT.md), [consolidation](FINAL_REPORT.md) |

## Integration sequence

1. Preserve the original seed, workload and raw results. Do not combine historical
   invalid reveals with the corrected Vickrey lifecycle.
2. Integrate the V2 transaction adapter, settlement workers and proxy before
   relying on B06. Keep mutation decisions in PostgreSQL and domain rules pure.
3. Run both cache modes with admission disabled for races. Separately exercise
   quota sharing, password saturation, dependency failure and worker recovery.
4. Compare disabled features, cache only, limiter only, bulkhead only and all
   controls locally. Treat drops and timeouts as failed repetitions. Preserve
   excluded data and report ranges.
5. The team completed the [Kaggle comparison](03-scalability/kaggle-phase7-2026-12-19/RESULTS.md)
   using the [calibrated profile](03-scalability/PHASE5.md). Review the overload
   limits before merging and tagging the tested main commit as `phase2-v3`.
