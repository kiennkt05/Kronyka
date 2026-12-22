"""Matched local V3 probes. Results are development evidence, not release benchmarks."""
import argparse
import json
import subprocess
import time
from collections import Counter
from concurrent.futures import ThreadPoolExecutor

from lab import APPS, Lab, MODES, require, write_json
from report import AUTH, valid_trial

METRICS = [
    "hikaricp.connections.active", "hikaricp.connections.pending", "hikaricp.connections.timeout",
    "process.cpu.usage", "jvm.memory.used", "kronyka.auth.bcrypt.active", "kronyka.auth.bcrypt.waiting",
    "kronyka.auth.bcrypt.wait", "kronyka.auth.bcrypt.execution", "kronyka.auth.bcrypt.rejected",
    "kronyka.settlement.backlog", "kronyka.settlement.lag", "kronyka.auction.change.publish.failures",
] + [AUTH + outcome for outcome in ("allowed", "limited", "unavailable")] + [
     "kronyka.dutch.price.cache?tag=event:" + event for event in
     ("hit", "miss", "db_load", "fallback_db_load", "read_error", "rejected", "coalesced")]


def sample(lab, node):
    command = ['header = "Authorization: Bearer ' + lab.token + '"', 'write-out = "\\n"', 'max-time = 4']
    command.extend('url = "http://127.0.0.1:9091/actuator/metrics/' + key + '"' for key in METRICS)
    raw = lab.dc("exec", "-T", node, "curl", "-sS", "-K", "-", stdin="\n".join(command) + "\n")
    values = {}
    for key, line in zip(METRICS, raw.splitlines()):
        if not line:
            continue
        data = json.loads(line)
        if "measurements" in data:
            values[key] = {m["statistic"]: m["value"] for m in data["measurements"]}
    require("hikaricp.connections.active" in values, "Actuator collection unavailable")
    return values


def queries(lab):
    sql = """SELECT coalesce(sum(calls),0)::bigint FROM pg_stat_statements
        WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database())
        AND query ILIKE 'select%' AND query ILIKE '%from auction %'
        AND query NOT ILIKE '%pg_stat_statements%';"""
    return int(lab.sql(sql))


def resources(lab, node):
    data = lab.dc("exec", "-T", node, "sh", "-c",
                  "cat /sys/fs/cgroup/memory.current; head -1 /sys/fs/cgroup/cpu.stat")
    ram, _, cpu = data.split()
    return int(cpu), int(ram)


def diagnostics(log):
    counts = Counter()
    for line in log.read_text(encoding="utf8", errors="replace").splitlines():
        if line.startswith("V3_UNEXPECTED "):
            tags = json.loads(line.removeprefix("V3_UNEXPECTED "))
            counts[tuple(sorted(tags.items()))] += 1
    return [dict(tags, count=n) for tags, n in counts.items()]


