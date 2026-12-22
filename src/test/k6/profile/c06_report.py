"""C06 comparison. Never mix rejected requests or recovery traffic into work percentiles."""
from collections import Counter, defaultdict
import csv
import json
from pathlib import Path
from statistics import median

from summary import percentile
from check_c06 import admission_delta, cache_delta, price_diagnostics, sample_issues


def rows(path, sep=","):
    with path.open(encoding="utf8", newline="") as stream:
        return list(csv.DictReader(stream, delimiter=sep))


def fields(path):
    return dict(line.split("=", 1) for line in path.read_text().splitlines() if "=" in line)


def spread(values):
    if not values:
        return "n/a"
    return f"{median(values):.3f} [{min(values):.3f}-{max(values):.3f}]"


def window(manifest, scenario):
    if "work_seconds" in manifest:
        return int(manifest["work_seconds"])
    if scenario in ("smoke", "dutch-race", "vickrey-lifecycle"):
        return 0
    return int(manifest["duration"].rstrip("s")) + (16 if manifest["load_model"] == "spike" else 0)


def report(root):
    root = Path(root)
    session = fields(root / "session.txt")
    rounds = int(session["rounds"])
    print("C06", session["suite"], "protocol", session.get("protocol", "1 (legacy workload)"))
    print("Per-run diagnostics include failed runs. Goodput = validated responses / scheduled seconds.")
    print("Work, prerequisite, verify, setup and recovery are separate. No rate for single iterations.")
    accepted = {(r["run"], r["phase"], r["endpoint"]): r for r in rows(root / "accepted-latency.csv")}
    rejected = defaultdict(Counter)
    for r in rows(root / "rejection-codes.csv"):
        rejected[r["run"], r["phase"], r["endpoint"]][r["status"] + "/" + r["code"]] += int(r["count"])
    counters = {}
    for line in (root / "run-counters.txt").read_text().splitlines():
        run, data = line.split(" ", 1)
        counters[run] = json.loads(data)
    groups = defaultdict(list)
    observed = defaultdict(list)
    for row in rows(root / "endpoint-latency.csv"):
        observed[row["run"]].append(row)
    if session.get("protocol") in ("2", "3"):
        plan = json.loads((root / "plan.json").read_text())
    else:
        from kaggle_v3 import workloads
        plan = {v: [w[0] for w in workloads(v, session["suite"] == "quick")] for v in session["versions"].split()}
    pending = {f"r{i}-{version}-{name}" for version, names in plan.items() for name in names
               for i in range(1, rounds + 1)}
    for row in rows(root / "runs.tsv", "\t"):
        name, version = row["workload"], row["version"]
        run = row["label"] + "-" + name
        pending.remove(run)
        folder = root / run
        m = fields(folder / "manifest.txt")
        c = counters[run]
        invalid = []
        if session.get("protocol") in ("2", "3"):
            metrics = json.loads((folder / "summary.json").read_text())["metrics"]
            invalid.extend(sample_issues(folder, m, metrics))
            if metrics["api_requests"]["count"] != c.get("api_requests"):
                raise ValueError(f"{run}: raw data and k6 summary disagree")
        if row["exit_code"] != "0":
            invalid.append("exit=" + row["exit_code"])
        if m.get("warmup_exit_code", "0") != "0":
            invalid.append("warmup=" + m["warmup_exit_code"])
        for key in ("dropped_iterations", "unexpected_failures", "verification_failed", "missing_prerequisites"):
            if c.get(key):
                invalid.append(f"{key}={int(c[key])}")
        if int(c.get("api_requests", 0)) != sum(int(x["samples"]) for x in observed[run]
                                                if x["endpoint"] not in ("all", "settlement_lag")):
            raise ValueError(f"{run}: incomplete API samples")
        seconds = window(m, row["scenario"])
        print("\n", run, "EXCLUDED " + ", ".join(invalid) if invalid else "OK", json.dumps(c, sort_keys=True))
        if session.get("protocol") == "3":
            if m.get("client_mode") == "anonymous" and m.get("limiter") == "true":
                print("  anonymous IPs", json.loads((folder / "anonymous.json").read_text()))
            elif m.get("client_mode") == "distinct" and row["scenario"] in ("read-heavy", "mixed", "write-heavy"):
                print("  active clients / pool", metrics.get("active_benchmark_clients", {}).get("count", 0),
                      "/", m["actors"])
        if m.get("limiter") == "true":
            print("  admission deltas", dict(admission_delta(folder)))
        if m.get("cache") == "true":
            print("  cache event deltas", dict(cache_delta(folder)))
            peaks, _ = price_diagnostics(folder)
            print("  sampled price gauge maxima", peaks or "n/a")
        for sample in observed[run]:
            phase, ep = sample["phase"], sample["endpoint"]
            if ep == "all":
                continue
            if ep == "settlement_lag":
                print("  client-observed settlement p95_ms", sample["p95_ms"])
                continue
            key = run, phase, ep
            a = accepted.get(key)
            n = int(a["samples"]) if a else 0
            codes = rejected[key]
            if n + sum(codes.values()) != int(sample["samples"]):
                raise ValueError(f"{key}: inconsistent response counts")
            duration = seconds if phase == "work" else 10 if phase == "recovery" else 0
            rate = n / duration if duration else None
            latency = [float(a[k]) for k in ("p50_ms", "p95_ms", "p99_ms")] if a else []
            print(" ", phase, ep, f"accepted={n}/{sample['samples']}", "ok/s", round(rate, 3) if duration else "n/a",
                  "accepted p50/p95/p99 ms", latency or "n/a", "other", dict(codes))
            if phase == "work":
                group = groups[name, version, ep]
                if not invalid:
                    group.append((rate, latency))
        if (folder / "settled.csv").exists():
            times = sorted(float(r["lag_ms"]) for r in rows(folder / "settled.csv"))
            print("  database trigger before commit", len(times), "p95_ms", percentile(times, .95) if times else "n/a")
        before, after = [list(map(int, x.split(","))) for x in (row["db_before(deadlocks,commits,rollbacks)"], row["db_after"])]
        waits = [int(x[1]) for x in csv.reader((root / "locks" / (run + ".csv")).read_text().splitlines()) if len(x) == 3]
        print("  deadlocks", after[0]-before[0], "rollbacks", after[2]-before[2], "max lock waiters", max(waits, default=None))
        if (folder / "samples.tsv").exists():
            series = defaultdict(list)
            for point in rows(folder / "samples.tsv", "\t"):
                series[point["role"]].append(point)
            for role, points in series.items():
                cpu = [float(p["cpu_seconds"]) for p in points if p["cpu_seconds"] != "-"]
                delta = cpu[-1] - cpu[0] if len(cpu) > 1 else None
                print(" ", role, "sampled max KiB", max(int(p["rss_kb"]) for p in points),
                      "CPU seconds", round(delta, 3) if delta is not None and delta >= 0 else "n/a")
    print("\nWork only, median [min-max] across complete valid rounds. Quick is diagnostic only.")
    for key, items in sorted(groups.items()):
        print(*key, f"valid={len(items)}/{rounds}", end=" ")
        if len(items) != rounds:
            print("insufficient valid rounds")
            continue
        print("ok/s", spread([r for r, _ in items if r is not None]), "p50/p95/p99 ms",
              *(spread([p[i] for _, p in items]) if all(p for _, p in items) else "n/a" for i in range(3)))
    if pending:
        raise ValueError(f"Missing planned runs: {sorted(pending)}")
