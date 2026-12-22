"""Audit an extracted C06 comparison. Keep threshold failures visible and separate from execution errors."""
import argparse
from collections import Counter
import csv
import json
import hashlib
from pathlib import Path

from kaggle_v3 import ADMISSION_FAILURES, FLAGS, PRICE_EVENTS, PRICE_GAUGES, REJECTION_REASONS, VERSIONS, workloads, matrix, matrix_v2


def fields(path):
    return dict(line.split("=", 1) for line in path.read_text(encoding="utf8").splitlines() if "=" in line)


def price_snapshot(directory, phase):
    data = json.loads((directory / f"actuator-{phase}.json").read_text())
    if len(data) != 2:
        raise ValueError("Expected both application replicas")
    return data


def price_counts(node):
    return Counter({event: node.get("kronyka.dutch.price.cache?tag=event:" + event, {}).get("COUNT", 0)
                    for event in PRICE_EVENTS})


def cache_delta(directory):
    delta = Counter()
    for node in price_snapshot(directory, "after").values():
        delta.update(price_counts(node))
    for node in price_snapshot(directory, "before").values():
        delta.subtract(price_counts(node))
    return delta


def price_diagnostics(directory):
    """Read per-node samples without interpreting missing legacy gauges as zero."""
    before = price_snapshot(directory, "before")
    nodes = price_snapshot(directory, "after")
    if not any(key in node for data in (before, nodes) for node in data.values() for key in PRICE_GAUGES):
        return {}, []
    errors = []
    peaks = {}
    for node, metrics in nodes.items():
        delta = price_counts(metrics)
        delta.subtract(price_counts(before.get(node, {})))
        if any(n < 0 for n in delta.values()) or sum(delta[key] for key in REJECTION_REASONS) != delta["rejected"]:
            errors.append(f"{node} price counters decreased or rejection reasons do not reconcile")
        for key in PRICE_GAUGES:
            if before.get(node, {}).get(key, {}).get("VALUE") != 0:
                errors.append(f"{node} {key} missing or not idle before load")
            if metrics.get(key, {}).get("VALUE") != 0:
                errors.append(f"{node} {key} missing or not idle after load")
    samples = directory / "gauges.jsonl"
    if samples.is_file():
        for line in samples.read_text().splitlines():
            values = json.loads(line)["metrics"]
            for node in nodes:
                for key in PRICE_GAUGES:
                    value = values.get(node, {}).get(key, {}).get("VALUE")
                    if value is not None:
                        label = f"{node}/{key}"
                        peaks[label] = max(peaks.get(label, value), value)
    return peaks, errors


def verify_cache(directory, state, count):
    delta = cache_delta(directory)
    # A miss may be counted again during the second lookup inside the single-flight loader.
    if state == "hot":
        return delta["hit"] == count and not any(delta[k] for k in delta if k != "hit")
    if state == "same":
        return (1 <= delta["db_load"] <= 2 and delta["hit"] > 0 and delta["miss"] >= 1
                and not delta["rejected"] and not delta["fallback_db_load"])
    return (state in ("cold", "different") and delta["db_load"] == count and delta["miss"] >= count
            and not any(delta[k] for k in ("hit", "fallback_db_load", "rejected")))


def check_probes(records, current):
    errors = []
    for store in ("cache", "admission"):
        phases = ["healthy", "timeout", "resumed", "disconnected", "recovered"]
        if current and store == "cache":
            phases.append("expired")
        for phase in phases:
            unavailable = store == "admission" and phase in ("timeout", "disconnected")
            correct = [503, 1011, None] if unavailable else [200, 1000, 2000]
            count = 8 if current and phase not in ("healthy", "resumed") else 1
            matches = [v["result"] for v in records if v["role"] == store and v["phase"] == phase]
            if matches != [correct] * count:
                errors.append(f"{store} {phase} missing or incorrect")
    return errors


def admission_delta(directory):
    def snapshot(phase):
        data = json.loads((directory / f"actuator-{phase}.json").read_text())
        if len(data) != 2:
            raise ValueError("Expected both admission replicas")
        values = Counter()
        for node in data.values():
            for key in ("allowed", "limited", "unavailable"):
                values[key] += node.get("kronyka.admission?tag=result:" + key, {}).get("COUNT", 0)
            for key in ADMISSION_FAILURES:
                values[key] += node.get("kronyka.admission.failure?tag=reason:" + key, {}).get("COUNT", 0)
            size = node.get("kronyka.admission.pipeline.size", {})
            values["batches"] += size.get("COUNT", 0)
            values["sent"] += size.get("TOTAL", 0)
        return values
    delta = snapshot("after")
    delta.subtract(snapshot("before"))
    return delta


