"""Reconcile a calibration point against its raw k6 stream and both application replicas."""
import csv
import gzip
import io
import json
import os
import shutil
from collections import Counter, defaultdict
from pathlib import Path

from check_c06 import admission_delta, cache_delta, fields, price_diagnostics, sample_issues
from kaggle_v3 import ADMISSION_FAILURES
from summary import percentile

QUOTAS = ("auth", "login", "register", "read", "anonymous", "authenticated", "write", "ordinary", "writer")
QUOTA = "kronyka.admission.limited?tag=quota:"
TIMERS = {
    "decision": "kronyka.admission.duration",
    "pipeline": "kronyka.admission.redis.duration",
    "queue": "kronyka.admission.queue.wait",
    **{stage + "_wait": "kronyka.dutch.price.wait?tag=stage:" + stage for stage in ("db", "flight", "batch")},
}
HEAP = "jvm.memory.used?tag=area:heap"
POOL = "hikaricp.connections.active"
GC = "jvm.gc.pause"
TRANSPORT = ("socket_timeout", "connect", "borrow", "pipeline")
EXTRA_METRICS = [HEAP, POOL, GC, *("kronyka.admission.pipeline.failure?tag=reason:" + k for k in TRANSPORT), *TIMERS.values(), "kronyka.dutch.price.batch.size",
                 *(QUOTA + q for q in QUOTAS)]


def atomic(path, content):
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(content, encoding="utf8")
    tmp.replace(path)


def guard(folder, elapsed):
    if elapsed > int(os.environ.get("WORK_SECONDS", "60")) + 60:
        return "measurement exceeded its deadline"
    if shutil.disk_usage(folder).free < 512 * 1024**2:
        return "less than 512 MiB free"
    group = Path("/sys/fs/cgroup")
    limit = group / "memory.max"
    if limit.exists() and limit.read_text().strip().isdigit():
        # Reclaimable page cache is not live application memory.
        stats = dict(line.split() for line in (group / "memory.stat").read_text().splitlines())
        if int(stats["anon"]) >= .90 * int(limit.read_text()):
            return "anonymous memory reached 90% of the cgroup limit"
    available = dict(line.split(": ", 1) for line in Path("/proc/meminfo").read_text().splitlines() if ": " in line)
    if int(available["MemAvailable"].split()[0]) < 384 * 1024:
        return "less than 384 MiB host memory available"


def store_counters(info):
    result = {}
    for line in info.splitlines():
        command, _, values = line.partition(":")
        if command in ("cmdstat_eval", "cmdstat_get", "cmdstat_set"):
            stats = dict(pair.split("=") for pair in values.split(","))
            for key in ("calls", "usec"):
                result[command[8:] + "_" + key] = int(stats[key])
    return result


def ratio(x, y):
    return round(x / y, 6) if y else None


def traffic(folder, seconds, filename="raw.json.gz"):
    counts, failures = Counter(), Counter()
    latency = defaultdict(list)
    with gzip.open(folder / filename, "rt") as stream:
        for line in stream:
            if '"Point"' not in line:
                continue
            event = json.loads(line)
            if event["type"] != "Point":
                continue
            metric, data = event["metric"], event["data"]
            tags, value = data.get("tags", {}), data["value"]
            phase = tags.get("phase", "work")
            if metric == "rejection_codes":
                failures[phase, tags["endpoint"], tags["status"], tags["code"]] += int(value)
            if phase == "recovery":
                if metric == "api_requests":
                    counts["recovery_requests"] += int(value)
                continue
            if metric == "accepted_latency" and phase == "work":
                latency["work"].append(value)
                latency[tags["endpoint"]].append(value)
            elif metric in ("business_started", "business_completed", "unexpected_failures", "api_requests",
                            "verification_failed", "missing_prerequisites", "rate_limited", "request_timeouts"):
                counts[metric] += int(value)
            elif metric == "endpoint_latency":
                counts["requests_" + tags["endpoint"]] += 1
    row = {key: counts[key] for key in ("business_started", "business_completed", "api_requests",
           "unexpected_failures", "verification_failed", "missing_prerequisites", "request_timeouts",
           "recovery_requests", "rate_limited")}
    row.update(actual_rps=ratio(counts["api_requests"], seconds),
               actual_ops_s=ratio(counts["business_started"], seconds),
               goodput=ratio(counts["business_completed"], seconds))
    for group in ("work", "auth_login", "dutch_price"):
        points = sorted(latency[group])
        row[group + "_ok_s"] = ratio(len(points), seconds)
        for q in (50, 95, 99):
            row[f"{group}_p{q}_ms"] = percentile(points, q / 100) if points else None
    for code in ("1009", "1011", "2013"):
        row["http_503_" + code] = sum(n for (p, _, s, c), n in failures.items()
                                      if p != "recovery" and s == "503" and c == code)
    row["http_503"] = sum(n for (p, _, s, _), n in failures.items() if p != "recovery" and s == "503")
    return row, counts, [dict(phase=p, endpoint=e, status=s, code=c, count=n)
                         for (p, e, s, c), n in sorted(failures.items())]


