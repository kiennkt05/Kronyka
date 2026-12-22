"""V3 capacity sweeps. Run inside the local Linux benchmark sandbox or private CPU notebook."""
import argparse
from contextlib import ExitStack
import hashlib
import json
import os
from pathlib import Path
import signal
import subprocess as sp
import tempfile
import time
import zipfile

import kaggle_v3 as k
from calibration_report import analyze, atomic, guard, publish
from check_c06 import admission_delta, cache_delta, check_probes, fields

MODES = {
    "calibration-direct": (False, False, True),
    "calibration-cache": (True, False, True),
    "calibration-final": (True, True, True),
    "calibration-auth-unprotected": (True, False, False),
    "calibration-auth-limiter": (True, True, False),
}
READ = [50, 100, 150, 200, 250, 300, 400, 500]
RATES = {"read-heavy": READ, "write-heavy": [10, 20, 30, 40, 50, 75, 100], "mixed": READ,
         "authentication": [5, 10, 15, 20, 30, 40], "dutch-price": [10]}
PRICE = ["cold", "hot", "same", "different"]


def streams(mode, groups, quick):
    for group in groups:
        if mode.startswith("calibration-auth-") and group != "authentication":
            continue
        if group == "dutch-price":
            for kind in PRICE:
                yield group, kind, [10] if kind in ("cold", "hot") else ([50] if quick else READ)
        else:
            yield group, "load", RATES[group][:1] if quick else RATES[group]


