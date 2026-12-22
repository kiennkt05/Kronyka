"""Run C05 on a fresh private Compose project. Build bootJar before starting."""
import argparse
import hashlib
import json
import os
import secrets
import subprocess
import time
from datetime import datetime, timedelta, timezone
from pathlib import Path
from urllib.request import Request, urlopen
from urllib.error import URLError

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[3]


def output(*args):
    return subprocess.check_output(args, text=True).strip()


def write_json(path, obj):
    path.write_text(json.dumps(obj, indent=2) + "\n", encoding="utf-8")


def seed(base, password):
    def post(path, payload, token=None):
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = "Bearer " + token
        request = Request(base + path, json.dumps(payload).encode(), headers)
        with urlopen(request, timeout=10) as response:
            data = json.load(response)
        if data["code"] != 1000:
            raise ValueError("Fixture creation failed at " + path)
        return data["result"]

    users, ids = [], []
    now = datetime.now(timezone.utc)
    for i in range(4):
        user = "c05_user_" + str(i)
        credentials = {"username": user, "password": password}
        post("/auth/register", dict(credentials, full_name="C05 fixture"))
        token = post("/auth/login", credentials)["access_token"]
        result = post("/auctions/dutch", {
            "title": "C05 fixture " + str(i), "start_price": 100000, "floor_price": 100000,
            "step_decrement": 1, "step_interval_seconds": 60,
            "start_time": now.isoformat(), "end_time": (now + timedelta(days=1)).isoformat()
        }, token)
        users.append(user)
        ids.append(result["auction_id"])
    return users, ids


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--repeat-pair", type=int, choices=[1, 2, 3])
    parser.add_argument("--saturate", type=int, help="Extra enabled-only spike rate after the comparison")
    parser.add_argument("--saturation-only", action="store_true", help="Run smoke and saturation only")
    parser.add_argument("--carriers", type=int, help="Virtual thread scheduler parallelism for saturation only")
    parser.add_argument("--spike-vus", type=int, default=12, choices=range(1, 65), metavar="1..64",
                        help="Preallocated VUs per scenario in the saturation run only")
    args = parser.parse_args()
    if args.saturation_only and (args.repeat_pair or not args.saturate):
        parser.error("--saturation-only requires --saturate and excludes --repeat-pair")
    if args.carriers is not None and (args.carriers < 1 or not args.saturate):
        parser.error("--carriers requires a positive integer and --saturate")
    if args.saturate is not None and args.saturate <= 20:
        parser.error("Saturation must exceed 20 login requests per second")
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    project = "c05-" + stamp.lower() + "-" + secrets.token_hex(2)
    folder = ROOT / "build" / "c05" / project
    jar, = (ROOT / "build/libs").glob("*.jar")
    folder.mkdir(parents=True)
    env = dict(os.environ, BENCH_JAR=jar.as_posix(), BENCH_OUTPUT=folder.as_posix(),
               BENCH_DB_PASSWORD=secrets.token_hex(16), BENCH_JWT_SECRET=secrets.token_hex(32),
               FIXTURE_PASSWORD=secrets.token_hex(12), BULKHEAD="false")
    compose = ["docker", "compose", "-p", project, "-f", str(HERE / "compose.auth-spike.yaml")]

    def dc(*args, **kwargs):
        return subprocess.run(compose + list(args), env=env, check=kwargs.pop("check", True), **kwargs)

    meta = {"startedUtc": stamp, "commit": output("git", "-C", str(ROOT), "rev-parse", "HEAD"),
            "jarSha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
            "scriptSha256": hashlib.sha256((HERE / "auth-spike-auction.js").read_bytes()).hexdigest(),
            "docker": output("docker", "info", "--format", "{{.ServerVersion}} {{.NCPU}} CPUs {{.MemTotal}} bytes"),
            "limits": {"app": "2 CPU / 1 GiB", "postgres": "1 CPU / 512 MiB", "k6": "1 CPU / 512 MiB"},
            "runs": []}
    try:
        dc("pull", "--policy", "missing")
        meta["images"] = {tag: output("docker", "image", "inspect", "-f", "{{.Id}}", tag)
                          for tag in ["eclipse-temurin:25-jre", "postgres:18-alpine", "grafana/k6:1.4.2"]}
        meta["k6"] = dc("run", "--rm", "--no-deps", "k6", "version", capture_output=True, text=True).stdout.strip()
        dc("run", "--rm", "--no-deps", "k6", "inspect", "/scenario.js", stdout=subprocess.DEVNULL)
        dc("up", "-d", "--wait", "postgres")
        plan = [("smoke", True)]
        pairs = [args.repeat_pair] if args.repeat_pair else [1, 2, 3]
        for pair in [] if args.saturation_only else pairs:
            for enabled in [pair == 2, pair != 2]:
                plan.append((f"pair{pair}-{'on' if enabled else 'off'}", enabled))
        if args.saturate:
            plan.append(("saturation", True))
        for index, (run, enabled) in enumerate(plan):
            env["BENCH_SPIKE"] = str(args.saturate) if run == "saturation" else ""
            env["BENCH_PRE_VUS"] = str(args.spike_vus) if run == "saturation" else ""
            if run == "saturation":
                meta["saturationPreVus"] = args.spike_vus
            env["BENCH_JVM"] = ""
            if run == "saturation" and args.carriers:
                env["BENCH_JVM"] = f"-Djdk.virtualThreadScheduler.parallelism={args.carriers}"
            env.update(BULKHEAD=str(enabled).lower(), RUN_ID=run, PROFILE="full" if index else "smoke")
            dc("up", "-d", "--no-deps", "--force-recreate", "app")
            port = dc("port", "app", "8080", capture_output=True, text=True).stdout.strip().split(":")[-1]
            base = "http://127.0.0.1:" + port
            for _ in range(90):
                try:
                    with urlopen(base + "/actuator/health", timeout=2) as response:
                        if json.load(response)["status"] == "UP":
                            break
                except (URLError, TimeoutError, ConnectionError):
                    pass
                time.sleep(1)
            else:
                raise RuntimeError("Application health check failed")
            if index == 0:
                users, ids = seed(base + "/api", env["FIXTURE_PASSWORD"])
                env.update(FIXTURE_USERS=",".join(users), FIXTURE_IDS=",".join(ids))
                meta["auctionIds"] = ids
            app = dc("ps", "-q", "app", text=True, capture_output=True).stdout.strip()
            settings = json.loads(output("docker", "inspect", "--format", "{{json .Config.Env}}", app))
            flags = [s for s in settings if s.startswith(("KRONYKA_AUTH_BCRYPT", "KRONYKA_CACHE_DUTCHPRICE"))
                     or s.startswith("JAVA_TOOL_OPTIONS=-Djdk.virtualThreadScheduler.parallelism=")]
            assert "KRONYKA_AUTH_BCRYPTBULKHEAD_ENABLED=" + env["BULKHEAD"] in flags
            print("Starting", run, flush=True)
            with (folder / (run + ".log")).open("w", encoding="utf-8") as log:
                result = dc("run", "--rm", "--no-deps", "k6", "run", "--quiet", "/scenario.js",
                            stdout=log, stderr=subprocess.STDOUT, check=False)
            if run == "saturation" and result.returncode == 0:
                rows = json.loads((folder / "saturation.json").read_text())["rows"]
                busy = {r["phase"]: r["authBusy"] for r in rows}
                meta["saturationPassed"] = busy["baseline"] == busy["recovery"] == 0 and busy["spike"] > 0
            meta["runs"].append({"id": run, "exitCode": result.returncode, "settings": flags})
            write_json(folder / "manifest.json", meta)
            print(run, "exit", result.returncode, flush=True)
            if not (folder / (run + ".json")).exists() or (not index and result.returncode):
                raise RuntimeError("Invalid run; see " + str(folder / (run + ".log")))
    finally:
        dc("down", "-v", "--remove-orphans")
    print(folder)
    return int(any(r["exitCode"] for r in meta["runs"]) or not meta.get("saturationPassed", True))


if __name__ == "__main__":
    raise SystemExit(main())