def phase(lab, label, seconds, warm, rate, *, stopped_service=None):
    lab.env.update(V3_CASE=label, V3_WARMUP=str(warm), V3_DURATION=str(seconds))
    peers = [lab.dc("exec", "-T", app, "hostname", "-i").split()[0] for app in APPS]
    cmd = lab.compose + ["run", "--rm", "--no-deps", "-e", "NODE_A=" + peers[0],
                         "-e", "NODE_B=" + peers[1], "-e", f"LOGIN_RATE={rate}",
                         "k6", "run", "--quiet", "--log-format", "raw", "/scripts/spike.js"]
    # An intentional outage has no cgroup to sample. Performance runs sample every service.
    services = [name for name in (*APPS, "nginx", "postgres", "redis", "admission-redis")
                if name != stopped_service]
    snapshots = []
    before = queries(lab)
    initial = [sample(lab, node) for node in APPS]
    start = time.monotonic()
    with ThreadPoolExecutor(2) as pool, (lab.folder / (label + ".log")).open("w") as log:
        first = list(pool.map(lambda n: resources(lab, n), services))
        with subprocess.Popen(cmd, env=lab.env, stdout=log, stderr=subprocess.STDOUT) as process:
            while process.poll() is None:
                try:
                    process.wait(timeout=7)
                except subprocess.TimeoutExpired:
                    samples = list(pool.map(lambda n: sample(lab, n), APPS))
                    waiting = int(lab.sql("SELECT count(*) FROM pg_locks WHERE NOT granted;"))
                    snapshots.append({"at": round(time.monotonic() - start, 2), "apps": samples, "locks": waiting})
                    if time.monotonic() - start > seconds + warm + 80:
                        process.terminate()
                        raise TimeoutError(label)
        last = list(pool.map(lambda n: resources(lab, n), services))
    elapsed = time.monotonic() - start
    result = json.loads((lab.folder / (label + ".json")).read_text())
    result["diagnostics"] = diagnostics(lab.folder / (label + ".log"))
    result.update(label=label, exit=process.returncode, auctionSelects=queries(lab)-before,
                  resources={node: {"cores": round((b[0]-a[0])/1e6/elapsed, 4), "endBytes": b[1]}
                             for node, a, b in zip(services, first, last)})
    write_json(lab.folder / (label + "-samples.json"), snapshots)
    result["observations"] = {}
    for key in METRICS:
        series = [s["apps"][i].get(key, {}) for s in snapshots for i in range(2)]
        for stat in ("VALUE", "MAX"):
            vals = [m[stat] for m in series if stat in m]
            if vals:
                result["observations"][key + "." + stat] = max(vals)
    result["observations"]["waitingLocks"] = max((s["locks"] for s in snapshots), default=None)
    result["counters"] = []
    for node, start_values in zip(APPS, initial):
        end = sample(lab, node)
        result["counters"].append({key: {s: value - start_values.get(key, {}).get(s, 0)
                                         for s, value in values.items() if s in ("COUNT", "TOTAL_TIME")}
                                   for key, values in end.items() if "COUNT" in values})
    print(label, process.returncode, result["goodput"], result["limited"], result["busy"],
          result["dropped_iterations"], result["unexpected"], flush=True)
    return result


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("tag")
    parser.add_argument("--full", action="store_true")
    parser.add_argument("--modes", nargs="+", choices=MODES, default=list(MODES))
    parser.add_argument("--rate", type=int, default=15)
    parser.add_argument("--saturate", action="store_true",
                        help="Also verify the bulkhead alone at 60 logins/s on the same image")
    opts = parser.parse_args()
    if not 1 <= opts.rate <= 100:
        parser.error("Choose an arrival rate between 1 and 100")
    with Lab(opts.tag) as lab:
        runs = []
        for mode in opts.modes:
            lab.switch(mode)
            valid = 0
            for i in range(1, 6 if opts.full else 2):
                r = phase(lab, f"{mode}-{i}", 60 if opts.full else 5, 30 if opts.full else 3, opts.rate)
                r["valid"] = r["rate"] == opts.rate and valid_trial(r, mode)
                runs.append(r)
                write_json(lab.folder / "measurements.json", dict(lab.report, runs=runs))
                if r["valid"]:
                    valid += 1
                if valid == (3 if opts.full else 1):
                    break
            if mode == "bulkhead" and opts.saturate:
                probe = phase(lab, "saturation", 60, 30, 60)
                write_json(lab.folder / "saturation-result.json", dict(lab.report, run=probe))
                require(valid_trial(probe, mode) and probe["rate"] == 60 and probe["busy"] > 0,
                        "Expected bounded saturation and recovery")
        for mode in opts.modes:
            accepted = [r for r in runs if r["label"].startswith(mode+"-") and r["valid"]]
            require(len(accepted) >= (3 if opts.full else 1), "Invalid runs for " + mode)


if __name__ == "__main__":
    main()