def settings(group, kind, rate, seconds):
    def ips(n):
        return ",".join(f"127.0.0.{i + 2}" for i in range(n))

    config = dict(LOAD_MODEL="arrival", ARRIVAL_RATE=rate, WORK_SECONDS=seconds, DATASET_SIZE=10000)
    if group == "authentication":
        users = max(20, 4 * rate)
        config.update(LOAD_MODEL="parallel-arrival", LOGIN_VUS=users, VUS=users + 26,
                      LOGIN_RATE=rate, ARRIVAL_RATE=rate + 10, K6_LOCAL_IPS=ips(min(20, rate)))
        return "login-spike", config
    if group in ("mixed", "write-heavy"):
        users = max(20, min(250, rate))
        config.update(CLIENT_MODE="distinct", VUS=users, MAX_VUS=users, BENCHMARK_ACTORS=users,
                      FIXTURE_COUNT=users * (seconds + 3))
    else:
        users = max(20, (rate + 7) // 8)
        config.update(CLIENT_MODE="anonymous", VUS=users, MAX_VUS=max(rate, users), K6_LOCAL_IPS=ips(users))
        if group == "dutch-price":
            config.update(CACHE_STATE=kind, DATASET_SIZE=max(1000, rate * seconds + 1))
    return group, config


def severe(row):
    return (row.get("recovery_failed") or row["http_503"] + row["request_timeouts"] >= .2 * max(1, row["api_requests"])
            or row["dropped"] >= .1 * row["offered_ops_s"] * row["seconds"])


def boundary(points):
    """Repeat the first impaired point and its predecessor, or the highest clean point."""
    for i, (_, row) in enumerate(points):
        if (row["issues"] or row["http_503"] or row["rate_limited"]
                or row["goodput"] < .98 * row["offered_ops_s"]):
            return [rate for rate, _ in points[max(0, i-1):i+1]]
    return [points[-1][0]]


def save(path, value):
    atomic(path, json.dumps(value, indent=2) + "\n")


def checkpoint(root, manifest, resume):
    path = root / "manifest.json"
    if path.exists():
        if not resume:
            raise ValueError("Existing checkpoint requires --resume")
        if json.loads(path.read_text()) != manifest:
            raise ValueError("Application, tooling or plan changed")
        progress = json.loads((root / "progress.json").read_text())
        for item in progress.values():
            location = (root / item["path"]).resolve()
            if not location.is_relative_to(root.resolve()):
                raise ValueError("Checkpoint path escapes results")
            if item["state"] == "running":
                item["state"] = "interrupted"
            if item["state"] in ("success", "failed"):
                result = location / "result.json"
                if not result.exists() or k.sha(result) != item["sha256"]:
                    raise ValueError("Missing or corrupt point " + str(result))
        save(root / "progress.json", progress)
        return progress
    if resume or any(root.iterdir()):
        raise ValueError("Expected an empty destination or an existing checkpoint")
    save(root / "progress.json", {})
    save(path, manifest)
    return {}


def export_checkpoint(root, progress):
    """Keep a portable resume archive independent of the raw sample volume."""
    target = root.parent / "calibration-checkpoint.zip"
    tmp = target.with_suffix(".tmp")
    with zipfile.ZipFile(tmp, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        for name in ("session.json", "manifest.json", "progress.json", "report.md", "summary.csv",
                     "quota-breakdown.csv", "resource-usage.csv", "rejection-codes.csv"):
            archive.write(root / name, "calibration-results/" + name)
        for item in progress.values():
            if item["state"] in ("success", "failed"):
                path = root / item["path"] / "result.json"
                archive.write(path, "calibration-results/" + path.relative_to(root).as_posix())
    tmp.replace(target)


def login_recovery(run, env, cfg):
    time.sleep(12)
    with (run / "recovery.log").open("w") as log:
        result = sp.run([env["K6_BIN"], "run", "--quiet", "--summary-export", run / "recovery.json",
                         "--out", f"json={run}/recovery.json.gz", k.HERE / "scenarios/login-spike.js"],
                        stdout=log, stderr=sp.STDOUT, timeout=45,
                        env=dict(env, CALIBRATION="recovery", K6_LOCAL_IPS=cfg["K6_LOCAL_IPS"]))
    if result.returncode not in (0, 99):
        raise RuntimeError("Recovery workload failed to execute")


def recover():
    # This read is outside the before/after snapshots and never retries a write.
    start = time.monotonic()
    time.sleep(2)
    while True:
        try:
            value = k.get(k.BASE + "/api/auctions/00000000-0000-4000-8000-020000000001/price")
            if value["code"] == 1000 and value["result"]["current_price"] == 2000:
                return round(time.monotonic() - start, 3)
        except (ValueError, OSError):
            pass
        if time.monotonic() - start > 12:
            raise RuntimeError("Read recovery failed")
        time.sleep(.5)


class Sweep:
    def __init__(self, root, progress, args):
        self.root, self.progress, self.args = root, progress, args
        self.seconds = 6 if args.quick else 60
        self.executed = 0

    def flush(self):
        save(self.root / "progress.json", self.progress)
        publish(self.root, self.progress)

    def point(self, group, kind, rate, attempt):
        name = f"{kind}-{rate}-{attempt}"
        key = f"{self.mode}-{group}-{name}"
        previous = self.progress.get(key, {})
        if previous.get("state") in ("success", "failed"):
            return json.loads((self.root / previous["path"] / "result.json").read_text())["summary"]
        if self.args.limit and self.executed >= self.args.limit:
            raise StopIteration
        reason = guard(self.root, 0)
        if reason:
            raise RuntimeError(reason)
        self.executed += 1
        label = self.label
        folder = self.root / group
        if self.env is None:
            self.env, self.procs = self.stack.enter_context(k.start(
                self.mode, label, self.root, self.state, self.manifest, flags=MODES[self.mode]
            ))
            self.env.update(WARMUP_SECONDS="3" if self.args.quick else "30",
                            DURATION=f"{self.seconds}s", CALIBRATION="1")
        self.env["OUTPUT_DIR"] = str(folder)
        run = folder / (label + "-" + name)
        item = dict(state="running", path=str(run.relative_to(self.root)), started=k.now())
        if previous:
            item["previous"] = previous["path"]
        self.progress[key] = item
        self.flush()
        print(k.now(), key, flush=True)
        try:
            if kind == "faults":
                run.mkdir()
                # A resumed session starts with an empty database.
                sp.run([k.DB, "reset"], env=dict(self.env, FIXTURE_VUS="0", DATASET_SIZE="1000"),
                       stdout=sp.DEVNULL, check=True)
                context = json.loads(Path(self.env["BENCHMARK_V3_STATE"]).read_text())
                save(run / "actuator-before.json", k.actuator(context, self.env))
                k.redis_recovery(label, self.root, self.env, self.procs, run)
                save(run / "actuator-after.json", k.actuator(context, self.env))
                probes = json.loads((self.root / (label + "-redis-recovery.json")).read_text())
                save(run / "probes.json", probes)
                issues = check_probes(probes, True)
                decisions, cache = admission_delta(run), cache_delta(run)
                failures = [dict(phase=p["phase"], endpoint="dutch_price", status=p["result"][0],
                                 code=p["result"][1], count=1) for p in probes if p["result"][0] != 200]
                reasons = {"admission_" + key: decisions[key] for key in k.ADMISSION_FAILURES}
                if (decisions["unavailable"] != len(failures) or sum(reasons.values()) != len(failures)
                        or not cache["fallback_db_load"]):
                    issues.append("fault counters do not match outage probes")
                result = dict(summary=dict(issues=" | ".join(issues), http_503=len(failures),
                                           http_503_1011=decisions["unavailable"],
                                           price_fallback_db_load=cache["fallback_db_load"],
                                           price_redis_timeout=cache["redis_timeout"],
                                           price_redis_connect=cache["redis_connect"],
                                           **reasons), failures=failures)
            else:
                scenario, cfg = settings(group, kind, rate, self.seconds)
                code = k.measure(folder, self.mode, label, (name, scenario, cfg), self.env)
                if group == "authentication":
                    login_recovery(run, self.env, cfg)
                result = analyze(run, cfg, code)
                declared = fields(run / "manifest.txt")
                for flag, expected in zip(("cache", "limiter", "bulkhead"), MODES[self.mode]):
                    if declared.get(flag) != str(expected).lower():
                        raise ValueError(f"Unexpected {flag} for {self.mode}")
                try:
                    result["summary"]["read_recovery_s"] = recover()
                except RuntimeError as exc:
                    result["summary"]["issues"] += " " + str(exc)
                    result["summary"]["recovery_failed"] = True
            if kind != "faults" and severe(result["summary"]):
                result["summary"]["issues"] += " overload stop"
            save(run / "result.json", result)
            row = result["summary"]
            item.update(state="failed" if row["issues"] else "success", sha256=k.sha(run / "result.json"))
            print(k.now(), key, item["state"], row["issues"], flush=True)
            return row
        except BaseException as exc:
            item.update(state="interrupted", error=str(exc) or type(exc).__name__)
            raise
        finally:
            item["finished"] = k.now()
            self.flush()
            export_checkpoint(self.root, self.progress)

    def run_stream(self, group, kind, rates):
        points = []
        for rate in rates:
            row = self.point(group, kind, rate, "probe")
            if severe(row):
                print("Overload stop", self.mode, group, kind, rate, flush=True)
                break
            points.append((rate, row))
        if not self.args.quick and points:
            for repeat in range(1, 4):
                for rate in boundary(points):
                    if severe(self.point(group, kind, rate, f"repeat{repeat}")):
                        print("Overload stop", self.mode, group, kind, rate, flush=True)
                        return

    def execute(self, state, manifest):
        self.state, self.manifest = state, manifest
        for mode in self.args.modes:
            groups = list(streams(mode, self.args.groups, self.args.quick))
            if not groups:
                continue
            self.mode, self.label = mode, mode + "-" + os.urandom(4).hex()
            self.env = None
            with ExitStack() as self.stack:
                for group, kind, rates in groups:
                    self.run_stream(group, kind, rates)
                if mode == "calibration-final" and "dutch-price" in self.args.groups:
                    self.point("dutch-price", "faults", 0, "probe")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--quick", action="store_true", help="Short functional checks only")
    parser.add_argument("--resume", action="store_true")
    parser.add_argument("--limit", type=int, help="Checkpoint after this many new points")
    parser.add_argument("--modes", nargs="+", choices=MODES, default=list(MODES))
    parser.add_argument("--groups", nargs="+", choices=RATES, default=list(RATES))
    parser.add_argument("--rates", type=int, nargs="+", help="Override a single non-price group in ascending order")
    args = parser.parse_args()
    if len(set(args.modes)) != len(args.modes) or len(set(args.groups)) != len(args.groups):
        parser.error("Duplicate modes or groups")
    if args.rates:
        if (len(args.groups) != 1 or args.groups[0] == "dutch-price" or args.rates != sorted(set(args.rates))
                or min(args.rates) < 1 or max(args.rates) > (100 if args.groups[0] == "authentication" else 1000)):
            parser.error("Expected one load group and unique ascending positive rates within bounds")
        if args.quick and len(args.rates) != 1:
            parser.error("Quick mode accepts only one rate")
        RATES[args.groups[0]] = args.rates
    if args.limit is not None and args.limit < 1:
        parser.error("limit must be positive")
    if not any(list(streams(m, args.groups, args.quick)) for m in args.modes):
        parser.error("No compatible workloads")
    manifest = k.validate(k.ROOT)
    with zipfile.ZipFile(k.ROOT / "jars/v3.jar") as jar:
        if b"kronyka.admission.limited" not in jar.read(
                "BOOT-INF/classes/example/kronyka/infrastructure/security/RedisAdmission.class"):
            parser.error("The V3 JAR lacks quota metrics. Package the instrumented application with --v3-ref HEAD")
    root = Path(os.environ.get("KAGGLE_WORK_DIR", "/kaggle/working")).resolve() / "calibration-results"
    root.mkdir(parents=True, exist_ok=True)
    plan = dict(rates=RATES, quick=args.quick, groups=args.groups, modes=args.modes, flags=MODES,
                tuning=k.tuning(k.ROOT), application=manifest["jars"]["v3"],
                tooling_sha256=hashlib.sha256(json.dumps(manifest["files"], sort_keys=True).encode()).hexdigest())
    progress = checkpoint(root, json.loads(json.dumps(plan)), args.resume)
    for group in RATES:
        for child in ("console", "locks"):
            (root / group / child).mkdir(parents=True, exist_ok=True)
    def interrupt(*_):
        raise KeyboardInterrupt
    signal.signal(signal.SIGTERM, interrupt)
    sessions = root / "session.json"
    history = json.loads(sessions.read_text()) if sessions.exists() else []
    limits = {name: (Path("/sys/fs/cgroup") / name).read_text().strip()
              for name in ("cpu.max", "memory.max") if (Path("/sys/fs/cgroup") / name).exists()}
    session = dict(start=k.now(), cpus=os.cpu_count(), limits=limits, k6=k.output(os.environ["K6_BIN"], "version"),
                   java=k.output(Path(os.environ["JAVA_HOME"]) / "bin/java", "--version"), state="running")
    if history and history[-1]["state"] == "running":
        history[-1]["state"] = "interrupted"
    history.append(session)
    save(sessions, history)
    with tempfile.TemporaryDirectory(prefix="calibration-") as tmp:
        state = Path(tmp)
        state.chmod(0o755)
        k.configure(root, state, manifest, args.quick)
        sweep = Sweep(root, progress, args)
        sweep.flush()
        try:
            with (root / "database.log").open("a") as log:
                for action in ("start", "upgrade"):
                    sp.run([k.DB, action], stdout=log, stderr=sp.STDOUT, check=True)
            sweep.execute(state, manifest)
            session["state"] = "finished_with_failures" if any(v["state"] == "failed" for v in progress.values()) else "finished"
        except StopIteration:
            session["state"] = "checkpoint"
        except BaseException:
            session["state"] = "interrupted"
            raise
        finally:
            session["end"] = k.now()
            save(sessions, history)
            if (state / "pgdata/.kronyka-disposable-benchmark").exists():
                sp.run([k.DB, "stop"], check=True)
            export_checkpoint(root, progress)


if __name__ == "__main__":
    main()
