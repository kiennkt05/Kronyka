"""Independently check calibration CSV exports against the original local evidence."""
import argparse
from collections import Counter
import csv
import gzip
import hashlib
import json
import math
from pathlib import Path
import statistics

from check_c06 import check_probes, fields


def require(condition, message):
    if not condition:
        raise ValueError(message)


def read(path):
    return json.loads(path.read_text(encoding="utf8"))


def rows(path):
    with path.open(encoding="utf8", newline="") as stream:
        return list(csv.DictReader(stream))


def inspect_stream(path):
    statuses, totals, codes = Counter(), Counter(), Counter()
    latencies = []
    with gzip.open(path, "rt") as stream:
        for line in stream:
            item = json.loads(line)
            if item["type"] != "Point":
                continue
            name, data = item["metric"], item["data"]
            tags, value = data["tags"], data["value"]
            if name == "http_reqs":
                statuses[tags["status"]] += value
            elif name == "accepted_latency" and tags["phase"] == "work":
                latencies.append(value)
            elif name == "rejection_codes":
                codes[tags["phase"], tags["endpoint"], tags["status"], tags["code"]] += value
            elif name in ("business_completed", "business_started", "dropped_iterations",
                          "verification_failed", "unexpected_failures", "active_benchmark_clients"):
                totals[name] += value
    return statuses, totals, codes, latencies


def audit(root):
    progress = read(root / "progress.json")
    summary = rows(root / "summary.csv")
    quota_rows = rows(root / "quota-breakdown.csv")
    quotas = {r["point"]: r for r in quota_rows}
    failures = rows(root / "rejection-codes.csv")
    resources = rows(root / "resource-usage.csv")
    require(Counter(r["point"] for r in summary) == Counter(progress.keys()), "summary point mismatch")
    require(len(quotas) == len(quota_rows), "duplicate quota rows")
    for row in summary:
        point = row["point"]
        record = progress[point]
        folder = root / record["path"]
        require(row["state"] == record["state"] in ("success", "failed"), point + " incomplete")
        require(hashlib.sha256((folder / "result.json").read_bytes()).hexdigest() == record["sha256"],
                point + " changed checkpoint")
        before, after = [read(folder / f"actuator-{stage}.json") for stage in ("before", "after")]
        require(set(before) == set(after) == {"9092", "9093"}, point + " missing replica")

        def delta(key, port):
            def count(snapshot):
                return snapshot[port].get(key, {}).get("COUNT", 0)
            return count(after) - count(before)

        def aggregate(key):
            return sum(delta(key, port) for port in before)

        if (folder / "probes.json").exists():
            probes = read(folder / "probes.json")
            require(not check_probes(probes, True), point + " invalid recovery")
            unavailable = sum(x["result"][:2] == [503, 1011] for x in probes)
            require(unavailable == float(row["http_503_1011"]) ==
                    aggregate("kronyka.admission?tag=result:unavailable"), point + " outage mismatch")
            require(aggregate("kronyka.dutch.price.cache?tag=event:fallback_db_load") > 0,
                    point + " missing database fallback")
            print(point, "recovery verified", unavailable, "injected errors")
            continue

        statuses, totals, codes, latencies = inspect_stream(folder / "raw.json.gz")
        seconds = int(row["seconds"])
        requests = sum(statuses.values())
        for key in ("business_started", "business_completed", "verification_failed", "unexpected_failures"):
            require(totals[key] == int(row[key]), point + " " + key)
        require(requests == int(row["api_requests"]), point + " request count")
        require(totals["dropped_iterations"] == int(row["dropped"]), point + " dropped count")
        require(totals["active_benchmark_clients"] == int(row["active_clients"]), point + " client count")
        config = fields(folder / "manifest.txt")
        if config["client_mode"] == "distinct":
            require(int(config["actors"]) == int(config["max_vus"]) >= totals["active_benchmark_clients"] >= 2,
                    point + " account coverage")
        if config["local_ips"] and config["limiter"] == "true":
            ips = config["local_ips"].split(",")
            require(len(set(ips)) == len(ips) == int(row["observed_ips"]) and not int(row["unexpected_ips"]),
                    point + " IP coverage")
        if totals["dropped_iterations"] or int(row["exit"]) or int(row["warmup_exit"]):
            require(row["state"] == "failed", point + " invalid sample marked successful")
        for name, count in (("actual_rps", requests), ("goodput", totals["business_completed"]),
                            ("actual_ops_s", totals["business_started"])):
            require(math.isclose(float(row[name]), count / seconds, abs_tol=1e-6), point + " " + name)
        if latencies:
            quantiles = statistics.quantiles(latencies, n=100, method="inclusive") if len(latencies) > 1 else latencies * 99
            for q in (50, 95, 99):
                require(abs(float(row[f"work_p{q}_ms"]) - quantiles[q-1]) <= .00051, point + f" p{q}")
        expected = Counter()
        for r in failures:
            if r["point"] == point and r["phase"] != "recovery":
                expected[r["phase"], r["endpoint"], r["status"], r["code"]] += int(r["count"])
        require(expected == codes, point + " rejection codes")
        require(statuses["503"] == int(row["http_503"]), point + " 503 count")
        require(statuses["503"] == sum(n for (_, _, status, _), n in codes.items() if status == "503"),
                point + " missing 503 classification")
        for code in ("1009", "1011", "2013"):
            count = sum(n for (_, _, status, c), n in codes.items() if status == "503" and c == code)
            require(count == int(row["http_503_" + code]), point + " 503/" + code)
        limited = 0
        for key in ("auth", "login", "register", "read", "anonymous", "authenticated", "write", "ordinary", "writer"):
            count = aggregate("kronyka.admission.limited?tag=quota:" + key)
            require(count == float(quotas[point][key]), point + " quota " + key)
            limited += count
        require(limited == statuses["429"] == int(row["rate_limited"]), point + " 429 count")
        require(limited == sum(n for (_, _, s, c), n in codes.items() if (s, c) == ("429", "1010")),
                point + " 429 payload mismatch")
        roles = {r["role"] for r in resources if r["point"] == point}
        require({"postgres", "app-a", "app-b", "k6"} <= roles, point + " resource coverage")
        if "admission" in roles:
            require(aggregate("kronyka.admission?tag=result:limited") == limited, point + " admission count")
            require(aggregate("kronyka.admission?tag=result:unavailable") == int(row["http_503_1011"]),
                    point + " unavailable count")
            decisions = [sum(delta("kronyka.admission?tag=result:" + label, port)
                             for label in ("allowed", "limited", "unavailable")) for port in before]
            require(min(decisions) > 0 and sum(decisions) == requests, point + " replica decisions")
        if "cache" in roles:
            require(aggregate("kronyka.dutch.price.cache?tag=event:rejected") == int(row["http_503_2013"]),
                    point + " price rejection count")
        print(point, row["state"], requests, "HTTP", limited, "limited", statuses["503"], "unavailable")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("results", nargs="+", type=Path)
    for directory in parser.parse_args().results:
        audit(directory)
