"""Verify Phase 7 split archives and publish per-run evidence without copying raw traffic."""
import argparse
from collections import Counter, defaultdict
import csv
import gzip
import hashlib
import io
import json
from pathlib import Path
import shutil
import tarfile

from check_c06 import audit, cache_delta, fields
from phase7 import BUNDLE, DRIVER, LOGIN_DRIVER, REVISION, family_matrix, family_versions
from summary import percentile


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def read(path):
    return json.loads(path.read_text(encoding="utf8"))


def rows(path, sep=","):
    with path.open(encoding="utf8", newline="") as stream:
        return list(csv.DictReader(stream, delimiter=sep))


def write(path, data):
    with path.open("w", encoding="utf8", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=data[0], lineterminator="\n")
        writer.writeheader()
        writer.writerows(data)


def chunks(source, hashes, raw):
    parts = sorted(name for name in hashes if ("-raw.tar.gz." in name) == raw)
    require(parts, "missing archive")
    prefix = parts[0].rsplit(".", 1)[0]
    for i, part in enumerate(parts):
        require(Path(part).name == part and part == f"{prefix}.{i:03}", part)
        digest = hashlib.sha256()
        with (source / part).open("rb") as stream:
            while payload := stream.read(1024*1024):
                digest.update(payload)
                yield payload
        require(digest.hexdigest() == hashes[part], part)


class Stream(io.RawIOBase):
    def __init__(self, blocks):
        self.blocks = iter(blocks)
        self.pending = memoryview(b"")

    def readable(self):
        return True

    def readinto(self, dest):
        if not self.pending:
            self.pending = memoryview(next(self.blocks, b""))
        n = min(len(dest), len(self.pending))
        dest[:n] = self.pending[:n]
        self.pending = self.pending[n:]
        return n


def accepted_samples(log):
    values = []
    for line in log:
        if b'"accepted_latency"' in line:
            item = json.loads(line)
            if item["type"] == "Point" and item["metric"] == "accepted_latency":
                data = item["data"]
                if data["tags"]["phase"] == "work":
                    values.append(data["value"])
    values.sort()
    return len(values), [percentile(values, q) if values else None for q in (.50, .95, .99)]


def unpack(source, target, hashes, latencies=None):
    names = set()
    for raw in (False, True):
        blocks = chunks(source, hashes, raw)
        with io.BufferedReader(Stream(blocks)) as stream:
            with tarfile.open(fileobj=stream, mode="r|gz") as archive:
                for member in archive:
                    require(member.isfile() and member.name not in names, member.name)
                    names.add(member.name)
                    if raw:
                        require(member.name.count("/") == 1 and member.name.endswith("/raw.json.gz"), member.name)
                        folder = target / member.name.split("/")[0]
                        require(folder.parent == target and folder.is_dir(), member.name)
                        with gzip.GzipFile(fileobj=archive.extractfile(member)) as log:
                            if latencies is None:
                                while log.read(1024*1024):
                                    pass
                            else:
                                latencies[folder.name] = accepted_samples(log)
                    else:
                        archive.extract(member, target, filter="data")
            while stream.read(1024*1024):
                pass
    return {x.split("/")[0] for x in names if x.endswith("/raw.json.gz")}


def metrics(folder):
    samples = defaultdict(list)
    for item in rows(folder / "samples.tsv", "\t"):
        samples[item["role"]].append(item)
    cpu = {}
    for role, data in samples.items():
        if role != "cgroup":
            delta = float(data[-1]["cpu_seconds"]) - float(data[0]["cpu_seconds"])
            cpu[role] = round(delta, 3) if delta >= 0 else None
    total = sum(cpu.values()) if None not in cpu.values() else None
    result = dict(cpu_s=round(total, 3) if total is not None else None,
                  peak_mib=round(max(int(p["rss_kb"]) for p in samples["cgroup"])/1024, 2))
    for role in ("app", "app-a", "app-b", "nginx", "postgres", "cache", "admission", "monitor", "k6"):
        result[role+"_cpu_s"] = cpu.get(role)
        result[role+"_rss_kib"] = max((int(p["rss_kb"]) for p in samples[role]), default=None)
    sql = rows(folder / "pg-stat-statements.csv")
    result["top40_calls"] = sum(int(q["calls"]) for q in sql)
    result["auction_selects_top40"] = sum(int(q["calls"]) for q in sql if
        "select " in q["query"].lower() and "auction" in q["query"].lower())
    result["lock_waiters_max"] = max((int(p.split(",")[1]) for p in
        (folder.parent/"locks"/(folder.name+".csv")).read_text().splitlines()
        if p.count(",")==2), default=None)
    path = folder/"gauges.jsonl"
    # A single Dutch race may finish before the first pool sample.
    gauges = [] if not path.exists() and folder.name.endswith("-dutch-race") else [
        json.loads(line)["metrics"] for line in path.read_text().splitlines()]
    result["pending_max"] = max((node["hikaricp.connections.pending"]["VALUE"] for sample in gauges
        for node in sample.values() if isinstance(node, dict) and "hikaricp.connections.pending" in node), default=None)
    return result