def sample_issues(directory, manifest, metrics, *, separate_recovery=False):
    """Catch interrupted traffic even when k6 only prints a JS error and exits zero."""
    errors = []
    def count(key):
        return metrics.get(key, {}).get("count", 0)

    if count("api_requests") != count("http_reqs") or not count("api_requests"):
        errors.append("HTTP requests missing application checks")
    if count("dropped_iterations"):
        errors.append("dropped iterations")
    if count("verification_failed"):
        errors.append("failed verification")
    if (manifest.get("protocol") == "3" and manifest.get("client_mode") == "distinct"
            and manifest.get("scenario") in ("read-heavy", "mixed", "write-heavy")):
        active = count("active_benchmark_clients")
        expected = int(manifest["actors"])
        if not 2 <= active <= expected or (manifest["load_model"] != "arrival" and active != expected):
            errors.append("unexpected number of distinct benchmark clients")
    if manifest.get("limiter") == "true":
        if manifest.get("client_mode") == "anonymous":
            observed = json.loads((directory / "anonymous.json").read_text())
            if observed != {"observed": int(manifest["vus"]), "unexpected": 0}:
                errors.append("anonymous source IPs do not match the planned clients")
        decisions = admission_delta(directory)
        if decisions["unavailable"]:
            errors.append("admission unavailable during timed workload")
        if decisions["limited"] != count("rate_limited"):
            errors.append("HTTP 429 count disagrees with admission limiter")
    log = directory / "k6.log"
    if not log.exists() or any("level=error" in line and "thresholds" not in line
                              for line in log.read_text(encoding="utf8").splitlines()):
        errors.append("missing k6 log or runtime error")
    if manifest.get("load_model") == "arrival":
        target = int(manifest["arrival_rate"]) * int(manifest["work_seconds"])
        if count("business_started") not in (target, target + 1):
            errors.append("incomplete arrival schedule")
    if manifest.get("scenario") == "login-spike":
        seconds = int(manifest["work_seconds"])
        target = (int(manifest["login_rps"]) + int(manifest["price_rps"])) * seconds
        if not target <= count("business_started") <= target + 2:
            errors.append("incomplete login or auction schedule")
        if not separate_recovery and count("recovery_ok") not in (20, 21):
            errors.append("incomplete recovery")
    if manifest.get("cache") == "true":
        errors.extend(price_diagnostics(directory)[1])
    if manifest.get("scenario") == "dutch-price" and manifest.get("cache") == "true":
        if not verify_cache(directory, manifest["cache_state"], count("api_requests")):
            errors.append("cache counters do not match request stream")
    if manifest.get("scenario") == "vickrey-lifecycle":
        path = directory / "settled.csv"
        if not path.exists():
            errors.append("missing settlement evidence")
        else:
            with path.open() as stream:
                events = list(csv.DictReader(stream))
            if (len(events) != int(manifest["backlog"]) or len({e["id"] for e in events}) != len(events)
                    or any(float(e["lag_ms"]) < 0 for e in events)):
                errors.append("incorrect settlement evidence")
    return errors