def resources(folder, seconds):
    before, after = (json.loads((folder / f"actuator-{phase}.json").read_text()) for phase in ("before", "after"))
    redis = [json.loads((folder / f"redis-{phase}.json").read_text()) for phase in ("before", "after")]
    samples = [json.loads(line)["metrics"] for line in (folder / "gauges.jsonl").read_text().splitlines()]
    processes = defaultdict(list)
    with (folder / "samples.tsv").open() as stream:
        for point in csv.DictReader(stream, delimiter="\t"):
            processes[point["role"]].append(point)
    rows = []
    for role, points in processes.items():
        row = dict(role=role, rss_kib=max(int(x["rss_kb"]) for x in points))
        if role != "cgroup":
            row["cpu_seconds"] = round(float(points[-1]["cpu_seconds"]) - float(points[0]["cpu_seconds"]), 4)
        if role in redis[0]:
            for cmd in ("eval", "get", "set"):
                calls, usec = (redis[1][role].get(cmd + "_" + k, 0) - redis[0][role].get(cmd + "_" + k, 0)
                               for k in ("calls", "usec"))
                row.update({cmd + "_calls": calls, cmd + "_us": usec, cmd + "_avg_us": ratio(usec, calls)})
            row["redis_used_bytes"] = redis[1][role]["used_memory"]
        if role == "postgres":
            row["queries_s"] = ratio(int((folder / "queries.txt").read_text()), seconds)
            locks = folder.parent / "locks" / (folder.name + ".csv")
            row["lock_waiters_max"] = max((int(r[1]) for r in csv.reader(locks.read_text().splitlines())
                                           if len(r) == 3), default=None)
        if role in ("app-a", "app-b"):
            port = "9092" if role == "app-a" else "9093"
            def delta(key, field="COUNT"):
                return after[port].get(key, {}).get(field, 0) - before[port].get(key, {}).get(field, 0)
            def peak(key):
                return max((s[port][key]["VALUE"] for s in [before, *samples, after] if key in s.get(port, {})),
                           default=None)
            row.update(heap_max_bytes=peak(HEAP), gc_count=delta(GC), gc_seconds=delta(GC, "TOTAL_TIME"),
                       pool_active_max=peak(POOL), pool_pending_max=peak("hikaricp.connections.pending"),
                       pool_max=peak("hikaricp.connections.max"), pool_timeouts=delta("hikaricp.connections.timeout"),
                       queue_max=peak("kronyka.admission.queue.depth"))
            for name, key in TIMERS.items():
                row[name + "_avg_ms"] = ratio(1000 * delta(key, "TOTAL_TIME"), delta(key))
            for name, key in (("pipeline", "kronyka.admission.pipeline.size"),
                              ("price_batch", "kronyka.dutch.price.batch.size")):
                row[name + "_avg_size"] = ratio(delta(key, "TOTAL"), delta(key))
            for key in TRANSPORT:
                row["pipeline_failure_" + key] = delta("kronyka.admission.pipeline.failure?tag=reason:" + key)
            for key in ADMISSION_FAILURES:
                row["failure_" + key] = delta("kronyka.admission.failure?tag=reason:" + key)
        rows.append(row)
    return rows


def quota_counts(folder):
    counts = Counter()
    for phase, sign in (("before", -1), ("after", 1)):
        for node in json.loads((folder / f"actuator-{phase}.json").read_text()).values():
            for key in QUOTAS:
                counts[key] += sign * node.get(QUOTA + key, {}).get("COUNT", 0)
    return dict(counts)