def verify(source, root, output):
    env = read(source/"environment.json")
    family = env["family"]
    require(env["bundle"] == BUNDLE and env["revision"] == REVISION, "wrong build")
    require(env["driver"] == (LOGIN_DRIVER if family == "login" else DRIVER), "driver mismatch")
    require((source/"exit.txt").read_text().strip() == "0", "runner failed")
    hashes = read(source/"hashes.json")
    root.mkdir(parents=True, exist_ok=False)
    latencies = {}
    raw = unpack(source, root, hashes, latencies)
    check = audit(root, family=family)
    seed = read(root/"inputs.json")["files"]["src/test/k6/seed/reset.sql"]
    runs = rows(root/"runs.tsv", "\t")
    versions = family_versions(family)
    planned = [(f"r{n+1}-{v}", name) for n in range(3) for v in versions[n:]+versions[:n]
               for name, _, _ in family_matrix(family, v)]
    require(planned == [(r["label"],r["workload"]) for r in runs], "round order or plan")
    require(raw == {label+"-"+case for label,case in planned}, "raw coverage")
    output.mkdir(parents=True, exist_ok=True)
    probes = []
    for n in range(1, 4):
        events = read(root/f"r{n}-v3-final-redis-recovery.json")
        for role in ("cache", "admission"):
            required = {"healthy": 1, "timeout": 8, "resumed": 1, "disconnected": 8, "recovered": 8}
            if role == "cache":
                required["expired"] = 8
            require(Counter(e["phase"] for e in events if e["role"] == role) == required, role)
        for event in events:
            fail = event["role"] == "admission" and event["phase"] in ("timeout", "disconnected")
            require(event["result"] == ([503, 1011, None] if fail else [200, 1000, 2000]), event)
            probes.append(dict(round=n, **event))
    (output/"probes.json").write_text(json.dumps(probes, indent=2)+"\n")
    (output/"audit.json").write_text(json.dumps(check, indent=2)+"\n")
    for name in ("runs.tsv", "session.txt", "plan.json", "inputs.json", "phase5.env",
                 "accepted-latency.csv", "rejection-codes.csv", "endpoint-latency.csv",
                 "run-counters.txt", "c06-kaggle-benchmark.txt"):
        shutil.copyfile(root/name, output/name)
    for name in ("environment.json","hashes.json"):
        shutil.copyfile(source/name,output/name)
    counters = {s.split(" ",1)[0]: json.loads(s.split(" ",1)[1])
                for s in (root/"run-counters.txt").read_text().splitlines()}
    codes = defaultdict(Counter)
    for c in rows(root/"rejection-codes.csv"):
        codes[c["run"]][c["status"]+"/"+c["code"]] += int(c["count"])
    accepted = defaultdict(list)
    for a in rows(root/"accepted-latency.csv"):
        if a["phase"] == "work":
            accepted[a["run"]].append(a)
    records = []
    for r in runs:
        name = r["label"]+"-"+r["workload"]
        folder = root/name
        m = fields(folder/"manifest.txt")
        require(m["seed_sha256"] == seed and m["cpu_limit"] == "400000 100000"
                and m["memory_limit"] == "32212254720", name+" inputs")
        c = counters[name]
        seconds = int(m["work_seconds"])
        eligible = name not in check["excluded"] and not any(
            issue.startswith(name+":") for issue in check["issues"]) and not any(c.get(k) for k in
            ("dropped_iterations","unexpected_failures","verification_failed","missing_prerequisites"))
        work = accepted[name]
        count = sum(int(a["samples"]) for a in work)
        observed, quantiles = latencies[name]
        require(observed == count, name+" accepted work mismatch")
        rec = dict(run=name, version=r["version"], case=r["workload"], eligible=int(eligible),
                   exit=r["exit_code"], warmup=m.get("warmup_exit_code"), seconds=seconds,
                   goodput=round(c.get("business_completed",0)/seconds,4) if seconds else None,
                   accepted_work=count, accepted_work_s=round(count/seconds,4) if seconds else None)
        rec.update(zip(("accepted_p50_ms", "accepted_p95_ms", "accepted_p99_ms"), quantiles))
        for key in ("api_requests","business_started","business_completed","rate_limited","server_errors",
                    "expected_4xx","unexpected_4xx","controlled_refusal","request_timeouts",
                    "dropped_iterations","verification_failed","missing_prerequisites","unexpected_failures"):
            rec[key] = int(c.get(key,0))
        for code in ("503/1009","503/1011","503/2013","503/2014"):
            rec[code]=codes[name][code]
        cache = cache_delta(folder) if m["cache"]=="true" else {}
        for event in ("hit","miss","db_load","fallback_db_load","rejected"):
            rec["cache_"+event]=cache.get(event)
        rec.update(metrics(folder))
        lag = folder/"settled.csv"
        rec["settlement_p95_ms"] = percentile(sorted(float(p["lag_ms"]) for p in rows(lag)),.95) if lag.exists() and rows(lag) else None
        records.append(rec)
    write(output/"measurements.csv",records)
    print(family, check["recorded"], "runs,", len(check["issues"]), "audit findings")


if __name__ == "__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    for key in ("source","scratch","output"):
        parser.add_argument(key,type=Path)
    args=parser.parse_args()
    verify(args.source,args.scratch,args.output)
