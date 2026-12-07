#!/usr/bin/env python3
"""Summarize k6 point data, keeping preparation and verification separate from workload requests."""
import argparse
from collections import defaultdict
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


def summarize(run):
    manifest = dict(line.split("=", 1) for line in (run / "manifest.txt").read_text().splitlines() if "=" in line)
    endpoints = defaultdict(list)
    counters = defaultdict(float)
    events = {
        "api_requests", "expected_4xx", "unexpected_4xx", "rate_limited", "server_errors",
        "request_timeouts", "unexpected_failures", "business_started", "business_completed",
        "missing_prerequisites", "dropped_iterations",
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
            elif metric in events:
                counters[metric] += data["value"]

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
    args = parser.parse_args()
    writer = csv.DictWriter(
        sys.stdout, ("run", "exit_code", "phase", "endpoint", "samples", "p50_ms", "p95_ms", "p99_ms")
    )
    writer.writeheader()
    for run in args.runs:
        writer.writerows(summarize(run))


if __name__ == "__main__":
    main()