def offered_http(scenario, rate, seconds):
    # A successful cancel or purchase needs a prerequisite POST and a verification GET.
    # Every block of five writes therefore issues nine HTTP requests.
    n = rate * seconds
    writes = n if scenario == "write-heavy" else 0
    if scenario == "mixed":
        writes = 3 * (n // 10) + max(0, n % 10 - 7)
    return ratio(n + 4 * (writes // 5) + 2 * int(writes % 5 >= 2), seconds)


def analyze(folder, config, exit_code):
    manifest = fields(folder / "manifest.txt")
    metrics = json.loads((folder / "summary.json").read_text())["metrics"]
    seconds = int(manifest["work_seconds"])
    errors = sample_issues(folder, manifest, metrics, separate_recovery=True)
    row, counts, failures = traffic(folder, seconds)
    quotas = quota_counts(folder)
    admission = admission_delta(folder)
    cache = cache_delta(folder)
    peaks, _ = price_diagnostics(folder)
    login = manifest["scenario"] == "login-spike"
    rate = int(manifest["arrival_rate"])
    row.update(offered_ops_s=rate, offered_http_rps=offered_http(manifest["scenario"], rate, seconds), seconds=seconds, exit=exit_code,
               warmup_exit=int(manifest["warmup_exit_code"]), dropped=int(metrics.get("dropped_iterations", {}).get("count", 0)),
               active_clients=int(metrics.get("active_benchmark_clients", {}).get("count", 0)),
               vus_max=metrics["vus_max"]["max"], vus_busy_sampled_max=metrics["vus"]["max"], cache_hit_rate=ratio(cache["hit"], cache["hit"] + cache["miss"]),
               cache_miss_rate=ratio(cache["miss"], cache["hit"] + cache["miss"]),
               admission_allowed=admission["allowed"], admission_unavailable=admission["unavailable"],
               recovery_ok=int(metrics.get("recovery_ok", {}).get("count", 0)))
    if row["api_requests"] != metrics["http_reqs"]["count"]:
        errors.append("incomplete raw stream")
    row.update({"price_" + key: value for key, value in cache.items()})
    row.update(peaks)
    row.update({"admission_" + key: admission[key] for key in ADMISSION_FAILURES})
    if (folder / "anonymous.json").exists():
        ips = json.loads((folder / "anonymous.json").read_text())
        row.update(observed_ips=ips["observed"], unexpected_ips=ips["unexpected"])
    if sum(x["count"] for x in failures if x["status"] == "429" and x["code"] == "1010") != row["rate_limited"]:
        errors.append("unexpected HTTP 429 payload")
    if manifest["limiter"] == "true":
        nodes = json.loads((folder / "actuator-after.json").read_text())
        if admission["allowed"] + admission["limited"] + admission["unavailable"] != row["api_requests"]:
            errors.append("admission decisions disagree with HTTP attempts")
        if not all(TIMERS["decision"] in node for node in nodes.values()):
            errors.append("missing admission instrumentation")
        if sum(admission[k] for k in ADMISSION_FAILURES) != admission["unavailable"]:
            errors.append("inconsistent admission failure reasons")
    if login:
        for ep, expected in (("dutch_price", 10), ("auth_login", rate - 10)):
            if counts["requests_" + ep] not in (seconds * expected, seconds * expected + 1):
                errors.append("incomplete " + ep + " stream")
        if manifest["limiter"] == "true":
            ips = json.loads((folder / "anonymous.json").read_text())
            if ips != {"observed": len(config["K6_LOCAL_IPS"].split(",")), "unexpected": 0}:
                errors.append("login IP coverage")
        recovery = json.loads((folder / "recovery.json").read_text())["metrics"]
        extra, _, rejected = traffic(folder, 10, "recovery.json.gz")
        row.update(recovery_ok=recovery["recovery_ok"]["count"], recovery_requests=extra["recovery_requests"],
                   recovery_dropped=recovery.get("dropped_iterations", {}).get("count", 0))
        failures.extend(rejected)
        if row["recovery_ok"] not in (20, 21) or row["recovery_ok"] != row["recovery_requests"] or row["recovery_dropped"]:
            errors.append("login recovery failed")
            row["recovery_failed"] = True
    if sum(quotas.values()) != metrics.get("rate_limited", {}).get("count", 0) or min(quotas.values()) < 0:
        errors.append("quota mismatch")
    for code, expected in (("1011", admission["unavailable"]), ("2013", cache["rejected"])):
        if sum(x["count"] for x in failures if x["phase"] != "recovery" and x["status"] == "503" and x["code"] == code) != expected:
            errors.append("503 mismatch " + code)
    if exit_code or row["warmup_exit"]:
        errors.append("k6 threshold failure")
    row["issues"] = " | ".join(errors)
    samples = resources(folder, seconds)
    roles = {sample["role"] for sample in samples}
    if not {"app-a", "app-b", "k6", "postgres"}.issubset(roles):
        row["issues"] += " missing process samples"
    return dict(summary=row, quotas=quotas, resources=samples, failures=failures)


def publish(root, progress):
    tables = defaultdict(list)
    lines = ["# Calibration", "", "Goodput counts completed operations per scheduled work second. "
             "Latency covers successful work responses. Failed samples are diagnostic only.", "",
             "| Point | State | Ops/s | P95 ms | 429 | 503 | Issues |", "|---|---|---:|---:|---:|---:|---|"]
    for key, item in progress.items():
        path = root / item["path"] / "result.json"
        data = json.loads(path.read_text()) if path.exists() else {}
        row = data.get("summary", {})
        base = dict(point=key, state=item["state"])
        tables["summary"].append(dict(base, **row, error=item.get("error", "")))
        if "quotas" in data:
            tables["quota-breakdown"].append(dict(base, **data["quotas"]))
        for source, table in (("resources", "resource-usage"), ("failures", "rejection-codes")):
            tables[table].extend(dict(base, **entry) for entry in data.get(source, []))
        text = row.get("issues", item.get("error", "")).replace("|", "/")
        lines.append(f"| {key} | {item['state']} | {row.get('goodput','')} | {row.get('work_p95_ms','')} "
                     f"| {row.get('rate_limited','')} | {row.get('http_503','')} | {text} |")
    for name in ("summary", "quota-breakdown", "resource-usage", "rejection-codes"):
        stream = io.StringIO()
        rows = tables[name]
        writer = csv.DictWriter(stream, list(dict.fromkeys(k for r in rows for k in r)) or ["point", "state"])
        writer.writeheader()
        writer.writerows(rows)
        atomic(root / (name + ".csv"), stream.getvalue())
    atomic(root / "report.md", "\n".join(lines) + "\n")
