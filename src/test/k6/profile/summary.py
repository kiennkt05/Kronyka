#!/usr/bin/env python3
"""Summarize k6 point data, keeping preparation and verification separate from workload requests."""
import argparse
from collections import Counter, defaultdict
import csv
import gzip
import json
from pathlib import Path
import sys


def percentile(sorted_points, fraction):
    rank = (len(sorted_points) - 1) * fraction
    lower = int(rank)
    upper = min(lower + 1, len(sorted_points) - 1)
    return round(sorted_points[lower] + (sorted_points[upper] - sorted_points[lower]) * (rank - lower), 3)


def summarize(run, accepted_writer=None, rejection_writer=None):
    manifest = dict(line.split("=", 1) for line in (run / "manifest.txt").read_text().splitlines() if "=" in line)
    endpoints = defaultdict(list)
    accepted = defaultdict(list)
    rejected = Counter()
    counters = defaultdict(float)
    events = {
        "api_requests", "expected_4xx", "unexpected_4xx", "rate_limited", "server_errors",
        "request_timeouts", "unexpected_failures", "business_started", "business_completed",
        "missing_prerequisites", "dropped_iterations", "verification_failed", "controlled_refusal",
    }
    with gzip.open(run / "raw.json.gz", "rt") as samples:
        for line in samples:
            point = json.loads(line)
            if point["type"] != "Point":
                continue
            metric, data = point["metric"], point["data"]
            if metric == "endpoint_latency":
                tags = data["tags"]
                endpoints[(tags["phase"], tags["endpoint"])].append(data["value"])
                if tags["phase"] == "work":
                    endpoints[("work", "all")].append(data["value"])
            elif metric == "settlement_lag":
                endpoints[("verify", "settlement_lag")].append(data["value"])
            elif metric == "accepted_latency" and accepted_writer:
                tags = data["tags"]
                accepted[(tags["phase"], tags["endpoint"])].append(data["value"])
            elif metric == "rejection_codes" and rejection_writer:
                tags = data["tags"]
                rejected[(tags["phase"], tags["endpoint"], tags["status"], tags["code"])] += int(data["value"])
            elif metric in events:
                counters[metric] += data["value"]

    for (phase, endpoint), points in sorted(accepted.items()):
        points.sort()
        accepted_writer.writerow([run.name, phase, endpoint, len(points),
                                  *(percentile(points, p) for p in (.5, .95, .99))])
    for key, count in sorted(rejected.items()):
        rejection_writer.writerow([run.name, *key, count])

    for (phase, endpoint), points in sorted(endpoints.items()):
        points.sort()
        yield {
            "run": manifest.get("run_id", run.name), "exit_code": manifest.get("exit_code", ""),
            "phase": phase, "endpoint": endpoint, "samples": len(points),
            "p50_ms": percentile(points, 0.50), "p95_ms": percentile(points, 0.95),
            "p99_ms": percentile(points, 0.99),
        }
    sys.stderr.write(f"{run.name} {json.dumps(dict(sorted(counters.items())))}\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runs", nargs="+", type=Path)
    parser.add_argument("--c06", type=Path, help="Also write accepted latencies and response codes")
    args = parser.parse_args()
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(newline="")
    writer = csv.DictWriter(
        sys.stdout, ("run", "exit_code", "phase", "endpoint", "samples", "p50_ms", "p95_ms", "p99_ms")
    )
    writer.writeheader()
    if args.c06:
        with (args.c06 / "accepted-latency.csv").open("w", newline="") as accepted, \
                (args.c06 / "rejection-codes.csv").open("w", newline="") as rejected:
            a, r = csv.writer(accepted), csv.writer(rejected)
            a.writerow(["run", "phase", "endpoint", "samples", "p50_ms", "p95_ms", "p99_ms"])
            r.writerow(["run", "phase", "endpoint", "status", "code", "count"])
            for run in args.runs:
                writer.writerows(summarize(run, a, r))
    else:
        for run in args.runs:
            writer.writerows(summarize(run))


if __name__ == "__main__":
    main()
