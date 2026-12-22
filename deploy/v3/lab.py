"""Private P3 Compose lab. Database and Redis ports are never published."""
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import time
from urllib.request import Request, urlopen
from urllib.error import HTTPError

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "src/test/k6/scenarios"))
from run_auth_spike import seed, write_json

MODES = {
    "direct": (False, False, False),
    "cache": (True, False, False),
    "limit": (False, True, False),
    "bulkhead": (False, False, True),
    "final": (True, True, True),
}
APPS = ("app", "app-2")
# Lab.switch checks these against both running applications before taking measurements.
LOGIN_BURST, LOGIN_REFILL = 10, 3


def require(ok, reason):
    if not ok:
        raise RuntimeError(reason)


class Lab:
    def __init__(self, tag):
        self.name = "v3-" + secrets.token_hex(5)
        self.folder = ROOT / "build/v3" / self.name
        self.folder.mkdir(parents=True)
        print(self.folder, flush=True)
        # Isolate test defaults from local deployment overrides. Only the network is caller-selected.
        environment = {k: v for k, v in os.environ.items()
                       if not k.startswith(("KRONYKA_", "V3_")) or k in ("V3_SUBNET", "V3_PROXY_IP")}
        self.env = dict(environment, KRONYKA_IMAGE_TAG=tag, POSTGRES_DB="v3_test", POSTGRES_USER="p3",
                        JWT_SECRET=secrets.token_hex(32), POSTGRES_PASSWORD=secrets.token_hex(24),
                        V3_PASSWORD=secrets.token_hex(12), V3_OUT=self.folder.as_posix(),
                        SPRING_PROFILES_ACTIVE="benchmark", KRONYKA_APP2_SETTLEMENT_ENABLED="true")
        self.compose = ["docker", "compose", "--env-file", os.devnull, "-p", self.name]
        for f in ("compose.yaml", "compose.scale.yaml", "compose.v3.yaml", "deploy/v3/compose.test.yaml"):
            self.compose.extend(["-f", str(ROOT / f)])
        image, = json.loads(subprocess.check_output(["docker", "image", "inspect", "kronyka-app:" + tag]))
        self.report = {"jarSha256": image["Config"]["Labels"]["kronyka.jar.sha256"],
                       "project": self.name, "image": image["Id"]}

    def dc(self, *args, stdin=None, timeout=160):
        # Preserve LF for curl -K inside Linux containers even from Windows.
        for attempt in range(3):
            result = subprocess.run(self.compose + list(args), cwd=ROOT, env=self.env,
                                    capture_output=True, input=None if stdin is None else stdin.encode(), timeout=timeout)
            # A transient Docker Desktop plugin discovery failure occurs before dispatch.
            # Never retry timeouts, failed HTTP commands or ambiguous writes.
            if result.returncode != 125 or b"unknown flag: --env-file" not in result.stderr:
                break
            time.sleep(.5 * (attempt + 1))
        if result.returncode:
            raise RuntimeError(f"Compose {args[0]} failed ({result.returncode}): {result.stderr[-900:]}")
        return result.stdout.decode("utf8").strip()

    def sql(self, query):
        return self.dc("exec", "-T", "postgres", "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
                       "-U", "p3", "-d", "v3_test", stdin=query)

    def redis(self, *args, service="redis"):
        return self.dc("exec", "-T", service, "redis-cli", "--raw", *args)

    def http(self, path, method="GET", data=None, token=None, node=None, headers=None):
        headers = dict(headers or {})
        if token:
            headers["Authorization"] = "Bearer " + token
        if data is not None:
            headers["Content-Type"] = "application/json"
        if node:
            require(node in APPS, "Unknown application")
            config = ["silent"] + [f'header = "{k}: {v}"' for k, v in headers.items()]
            if data is not None:
                config.append("data = " + json.dumps(json.dumps(data)))
            raw = self.dc("exec", "-T", node, "curl", "-sS", "-m", "6", "-K", "-", "-X", method,
                          "-w", "\\n%{http_code}", "http://127.0.0.1:8080" + path, stdin="\n".join(config) + "\n")
            body, status = raw.rsplit("\n", 1)
            return int(status), json.loads(body), {}
        request = Request(self.base + path, None if data is None else json.dumps(data).encode(),
                          headers=headers, method=method)
        try:
            response = urlopen(request, timeout=7)
        except HTTPError as failure:
            response = failure
        with response:
            raw = response.read()
            try:
                payload = json.loads(raw)
            except ValueError:
                payload = {}
            return response.status, payload, response.headers

    def login(self, index, node=None):
        status, result, _ = self.http("/api/auth/login", "POST", {
            "username": self.users[index], "password": self.env["V3_PASSWORD"]}, node=node)
        require(status == 200, f"Login failed {status}")
        return result["result"]["access_token"]

    def configure(self, mode, terminal=False):
        cache, limit, bulkhead = MODES[mode]
        self.env.update(V3_NAMESPACE=self.name + "-" + secrets.token_hex(3),
                        V3_CACHE=str(cache).lower(), V3_LIMITER=str(limit).lower(),
                        V3_BULKHEAD=str(bulkhead).lower(), V3_TERMINAL=str(terminal).lower())
        print("Mode", mode, self.env["V3_NAMESPACE"], flush=True)

    def start(self):
        self.configure("direct")
        self.dc("config", "--quiet")
        self.dc("up", "-d", "--no-build", "--wait", "--wait-timeout", "110")
        self.base = "http://127.0.0.1:" + self.dc("port", "nginx", "80").split(":")[-1]
        self.report["migration"] = self.dc("logs", "--no-log-prefix", "migrate")
        self.report["repeatMigration"] = self.dc("run", "--rm", "--no-deps", "migrate")
        require(self.report["repeatMigration"].count("skipped") >= 2, "Non-idempotent migration")
        self.sql("CREATE EXTENSION IF NOT EXISTS pg_stat_statements;")
        self.users, self.ids = seed(self.base + "/api", self.env["V3_PASSWORD"])
        self.env["V3_IDS"] = ",".join(self.ids)
        self.token = self.login(0)
        write_json(self.folder / "lab.json", self.report)

    def switch(self, mode, terminal=False):
        self.configure(mode, terminal)
        self.dc("up", "-d", "--no-build", "--no-deps", "--wait", "--wait-timeout", "100", *APPS)
        self.dc("exec", "-T", "nginx", "nginx", "-s", "reload")
        for node in APPS:
            require(self.http("/api/auth/me", token=self.token, node=node)[0] == 200, "JWT cross-replica failure")
            actual = self.dc("exec", "-T", node, "printenv", "KRONYKA_ADMISSION_LOGIN_BURST",
                             "KRONYKA_ADMISSION_LOGIN_PERSECOND", "KRONYKA_ADMISSION_ENABLED",
                             "KRONYKA_CACHE_DUTCHPRICE_ENABLED", "KRONYKA_AUTH_BCRYPTBULKHEAD_ENABLED").splitlines()
            expected = [str(LOGIN_BURST), str(LOGIN_REFILL), self.env["V3_LIMITER"],
                        self.env["V3_CACHE"], self.env["V3_BULKHEAD"]]
            require(actual == expected, f"Unexpected effective flags or login quota on {node}: {actual}")

    def __enter__(self):
        try:
            self.start()
            return self
        except BaseException:
            self.__exit__(*sys.exc_info())
            raise

    def __exit__(self, exc_type, *args):
        try:
            if exc_type:
                for app in APPS:
                    logs = self.dc("logs", "--tail", "60", app)
                    for secret in ("JWT_SECRET", "POSTGRES_PASSWORD", "V3_PASSWORD"):
                        logs = logs.replace(self.env[secret], "[redacted]")
                    (self.folder / (app + ".log")).write_text(logs, encoding="utf8")
        finally:
            self.dc("down", "-v", "--remove-orphans")


if __name__ == "__main__":
    with Lab(sys.argv[1]) as lab:
        lab.switch("final", True)
        print(lab.report)
        print(lab.http("/api/auctions/" + lab.ids[0] + "/price")[0])