def audit(root, *, family=None):
    session = fields(root / "session.txt")
    versions = session["versions"].split()
    quick = session["suite"] == "quick"
    rounds = int(session["rounds"])
    issues = []
    excluded = []
    revision = session.get("protocol", "1")
    if revision not in ("1", "2", "3"):
        raise ValueError("Unsupported protocol")
    current = revision != "1"
    cases = {"1": workloads, "2": matrix_v2, "3": matrix}[revision]
    if family is not None:
        from phase7 import family_matrix, family_versions
        if revision != "3" or quick or versions != family_versions(family):
            raise ValueError("Unexpected Phase 7 session")
        cases = lambda version, quick: family_matrix(family, version)
    if current:
        plan = {v: [name for name, _, _ in cases(v, quick)] for v in versions}
        if json.loads((root / "plan.json").read_text()) != plan:
            issues.append("Plan mismatch")
        if family is None and not quick and not set(FLAGS).issubset(versions):
            issues.append("Missing login controls")
        if rounds != (1 if quick else 3):
            issues.append("Unexpected round count")
    if session.get("script_exit_code") != "0":
        issues.append("Runner did not finish successfully")
    if not quick and (rounds < 3 or (family is None and not set(VERSIONS).issubset(versions))):
        issues.append("Incomplete full comparison")
    expected = {f"r{r}-{v}-{name}": (v, scenario) for v in versions for r in range(1, rounds + 1)
                for name, scenario, _ in cases(v, quick)}
    if int(session["expected_runs"]) != len(expected):
        issues.append("Unexpected run count")
    inputs = json.loads((root / "inputs.json").read_text())
    if not quick or current:
        for name in ("endpoint-latency.csv", "accepted-latency.csv", "rejection-codes.csv", "apps.tsv",
                     "resources.tsv", "run-counters.txt", "c06-kaggle-benchmark.txt"):
            path = root / name
            if not path.is_file() or not path.stat().st_size:
                issues.append(f"Missing or empty {name}")
        for r in range(1, rounds + 1) if "v3-final" in versions else ():
            path = root / f"r{r}-v3-final-redis-recovery.json"
            if not path.is_file():
                issues.append(f"Missing Redis recovery probes in round {r}")
                continue
            issues.extend(f"r{r} {error}" for error in check_probes(json.loads(path.read_text()), current))
    with (root / "runs.tsv").open(encoding="utf8") as stream:
        rows = list(csv.DictReader(stream, delimiter="\t"))
    actual = Counter()
    exits = Counter()
    for row in rows:
        run = row["label"] + "-" + row["workload"]
        actual[run] += 1
        if expected.get(run) != (row["version"], row["scenario"]):
            issues.append(f"{run}: unexpected workload")
            continue
        directory = root / run
        exits[row["exit_code"]] += 1
        if row["exit_code"] not in ("0", "99"):
            issues.append(f"{run}: execution error {row['exit_code']}")
        required = ["manifest.txt", "summary.json", "postgres-before.json", "postgres-after.json",
                    "pg-stat-statements.csv", "redis-before.json", "redis-after.json"]
        if current:
            required.extend(["samples.tsv", "database.json"])
        if not quick or current:
            required.extend(["actuator-before.json", "actuator-after.json"])
        for f in [*(directory / key for key in required), root / "locks" / (run + ".csv")]:
            if not f.is_file() or not f.stat().st_size:
                issues.append(f"{run}: missing or empty {f.name}")
        if (directory / "manifest.txt").exists():
            manifest = fields(directory / "manifest.txt")
            sha = inputs["jars"][row["version"].split("-")[0]]["commit"]
            if row["exit_code"] != "0" or manifest.get("warmup_exit_code", "0") != "0":
                excluded.append(run)
            if current:
                cfg = next(p for name, _, p in cases(row["version"], quick) if name == row["workload"])
                cache, limiter, bulkhead = FLAGS.get(row["version"], (False,) * 3)
                duration = "20s" if quick else "60s"
                expected_fields = dict(protocol=revision, run_id=run, scenario=row["scenario"],
                    client_mode=cfg.get("CLIENT_MODE", "shared"), actors=cfg.get("BENCHMARK_ACTORS", 0),
                    cache_state=cfg.get("CACHE_STATE", "empty"), work_seconds=cfg.get("WORK_SECONDS", 0),
                    duration=duration, vus=cfg.get("VUS", 20), max_vus=cfg.get("MAX_VUS", cfg.get("VUS", 20)),
                    dataset_size=cfg.get("DATASET_SIZE", 1000), fixture_vus=cfg.get("FIXTURE_COUNT", 0),
                    load_model=cfg.get("LOAD_MODEL", "vus"), arrival_rate=cfg.get("ARRIVAL_RATE", 50),
                    cache=str(cache).lower(), limiter=str(limiter).lower(), bulkhead=str(bulkhead).lower(),
                    tooling_sha256=hashlib.sha256((root / "inputs.json").read_bytes()).hexdigest())
                if revision == "3":
                    expected_fields["local_ips"] = cfg.get("K6_LOCAL_IPS", "")
                if cfg.get("WORK_SECONDS"):
                    expected_fields["warmup_seconds"] = 10 if quick else 30
                    if manifest.get("warmup_exit_code") not in ("0", "99"):
                        issues.append(f"{run}: missing warmup")
                if row["scenario"] == "login-spike":
                    expected_fields.update(login_rps=cfg["LOGIN_RATE"], login_vus=cfg["LOGIN_VUS"],
                                           price_rps=10, recovery_seconds=10, drain_seconds=12)
                if row["scenario"] == "vickrey-lifecycle":
                    expected_fields["backlog"] = cfg["BACKLOG"]
                for key, value in expected_fields.items():
                    if manifest.get(key) != str(value):
                        issues.append(f"{run}: incorrect {key}")
            if manifest.get("app_commit") != sha or manifest.get("exit_code") != row["exit_code"]:
                issues.append(f"{run}: commit or exit mismatch")
        if (directory / "summary.json").exists():
            metrics = json.loads((directory / "summary.json").read_text())["metrics"]
            if current and (directory / "manifest.txt").exists():
                try:
                    reasons = sample_issues(directory, manifest, metrics)
                except (ValueError, OSError, KeyError) as error:
                    reasons = [f"invalid sample evidence: {error}"]
                if reasons and run not in excluded:
                    excluded.append(run)
                issues.extend(f"{run}: {reason}" for reason in reasons)
            if not metrics.get("http_reqs", {}).get("count"):
                issues.append(f"{run}: no HTTP samples")
    issues.extend(f"{run}: expected one run, found {actual[run]}" for run in expected if actual[run] != 1)
    if (root / "endpoint-latency.csv").exists():
        with (root / "endpoint-latency.csv").open(encoding="utf8") as stream:
            observed = {row["run"] for row in csv.DictReader(stream)}
        issues.extend(f"{run}: no endpoint latency samples" for run in sorted(set(expected) - observed))
    return dict(suite=session["suite"], expected=len(expected), recorded=len(rows), exits=dict(exits), excluded=excluded, issues=issues)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("results", type=Path)
    result = audit(parser.parse_args().results)
    print(json.dumps(result, indent=2))
    raise SystemExit(int(bool(result["issues"])))
