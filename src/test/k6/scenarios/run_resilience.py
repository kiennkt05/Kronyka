"""Validate one app against a disposable database and two isolated Redis instances."""
import argparse
import hashlib
import json
import os
import secrets
import subprocess
import time
from urllib.error import URLError
from urllib.request import urlopen

from run_auth_spike import ROOT, HERE, seed, write_json


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--jar-dir", default="build/libs")
    args = parser.parse_args()
    jar, = (ROOT / args.jar_dir).glob("*.jar")
    project = "c05-resilience-" + secrets.token_hex(4)
    folder = ROOT / "build/c05" / project
    folder.mkdir(parents=True)
    print(folder, flush=True)
    env = dict(os.environ, BENCH_JAR=jar.as_posix(), BENCH_OUTPUT=folder.as_posix(),
               BENCH_DB_PASSWORD=secrets.token_hex(16), BENCH_JWT_SECRET=secrets.token_hex(32),
               FIXTURE_PASSWORD=secrets.token_hex(12), BULKHEAD="true")
    compose = ["docker", "compose", "-p", project, "-f", str(HERE / "compose.auth-spike.yaml"),
               "-f", str(HERE / "compose.resilience.yaml")]

    def dc(*args):
        return subprocess.check_output(compose + list(args), env=env, text=True).strip()

    def redis(*args):
        return dc("exec", "-T", "cache", "redis-cli", "--raw", *args)

    def cache_stats():
        info = dict(line.split(":", 1) for line in redis("INFO", "stats").splitlines() if ":" in line)
        return {key: int(info[key]) for key in ("keyspace_hits", "keyspace_misses")}

    results = {"jarSha256": hashlib.sha256(jar.read_bytes()).hexdigest(), "cases": []}

    def run(mode):
        print(mode, flush=True)
        env.update(CASE=mode, RUN_ID=mode)
        dc("run", "--rm", "--no-deps", "k6", "run", "--quiet", "/resilience.js")
        case = json.loads((folder / (mode + ".json")).read_text())
        if case["metrics"]["checks"]["rate"] != 1:
            raise RuntimeError(f"Failed checks for {mode}")
        results["cases"].append(case)
        write_json(folder / "results.json", results)

    try:
        dc("up", "-d", "--wait", "postgres", "cache", "quota", "app")
        port = dc("port", "app", "8080").split(":")[-1]
        base = "http://127.0.0.1:" + port
        for _ in range(90):
            try:
                with urlopen(base + "/actuator/health", timeout=2) as response:
                    if response.status == 200:
                        break
            except (URLError, ConnectionError, TimeoutError):
                if not dc("ps", "--status", "running", "-q", "app"):
                    raise RuntimeError(dc("logs", "--tail", "30", "app"))
            time.sleep(1)
        else:
            raise RuntimeError("App not ready")
        users, ids = seed(base + "/api", env["FIXTURE_PASSWORD"])
        env.update(FIXTURE_USERS=",".join(users), FIXTURE_IDS=",".join(ids))
        if redis("DBSIZE") != "0":
            raise RuntimeError("Expected an empty private price cache")
        run("cold")
        results["cold"] = cache_stats()
        if redis("DBSIZE") != str(len(ids)) or results["cold"]["keyspace_misses"] < len(ids):
            raise RuntimeError("Cold reads did not load all keys")
        run("hot")
        results["hot"] = cache_stats()
        if results["hot"]["keyspace_hits"] - results["cold"]["keyspace_hits"] != len(ids):
            raise RuntimeError("Warm reads missed cache")
        run("mixed")
        dc("pause", "cache")
        try:
            run("timeout")
        finally:
            dc("unpause", "cache")
        dc("stop", "-t", "2", "cache")
        run("disconnect")
        dc("start", "cache")
        run("recovered")
        if redis("DBSIZE") != str(len(ids)):
            raise RuntimeError("Cache did not refill")
        run("limit")
        dc("stop", "-t", "2", "quota")
        run("quota-down")
        dc("start", "quota")
        run("quota-recovered")
    finally:
        dc("down", "-v", "--remove-orphans")


if __name__ == "__main__":
    main()
