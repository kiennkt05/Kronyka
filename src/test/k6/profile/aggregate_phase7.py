"""Summarize matched Phase 7 triplets. Keep overload failures visible."""
import argparse
from collections import defaultdict
from pathlib import Path
from statistics import median

from audit_phase7 import read, require, rows, write
from phase7 import family_matrix, family_versions

FUNCTIONAL = {"smoke", "dutch-race", "vickrey-backlog"}
NORMAL = {"price-hot", "price-cold", "read-heavy", "read-clients", "mixed-clients",
          "write-clients", "distributed-15"}
METRICS = ("goodput", "accepted_work_s", "accepted_pct", "accepted_p50_ms",
           "accepted_p95_ms", "accepted_p99_ms", "auth_login_s", "dutch_price_s",
           "dutch_price_p95_ms", "dutch_price_p99_ms", "rate_limited", "server_errors",
           "expected_4xx", "unexpected_4xx", "request_timeouts", "dropped_iterations",
           "503/1009", "503/1011", "503/2013", "503/2014", "cache_hit", "cache_miss",
           "cache_db_load", "auction_selects_top40", "cpu_s", "peak_mib", "pending_max",
           "lock_waiters_max", "settlement_p95_ms")


def summarize(family, case, version, attempts):
    require(sorted(a["run"] for a in attempts) ==
            [f"r{r}-{version}-{case}" for r in range(1, 4)], "incomplete triplet")
    valid = sum(int(a["eligible"]) for a in attempts)
    group = "functional" if case in FUNCTIONAL else "normal" if case in NORMAL else "stress"
    record = dict(family=family, case=case, version=version, category=group,
                  eligible=valid, scope="matched" if valid == 3 else "diagnostic")
    for key in METRICS:
        vals = [float(a[key]) for a in attempts if a.get(key) not in (None, "")]
        for suffix, func in (("min", min), ("median", median), ("max", max)):
            record[key+"_"+suffix] = round(func(vals), 5) if len(vals) == 3 else None
    return record


def aggregate(root):
    records = []
    for family in ("core", "login", "scale"):
        path = root / family
        audit = read(path / "audit.json")
        require(audit["recorded"] == audit["expected"], "incomplete family")
        for issue in audit["issues"]:
            require(issue.split(":", 1)[0] in audit["excluded"], issue)
        env = read(path / "environment.json")
        require(env["family"] == family and env["limits"] ==
                {"cpu.max": "400000 100000", "memory.max": "32212254720"}, "resources")
        for name in ("inputs.json", "phase5.env"):
            require((path/name).read_bytes() == (root/"core"/name).read_bytes(), name)
        groups = defaultdict(list)
        totals = {p["run"]: int(p["samples"]) for p in rows(path/"endpoint-latency.csv")
                  if p["phase"] == "work" and p["endpoint"] == "all"}
        endpoints = {(p["run"], p["endpoint"]): p for p in rows(path/"accepted-latency.csv")
                     if p["phase"] == "work"}
        for a in rows(path/"measurements.csv"):
            run = a["run"]
            if totals.get(run):
                require(int(a["accepted_work"]) <= totals[run], run)
                a["accepted_pct"] = 100 * int(a["accepted_work"]) / totals[run]
            for endpoint in ("auth_login", "dutch_price"):
                p = endpoints.get((run, endpoint))
                if p and int(a["seconds"]):
                    a[endpoint+"_s"] = int(p["samples"]) / int(a["seconds"])
                    for q in ("p95_ms", "p99_ms"):
                        a[endpoint+"_"+q] = p[q]
            groups[a["case"], a["version"]].append(a)
        require(set(groups) == {(case, v) for v in family_versions(family)
                                for case, _, _ in family_matrix(family, v)}, family)
        records.extend(summarize(family, *k, attempts) for k, attempts in sorted(groups.items()))
    write(root/"triplets.csv", records)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    aggregate(parser.parse_args().root)
