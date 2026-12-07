#!/usr/bin/env python3
"""Capture Spring Boot metrics from a local benchmark process through its management listener."""
import argparse
from datetime import datetime, timezone
import json
import sys
import time
from urllib.parse import urlparse
from urllib.request import ProxyHandler, Request, build_opener


METRICS = [
    "process.cpu.usage", "process.uptime", "jvm.memory.used", "jvm.gc.pause",
    "jvm.gc.memory.allocated", "hikaricp.connections.active", "hikaricp.connections.idle",
    "hikaricp.connections.pending", "hikaricp.connections.timeout", "hikaricp.connections.max",
]
HTTP = build_opener(ProxyHandler({}))


def loopback(value):
    parsed = urlparse(value)
    if parsed.scheme != "http" or parsed.hostname not in ("localhost", "127.0.0.1") or not parsed.port:
        raise argparse.ArgumentTypeError("provide a local HTTP URL with an explicit port")
    return value.rstrip("/")


def get_json(url, token=None, payload=None):
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    if payload:
        headers["Content-Type"] = "application/json"
    request = Request(url, data=payload, headers=headers)
    with HTTP.open(request, timeout=8) as response:
        return json.load(response)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("api", type=loopback)
    parser.add_argument("management", type=loopback)
    parser.add_argument("--samples", type=int, default=60)
    parser.add_argument("--period", type=float, default=1.0)
    args = parser.parse_args()
    if args.samples < 1 or args.period < 0.1:
        parser.error("samples must be positive and period must be at least 0.1 seconds")
    login = get_json(
        f"{args.api}/api/auth/login",
        payload=json.dumps({"username": "bench_seller", "password": "KronykaLocalBenchmark42"}).encode(),
    )
    token = login["result"]["access_token"]
    root = f"{args.management}/actuator/metrics"
    available = set(get_json(root, token)["names"])
    absent = sorted(set(METRICS) - available)
    if absent:
        print(f"Unavailable metrics: {', '.join(absent)}", file=sys.stderr)
    for sample in range(args.samples):
        timestamp = datetime.now(timezone.utc).isoformat()
        values = {name: get_json(f"{root}/{name}", token)["measurements"] for name in METRICS if name in available}
        print(json.dumps({"time": timestamp, "metrics": values}), flush=True)
        if sample + 1 < args.samples:
            time.sleep(args.period)


if __name__ == "__main__":
    main()
