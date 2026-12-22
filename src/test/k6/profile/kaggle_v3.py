"""Orchestrate the C06 CPU comparison from the private, checksummed jar package."""
from contextlib import contextmanager
from concurrent.futures import ThreadPoolExecutor
import csv
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess as sp
import sys
import tarfile
import tempfile
import time
from urllib.error import HTTPError
from urllib.request import Request, build_opener, ProxyHandler

HERE = Path(__file__).resolve().parents[1]
ROOT = HERE.parents[2]
DB = HERE / "seed/benchmark-db.sh"
BASE = "http://127.0.0.1:18080"
HTTP = build_opener(ProxyHandler({}))
VERSIONS = ("v0", "v1", "v2-single", "v2-dual", "v3-direct", "v3-cache", "v3-final")
STORES = {"cache": (16379, "allkeys-lru"), "admission": (16380, "noeviction")}
REJECTION_REASONS = ("flight_limit", "waiter_limit", "db_queue_full", "db_wait_timeout", "batch_timeout", "interrupted")
PRICE_EVENTS = ("hit", "miss", "db_load", "fallback_db_load", "rejected", "coalesced", "wait_timeout",
                "wait_fallback", "read_error", "write_error", "redis_timeout", "redis_connect", "db_query", "batch_join", *REJECTION_REASONS)
PRICE_GAUGES = ("kronyka.dutch.price.db.active", "kronyka.dutch.price.db.waiting", "kronyka.dutch.price.flights")
ADMISSION_FAILURES = ("borrow", "socket_timeout", "connect", "pipeline", "command",
                      "deadline", "queue_full", "closed", "interrupted")
FLAGS = {
    "v3-direct": (False, False, False),
    "v3-cache": (True, False, False),
    "v3-bulkhead": (True, False, True),
    "v3-limiter": (True, True, False),
    "v3-final": (True, True, True),
}


def tuning(root):
    """Translate the same four-CPU Compose overrides for the native JVMs."""
    keys = {
        "V3_READ_BURST": "KRONYKA_ADMISSION_READ_BURST",
        "V3_WRITE_BURST": "KRONYKA_ADMISSION_WRITE_BURST",
        "V3_ORDINARY_BURST": "KRONYKA_ADMISSION_ORDINARY_BURST",
        "V3_READ_RATE": "KRONYKA_ADMISSION_READ_PERSECOND",
        "V3_WRITE_RATE": "KRONYKA_ADMISSION_WRITE_PERSECOND",
        "V3_ORDINARY_RATE": "KRONYKA_ADMISSION_ORDINARY_PERSECOND",
        "V3_PERMITS": "KRONYKA_AUTH_BCRYPTBULKHEAD_MAXCONCURRENT",
    }
    values = {}
    for line in (root / "deploy/v3/phase5.env").read_text().splitlines():
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        name, _, value = line.partition("=")
        if name not in keys or keys[name] in values or not value.isdecimal() or int(value) < 1:
            raise ValueError(f"Invalid Phase 5 setting: {name}")
        values[keys[name]] = value
    if len(values) != len(keys):
        raise ValueError("Incomplete Phase 5 configuration")
    return values


def now():
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def validate(root):
    manifest = json.loads((root / "inputs.json").read_text())
    for name, value in manifest["files"].items():
        if sha(root / name) != value:
            raise ValueError(f"Unexpected benchmark file: {name}")
    for version, jar in manifest["jars"].items():
        if sha(root / "jars" / (version + ".jar")) != jar["sha256"]:
            raise ValueError(f"Unexpected jar: {version}")
    return manifest


def workloads(version, quick):
    if version in ("v3-bulkhead", "v3-limiter"):
        yield "login-spike", "login-spike", {}
        return
    yield "smoke", "smoke", {}
    yield "read-heavy", "read-heavy", dict(DATASET_SIZE=10000 if quick else 100000, LOAD_MODEL="arrival", ARRIVAL_RATE=50)
    if version == "v0":
        return  # V0 ran smoke and read-heavy in the V1 study.
    for vus in ([100] if quick else [20, 100, 500, 1000]):
        yield f"mixed-vus-{vus}", "mixed", dict(VUS=vus, DATASET_SIZE=10000)
    if not quick:
        yield "mixed-spike", "mixed", dict(VUS=500, DATASET_SIZE=10000, LOAD_MODEL="spike")
        yield "mixed-arrival", "mixed", dict(DATASET_SIZE=10000, LOAD_MODEL="arrival", ARRIVAL_RATE=100, MAX_VUS=100)
    vus = 20 if quick else 100
    yield f"write-heavy-vus-{vus}", "write-heavy", dict(VUS=vus, DATASET_SIZE=10000)
    yield "dutch-race", "dutch-race", {}
    window = 15000 if quick else 60000
    yield "vickrey-backlog", "vickrey-lifecycle", dict(BACKLOG=5 if quick else 60, COMMIT_WINDOW_MS=window,
                                                       REVEAL_WINDOW_MS=window, SETTLEMENT_WAIT_MS=window * (4 if quick else 2))
    if version == "v2-dual" or version.startswith("v3"):
        for temp in ("cold", "hot"):
            yield "price-" + temp, "dutch-price", dict(DATASET_SIZE=10000, LOAD_MODEL="arrival",
                ARRIVAL_RATE=10, CACHE_STATE=temp)
        yield "login-spike", "login-spike", {}


def matrix_v2(version, quick):
    """Protocol 2. Keep workloads() unchanged for auditing earlier archives."""
    seconds = 20 if quick else 60
    cases = list(workloads(version, quick))
    if any(name == "login-spike" for name, _, _ in cases):
        for label, rate, users in (("login-spike", 20, 80), ("login-stress", 40, 160)):
            yield label, "login-spike", dict(LOAD_MODEL="parallel-arrival", LOGIN_RATE=rate,
                LOGIN_VUS=users, ARRIVAL_RATE=rate + 10, VUS=users + 26, WORK_SECONDS=seconds)
    for name, scenario, cfg in cases:
        if scenario == "login-spike":
            continue
        if scenario in ("smoke", "dutch-race", "vickrey-lifecycle"):
            cfg.update(LOAD_MODEL="single", VUS=1)
            if scenario == "vickrey-lifecycle":
                cfg.update(CLIENT_MODE="distinct", BENCHMARK_ACTORS=3 * cfg["BACKLOG"])
        else:
            cfg.update(WORK_SECONDS=seconds + (16 if cfg.get("LOAD_MODEL") == "spike" else 0))
        if scenario in ("mixed", "write-heavy"):
            actors = cfg.get("MAX_VUS", cfg.get("VUS"))
            cfg.update(CLIENT_MODE="distinct", BENCHMARK_ACTORS=actors,
                       FIXTURE_COUNT=actors * (cfg["WORK_SECONDS"] + 3))
        yield name, scenario, cfg
        if name == "read-heavy" and version != "v0":
            yield "read-clients", scenario, dict(cfg, CLIENT_MODE="distinct", BENCHMARK_ACTORS=20)
            yield "mixed-clients", "mixed", dict(DATASET_SIZE=10000, LOAD_MODEL="arrival", ARRIVAL_RATE=30,
                VUS=30, MAX_VUS=30, CLIENT_MODE="distinct", BENCHMARK_ACTORS=30,
                FIXTURE_COUNT=30 * (seconds + 3), WORK_SECONDS=seconds)
            yield "write-clients", "write-heavy", dict(DATASET_SIZE=10000, LOAD_MODEL="arrival", ARRIVAL_RATE=15,
                VUS=20, MAX_VUS=20, CLIENT_MODE="distinct", BENCHMARK_ACTORS=20,
                FIXTURE_COUNT=20 * (seconds + 3), WORK_SECONDS=seconds)


def matrix(version, quick):
    """Protocol 3. Bind anonymous readers to separate kernel loopback addresses."""
    for name, scenario, cfg in matrix_v2(version, quick):
        if name == "read-heavy":
            cfg = dict(cfg, CLIENT_MODE="anonymous", VUS=20, MAX_VUS=20,
                       K6_LOCAL_IPS=",".join(f"127.0.0.{i}" for i in range(2, 22)))
        yield name, scenario, cfg


def validate_clients(clients, count):
    expected = [f"00000000-0000-4000-8000-01{i:010d}" for i in range(1, count + 1)]
    if [actor["id"] for actor in clients] != expected:
        raise ValueError("Missing, duplicate or misordered benchmark principals")
    tokens = {actor["token"] for actor in clients}
    if len(tokens) != count or not all(tokens):
        raise ValueError("Missing or duplicate benchmark credentials")


def prepare_clients():
    n = int(os.getenv("BENCHMARK_ACTORS", "0"))
    if not n:
        return
    path = Path(os.environ["ACTOR_FILE"])
    pool = path.with_suffix(".pool")
    clients = json.loads(pool.read_text()) if pool.exists() else []
    for i in range(len(clients) + 1, n + 1):
        if os.environ["LIMITER"] == "true":
            time.sleep(.35)
        auth = get(BASE + "/api/auth/login", data={"username": f"bench_buyer_{i}", "password": "KronykaLocalBenchmark42"})
        actor = auth["result"]
        uid = f"00000000-0000-4000-8000-01{i:010d}"
        if actor["user"]["user_id"] != uid or not actor["access_token"]:
            raise ValueError("Unexpected fixture identity")
        clients.append(dict(id=uid, token=actor["access_token"]))
    validate_clients(clients[:n], n)
    for file, data in ((pool, clients), (path, clients[:n])):
        file.touch(mode=0o600)
        file.write_text(json.dumps(data))


def settlement_probe(phase, directory):
    if phase == "before":
        output(DB, "psql", "-v", "ON_ERROR_STOP=1", "-c", """
            CREATE TABLE bench_settled(id uuid PRIMARY KEY, lag_ms numeric);
            CREATE FUNCTION bench_lag() RETURNS trigger LANGUAGE plpgsql AS $probe$
            BEGIN
              INSERT INTO bench_settled VALUES (NEW.id,
                EXTRACT(epoch FROM (clock_timestamp() AT TIME ZONE 'UTC' - NEW.reveal_end_time))*1000);
              RETURN NULL;
            END; $probe$;
            CREATE TRIGGER bench_record AFTER UPDATE ON public.auction FOR EACH ROW
              WHEN (NEW.status = 'SETTLED' AND OLD.status <> 'SETTLED') EXECUTE FUNCTION bench_lag()""")
    if phase == "after":
        rows = output(DB, "psql", "--csv", "-c", "SELECT * FROM bench_settled ORDER BY id")
        (directory / "settled.csv").write_text(rows + "\n")
        output(DB, "psql", "-v", "ON_ERROR_STOP=1", "-c",
               "DROP TRIGGER bench_record ON public.auction; DROP FUNCTION bench_lag(); DROP TABLE bench_settled")


def get(url, token=None, data=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    req = Request(url, data=json.dumps(data).encode() if data else None, headers=headers)
    with HTTP.open(req, timeout=8) as response:
        return json.load(response)


def redis(role, *args):
    return sp.check_output([Path(os.environ["REDIS_BIN_DIR"]) / "redis-cli", "--raw", "-h", "127.0.0.1",
                            "-p", str(STORES[role][0]), *args], text=True, timeout=6).strip()


def redis_stats(role, pid):
    stats = dict(line.split(":", 1) for line in redis(role, "INFO").splitlines() if ":" in line)
    if int(stats["process_id"]) != pid or stats["maxmemory_policy"] != STORES[role][1]:
        raise RuntimeError(f"Not the disposable {role} store")
    return {k: int(stats[k]) for k in ("keyspace_hits", "keyspace_misses", "evicted_keys", "expired_keys",
                                      "used_memory", "rejected_connections", "total_error_replies")}


def actuator(state, environment=None):
    environment = os.environ if environment is None else environment
    if not state["management"]:
        return {}
    # Reuse one benchmark user across seed resets. Keep credentials out of all output directories.
    token = Path(environment["BENCHMARK_V3_STATE"]).with_suffix(".jwt")
    if not token.exists():
        auth = get(BASE + "/api/auth/login", data={"username": "bench_seller", "password": "KronykaLocalBenchmark42"})
        token.touch(mode=0o600)
        token.write_text(auth["result"]["access_token"])
    jwt = token.read_text()
    result = {}
    metrics = ["hikaricp.connections.max", "hikaricp.connections.pending", "hikaricp.connections.timeout",
               "kronyka.settlement.backlog", "kronyka.settlement.lag", "kronyka.settlement.retries",
               "kronyka.auth.bcrypt.active", "kronyka.auth.bcrypt.waiting",
               "kronyka.auth.bcrypt.wait", "kronyka.auth.bcrypt.execution", "kronyka.auth.bcrypt.rejected"]
    metrics.extend(PRICE_GAUGES)
    metrics.extend("kronyka.dutch.price.cache?tag=event:" + key for key in PRICE_EVENTS)
    metrics.extend("kronyka.admission?tag=result:" + key for key in ("allowed", "limited", "unavailable"))
    metrics.extend("kronyka.admission.failure?tag=reason:" + key for key in ADMISSION_FAILURES)
    metrics.extend(("kronyka.admission.queue.depth", "kronyka.admission.queue.wait",
                    "kronyka.admission.pipeline.size", "kronyka.admission.pipeline.time"))
    if environment.get("CALIBRATION"):
        from calibration_report import EXTRA_METRICS
        metrics.extend(EXTRA_METRICS)
    for port in state["management"]:
        root = f"http://127.0.0.1:{port}/actuator/metrics"
        names = set(get(root, jwt)["names"])
        values = {}
        for key in metrics:
            if key.split("?")[0] in names:
                try:
                    values[key] = {m["statistic"]: m["value"] for m in get(root + "/" + key, jwt)["measurements"]}
                except HTTPError as exc:
                    if exc.code != 404:
                        raise
        result[str(port)] = values
    return result


def snapshot(phase, directory):
    state = json.loads(Path(os.environ["BENCHMARK_V3_STATE"]).read_text())
    stores = state["stores"]
    if os.getenv("BACKLOG"):
        settlement_probe(phase, directory)
    if phase in ("before", "reset"):
        # Authenticate before resetting the disposable quota counters.
        if state["management"] and not Path(os.environ["BENCHMARK_V3_STATE"]).with_suffix(".jwt").exists():
            actuator(state)
        for role, pid in stores.items():
            redis_stats(role, pid)
            if redis(role, "FLUSHDB", "SYNC") != "OK":
                raise RuntimeError("Could not isolate the freshly seeded data")
        if phase == "reset":
            prepare_clients()
            return
        if os.getenv("CACHE_STATE") in ("hot", "cold"):
            # Give PostgreSQL and the JVM the same preparation in both cache experiments.
            count = int(os.environ["WORK_SECONDS"]) * int(os.environ["ARRIVAL_RATE"]) + 1
            for i in range(1, count + 1):
                time.sleep(.075)
                response = get(f"{BASE}/api/auctions/00000000-0000-4000-8000-02{i:010d}/price")
                if response["code"] != 1000 or response["result"]["current_price"] != 2000:
                    raise ValueError("Invalid price while priming the hot keys")
            if os.environ["CACHE_STATE"] == "cold" and "cache" in stores:
                redis_stats("cache", stores["cache"])
                if redis("cache", "FLUSHDB", "SYNC") != "OK":
                    raise RuntimeError("Cannot establish the cold cache")
            time.sleep(2)
        output(DB, "psql", "-c", "SELECT pg_stat_statements_reset()")
    info = {r: redis_stats(r, p) for r, p in stores.items()}
    if os.getenv("CALIBRATION"):
        from calibration_report import store_counters
        for role in stores:
            info[role].update(store_counters(redis(role, "INFO", "commandstats")))
        if phase == "after":
            queries = output(DB, "psql", "-Atc", "SELECT coalesce(sum(calls),0) FROM pg_stat_statements "
                             "WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database())")
            (directory / "queries.txt").write_text(queries)
    (directory / f"redis-{phase}.json").write_text(json.dumps(info, indent=2))
    (directory / f"actuator-{phase}.json").write_text(json.dumps(actuator(state), indent=2))


def nginx_config(folder):
    text = (ROOT / "deploy/v3/nginx.conf").read_text()
    text = text.replace("resolver 127.0.0.11 valid=10s ipv6=off;", "")
    text = text.replace("app:8080", "127.0.0.1:18081").replace("app-2:8080", "127.0.0.1:18082")
    text = text.replace("10s resolve;", "10s;").replace("listen 80;", "listen 127.0.0.1:18080;")
    temp = "\n".join(f"{key}_temp_path {folder}/{key};" for key in ("client_body", "proxy", "fastcgi", "scgi", "uwsgi"))
    text = text.replace("http {", "http {\n" + temp)
    user = "user nobody " + sp.check_output(["id", "-gn", "nobody"], text=True).strip() + ";\n" if os.geteuid() == 0 else ""
    return user + f"pid {folder}/nginx.pid;\nerror_log stderr warn;\nworker_rlimit_nofile 65536;\n" + text


def wait_ready(process, probe, seconds=120):
    end = time.monotonic() + seconds
    while process.poll() is None and time.monotonic() < end:
        try:
            if probe():
                return
        except (OSError, sp.SubprocessError, ValueError):
            pass
        time.sleep(.5)
    raise RuntimeError(f"Process {process.pid} failed readiness check, exit={process.poll()}")


def stop(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(15)
        except sp.TimeoutExpired:
            process.kill()
            process.wait()


def log_row(path, *values):
    with path.open("a", newline="") as out:
        csv.writer(out, delimiter="\t", lineterminator="\n").writerow(values)


def output(*args):
    return sp.check_output(args, text=True, timeout=30).strip()


def publish_summary(source, destination):
    # k6 embeds the setup return value, including actor tokens, in summary-export.
    summary = json.loads(source.read_text())
    summary.pop("setup_data", None)
    destination.write_text(json.dumps(summary, indent=2))


def timed(directory, scenario):
    state = json.loads(Path(os.environ["BENCHMARK_V3_STATE"]).read_text())
    roles = dict(state["roles"], monitor=os.getpid())
    before = db_counters()
    samples = directory / "samples.tsv"
    log_row(samples, "elapsed_s", "role", "rss_kb", "cpu_seconds")
    ticks = os.sysconf("SC_CLK_TCK")
    start = time.monotonic()

    def sample():
        pg = int((Path(os.environ["BENCHMARK_DB_DIR"]) / "postmaster.pid").read_text().splitlines()[0])
        postgres = [pg, *map(int, Path(f"/proc/{pg}/task/{pg}/children").read_text().split())]
        for role, pid in {**roles, "postgres": None}.items():
            pids = [pid] if pid else postgres
            if role == "nginx":
                pids.extend(map(int, Path(f"/proc/{pid}/task/{pid}/children").read_text().split()))
            rss = cpu = 0
            for child in pids:
                try:
                    stat = Path(f"/proc/{child}/stat").read_text().rsplit(")", 1)[1].split()
                except FileNotFoundError:
                    continue
                rss += int(stat[21]) * os.sysconf("SC_PAGE_SIZE") // 1024
                cpu += int(stat[11]) + int(stat[12])
            log_row(samples, round(time.monotonic() - start, 3), role, rss, cpu / ticks)
        memory = Path("/sys/fs/cgroup/memory.current")
        if memory.exists():
            log_row(samples, round(time.monotonic() - start, 3), "cgroup", int(memory.read_text()) // 1024, "-")

    observed = set()
    ip_group = "login" if scenario == "login-spike" and os.getenv("CALIBRATION") else "anonymous"
    verify_ips = (os.getenv("CLIENT_MODE") == "anonymous" or ip_group == "login") and "admission" in state["stores"]
    sample()
    with (directory.parent / "locks" / (directory.name + ".csv")).open("w") as locks, \
            (directory / "k6.log").open("w") as log:
        watcher = sample_locks(locks)
        try:
            private_summary = Path(os.environ["BENCHMARK_V3_STATE"]).with_suffix(".summary")
            cmd = [os.environ["K6_BIN"], "run", "--quiet", "--summary-export", private_summary,
                   "--out", f"json={directory}/raw.json.gz", HERE / "scenarios" / (scenario + ".js")]
            with sp.Popen(cmd, stdout=log, stderr=sp.STDOUT) as k6:
                roles["k6"] = k6.pid
                next_metrics = 2
                next_ips = 1 if ip_group == "login" else 2
                while k6.poll() is None:
                    sample()
                    elapsed = time.monotonic() - start
                    if os.getenv("CALIBRATION"):
                        from calibration_report import guard
                        reason = guard(directory, elapsed)
                        if reason:
                            (directory / "aborted.txt").write_text(reason)
                            stop(k6)
                            break
                    # Login keys can expire before the next five-second actuator sample.
                    if verify_ips and elapsed >= next_ips:
                        try:
                            keys = redis("admission", "--scan", "--pattern", f"*:{ip_group}:*")
                            observed.update(k.rsplit(":", 1)[-1] for k in keys.splitlines())
                        except (OSError, sp.SubprocessError) as error:
                            log_row(directory / "scan-errors.tsv", elapsed, type(error).__name__)
                        next_ips = elapsed + (1 if ip_group == "login" else 5)
                    if elapsed >= next_metrics:
                        try:
                            values = actuator(state)
                        except (OSError, ValueError) as error:
                            values = {"sampling_error": str(error)}
                        with (directory / "gauges.jsonl").open("a") as stream:
                            print(json.dumps(dict(elapsed=elapsed, metrics=values)), file=stream)
                        next_metrics = elapsed + 5
                    time.sleep(.5)
                del roles["k6"]
                sample()
                if verify_ips:
                    expected = {hashlib.sha256(ip.encode()).hexdigest()
                                for ip in os.environ["K6_LOCAL_IPS"].split(",")}
                    (directory / "anonymous.json").write_text(json.dumps(dict(
                        observed=len(observed & expected), unexpected=len(observed - expected))))
        finally:
            stop(watcher)
            if private_summary.exists():
                try:
                    publish_summary(private_summary, directory / "summary.json")
                finally:
                    private_summary.unlink()
    (directory / "database.json").write_text(json.dumps([before, db_counters()]))
    return k6.returncode


def db_counters():
    return output(DB, "psql", "-At", "-F,", "-c",
        "SELECT deadlocks,xact_commit,xact_rollback FROM pg_stat_database WHERE datname=current_database()")


def sample_locks(file):
    query = """SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS'),
        count(*) FILTER (WHERE wait_event_type='Lock'), count(*) FILTER (WHERE state='active')
        FROM pg_stat_activity WHERE datname=current_database() AND pid<>pg_backend_pid() \\watch 0.25"""
    proc = sp.Popen([Path(os.environ["BENCHMARK_PG_BIN_DIR"]) / "psql", "-X", "-w", "-At", "-F,",
                     "-h", "127.0.0.1", "-p", os.environ["BENCHMARK_DB_PORT"], "-U", "kronyka", "-d", "kronyka_benchmark"],
                    env=dict(os.environ, PGPASSWORD="kronyka_local", PGSSLMODE="disable"),
                    stdin=sp.PIPE, stdout=file, text=True)
    proc.stdin.write(query + "\n")
    proc.stdin.close()
    return proc

@contextmanager
def start(version, label, folder, state, manifest, *, flags=None):
    procs, stores = {}, {}
    calibration = version.startswith("calibration-")
    dual = version == "v2-dual" or version.startswith("v3") or calibration
    cache, limiter, bulkhead = flags if calibration else FLAGS.get(version, (False, False, False))
    legacy = version == "v0"
    pool = 5 if dual else 10
    ref = "v3" if calibration else version.split("-")[0]
    commit = manifest["jars"][ref]["commit"]
    app = ROOT / "jars" / (ref + ".jar")
    profile = "default" if legacy else "benchmark"
    env = dict(os.environ, APP_COMMIT=commit, APP_PROFILE=profile, SPRING_PROFILES_ACTIVE=profile,
        JDK_JAVA_OPTIONS="-Djdk.virtualThreadScheduler.parallelism=4",
        APP_SQL_LOGGING=str(legacy).lower(), SPRING_EXPOSED_SHOW_SQL=str(legacy).lower(),
        SPRING_EXPOSED_GENERATE_DDL=str(legacy).lower(), BENCHMARK_DB_POOL_SIZE=str(pool),
        APP_DB_POOL_SIZE="5x2" if dual else "10", BULKHEAD=str(bulkhead).lower(), LIMITER=str(limiter).lower(),
        HEALTH_URL="http://127.0.0.1:" + ("9092" if dual else "9091") + "/actuator/health")
    if calibration or version in FLAGS:
        env.update(KRONYKA_CACHE_DUTCHPRICE_ENABLED=str(cache).lower(), KRONYKA_CACHE_TERMINAL_ENABLED="false",
            KRONYKA_CACHE_DUTCHPRICE_HOST="127.0.0.1", KRONYKA_CACHE_DUTCHPRICE_PORT="16379",
            KRONYKA_CACHE_DUTCHPRICE_NAMESPACE=label, KRONYKA_CACHE_DUTCHPRICE_TTLSECONDS="600",
            KRONYKA_CACHE_DUTCHPRICE_JITTERSECONDS="60", KRONYKA_ADMISSION_NAMESPACE=label,
            KRONYKA_ADMISSION_ENABLED=env["LIMITER"], KRONYKA_ADMISSION_TRUSTEDPROXIES_0="127.0.0.1",
            KRONYKA_ADMISSION_HOST="127.0.0.1", KRONYKA_ADMISSION_PORT="16380",
            KRONYKA_AUTH_BCRYPTBULKHEAD_ENABLED=env["BULKHEAD"],
            KRONYKA_AUTH_BCRYPTBULKHEAD_WAITTIMEOUT="100ms", **tuning(ROOT))

    def launch(role, command, port, management=None):
        extra = {"SERVER_PORT": str(port), "MANAGEMENT_SERVER_PORT": str(management)} if management else {}
        with (folder / "console" / f"{label}-{role}.log").open("wb") as log:
            proc = sp.Popen(command, env={**env, **extra}, stdout=log, stderr=sp.STDOUT)
        procs[role] = proc
        log_row(folder / "apps.tsv", label, role, proc.pid, commit if management else "-", port,
                pool if management else "-", sp.list2cmdline(list(map(str, command))))
        return proc

    try:
        for role, enabled in (("cache", cache), ("admission", limiter)):
            if enabled:
                port, policy = STORES[role]
                proc = launch(role, [Path(env["REDIS_BIN_DIR"]) / "redis-server", "--bind", "127.0.0.1",
                    "--port", str(port), "--maxmemory", "64mb", "--maxmemory-policy", policy,
                    "--appendonly", "no", "--save", "", "--dir", state], port)
                wait_ready(proc, lambda: redis_stats(role, proc.pid), 10)
                stores[role] = proc.pid

        env["BENCHMARK_V3_STATE"] = str(state / f"{label}.json")
        jvm = ["-XX:+UseG1GC", "-Xms128m", "-Xmx512m"] if dual else ["-Xms256m", "-Xmx1024m"]
        nodes = [("app-a", 18081, 9092), ("app-b", 18082, 9093)] if dual else [("app", 18080, 9091)]
        for role, port, management in nodes:
            launch(role, [Path(env["JAVA_HOME"]) / "bin/java", *jvm, "-jar", app], port, management)
        for role, port, management in nodes:
            wait_ready(procs[role], lambda: get(f"http://127.0.0.1:{management}/actuator/health")["status"] == "UP")
        if dual:
            nginx = launch("nginx", [env["NGINX_BIN"], "-p", str(state) + "/", "-c", folder / "nginx.conf",
                                    "-e", "stderr", "-g", "daemon off;"], 18080)
            wait_ready(nginx, lambda: get(BASE + "/api/auctions?size=1")["code"] == 1000, 30)
        env["ACTOR_FILE"] = str(state / f"{label}.actors")
        Path(env["BENCHMARK_V3_STATE"]).write_text(json.dumps(dict(stores=stores,
            management=[] if legacy else [node[2] for node in nodes], roles={k: p.pid for k, p in procs.items()})))
        yield env, procs
    finally:
        for proc in reversed(list(procs.values())):
            stop(proc)
        if env.get("BENCHMARK_V3_STATE"):
            for suffix in (".jwt", ".actors", ".pool"):
                Path(env["BENCHMARK_V3_STATE"]).with_suffix(suffix).unlink(missing_ok=True)


def measure(folder, version, label, workload, env):
    name, scenario, params = workload
    run_id = f"{label}-{name}"
    directory = folder / run_id
    with (folder / "console" / f"{run_id}.log").open("w") as log:
        result = sp.run([HERE / "run_test.sh", scenario],
            env=dict(env, RUN_ID=run_id, **{k: str(v) for k, v in params.items()}), stdout=log, stderr=sp.STDOUT)
    before, after = ("-", "-")
    if (directory / "database.json").exists():
        before, after = json.loads((directory / "database.json").read_text())
    if (directory / "samples.tsv").exists():
        with (directory / "samples.tsv").open() as stream:
            samples = {}
            for row in csv.DictReader(stream, delimiter="\t"):
                samples.setdefault(row["role"], []).append(row)
        for role, rows in samples.items():
            if role == "cgroup":
                continue
            for phase, row in (("before", rows[0]), ("after", rows[-1])):
                log_row(folder / "resources.tsv", run_id, phase, role, row["rss_kb"], row["cpu_seconds"])
    log_row(folder / "runs.tsv", label, version, name, scenario, result.returncode, before, after)
    print(now(), run_id, "exit", result.returncode, flush=True)
    if result.returncode not in (0, 99):
        raise RuntimeError(f"Execution failed for {run_id}. Inspect console/{run_id}.log")
    return result.returncode


def redis_recovery(label, folder, env, procs, diagnostics=None):
    # Run outside timed workloads, against only the two disposable child processes.
    state = json.loads(Path(env["BENCHMARK_V3_STATE"]).read_text())
    route = BASE + "/api/auctions/00000000-0000-4000-8000-020000000001/price"
    events = []

    def request():
        before = time.monotonic()
        try:
            result = get(route)
            actual = (200, result["code"], result["result"]["current_price"])
        except HTTPError as failure:
            actual = (failure.code, json.load(failure)["code"], None)
        return dict(result=actual, seconds=time.monotonic() - before)

    def probe(role, phase, expected, count=1):
        with ThreadPoolExecutor(max_workers=count) as executor:
            results = list(executor.map(lambda _: request(), range(count)))
        events.extend(dict(role=role, phase=phase, **r) for r in results)
        (folder / f"{label}-redis-recovery.json").write_text(json.dumps(events, indent=2))
        if diagnostics is not None:
            path = diagnostics / f"{role}-{phase}.json"
            path.write_text(json.dumps(actuator(state, env)))
        if any(r["result"] != expected for r in results):
            raise RuntimeError(f"Redis probe failed: {role} {phase}")

    ok = (200, 1000, 2000)
    for role, pid in state["stores"].items():
        if pid != procs[role].pid:
            raise RuntimeError("Unexpected Redis process")
        redis_stats(role, pid)
        time.sleep(2)
        probe(role, "healthy", ok)
        if role == "cache":
            key = f"{label}:dutch-price-params:v1:" + route.split("/")[-2]
            if redis(role, "PEXPIRE", key, "100") != "1":
                raise RuntimeError("Price was not cached before expiration")
            time.sleep(.2)
            probe(role, "expired", ok, 8)
        outage = ok if role == "cache" else (503, 1011, None)
        if redis(role, "CLIENT", "PAUSE", "1500", "ALL") != "OK":
            raise RuntimeError("Redis pause failed")
        probe(role, "timeout", outage, 8)
        time.sleep(2)
        probe(role, "resumed", ok)
        original = procs[role]
        stop(original)
        probe(role, "disconnected", outage, 8)
        with (folder / "console" / f"{label}-{role}.log").open("ab") as log:
            new = sp.Popen(original.args, stdout=log, stderr=sp.STDOUT)
        procs[role] = new
        wait_ready(new, lambda: redis_stats(role, new.pid), 10)
        deadline = time.monotonic() + 12
        while request()["result"] != ok:
            if time.monotonic() >= deadline:
                raise RuntimeError(f"Recovery deadline exceeded: {role}")
            time.sleep(.5)
        probe(role, "recovered", ok, 8)


def reports(folder):
    runs = sorted(f.parent for f in folder.glob("r*/raw.json.gz"))
    if not runs:
        raise RuntimeError("No raw k6 output")
    with (folder / "endpoint-latency.csv").open("w") as latency, (folder / "run-counters.txt").open("w") as counters:
        sp.run([sys.executable, HERE / "profile/summary.py", "--c06", folder, *runs],
               stdout=latency, stderr=counters, check=True)
    with (folder / "c06-kaggle-benchmark.txt").open("w") as report:
        sp.run([sys.executable, HERE / "profile/compare_versions.py", folder], stdout=report, check=True)


def archive(folder, work):
    for raw in (False, True):
        name = folder.name + ("-raw" if raw else "") + ".tar.gz"
        with tarfile.open(work / name, "w:gz", compresslevel=1) as bundle:
            for path in sorted(folder.rglob("*")):
                if path.is_file() and (path.name == "raw.json.gz") == raw:
                    bundle.add(path, arcname=path.relative_to(folder))
        print(name, (work / name).stat().st_size, flush=True)


def configure(folder, state, manifest, quick):
    for key in ("CALIBRATION", "K6_LOCAL_IPS", "CLIENT_MODE", "BENCHMARK_ACTORS", "CACHE_STATE", "FIXTURE_COUNT", "BACKLOG",
                "MAX_VUS", "VUS", "ARRIVAL_RATE", "LOAD_MODEL", "RAMP", "DATASET_SIZE", "WORK_SECONDS",
                "LOGIN_RATE", "LOGIN_VUS", "SPIKE_WARMUP", "RACE_BUYERS", "COMMIT_WINDOW_MS", "REVEAL_WINDOW_MS", "SETTLEMENT_WAIT_MS"):
        os.environ.pop(key, None)
    for child in ("console", "locks"):
        (folder / child).mkdir(exist_ok=True)
    shutil.copyfile(ROOT / "inputs.json", folder / "inputs.json")
    shutil.copyfile(ROOT / "deploy/v3/phase5.env", folder / "phase5.env")
    (folder / "nginx.conf").write_text(nginx_config(state))
    os.environ.update(BENCHMARK_DB_BACKEND="native", BENCHMARK_DB_PORT="55432",
        BENCHMARK_DB_DIR=str(state / "pgdata"), BASE_URL=BASE, C06="1", OUTPUT_DIR=str(folder),
        TOOLING_COMMIT=manifest["jars"]["v3"]["commit"], TOOLING_SHA256=sha(ROOT / "inputs.json"),
        SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:55432/kronyka_benchmark",
        SPRING_DATASOURCE_USERNAME="kronyka", SPRING_DATASOURCE_PASSWORD="kronyka_local",
        JWT_SECRET=secrets.token_hex(32), SERVER_ADDRESS="127.0.0.1", MANAGEMENT_SERVER_ADDRESS="127.0.0.1",
        KRONYKA_AUCTION_SETTLEMENT_ENABLED="true", KRONYKA_AUCTION_SETTLEMENT_FIXED_DELAY_MS="5000",
        KRONYKA_AUCTION_SETTLEMENT_BATCH_SIZE="50", APP_SETTLEMENT_BATCH_SIZE="50", APP_SETTLEMENT_DELAY_MS="5000",
        HOT_PERCENT="80", REQUEST_TIMEOUT="10s", WARMUP_SECONDS="10" if quick else "30", DURATION="20s" if quick else "60s")


def main():
    suite = os.getenv("BENCHMARK_SUITE", "full")
    if suite not in ("quick", "full"):
        raise ValueError(suite)
    quick = suite == "quick"
    rounds = 1 if quick else 3
    versions = os.getenv("BENCHMARK_VERSIONS", " ".join((*VERSIONS, "v3-limiter", "v3-bulkhead"))).split()
    if not versions or len(versions) != len(set(versions)) or set(versions) - set(VERSIONS) - set(FLAGS):
        raise ValueError(versions)
    manifest = validate(ROOT)
    work = Path(os.getenv("KAGGLE_WORK_DIR", "/kaggle/working")).resolve()
    state = Path(tempfile.mkdtemp(prefix="kronyka-c06-", dir="/tmp"))
    state.chmod(0o755)
    folder = Path(tempfile.mkdtemp(prefix="kronyka-c06-results.", dir=work))
    print("Checkpoint directory", folder, flush=True)
    configure(folder, state, manifest, quick)
    log_row(folder / "runs.tsv", "label", "version", "workload", "scenario", "exit_code",
            "db_before(deadlocks,commits,rollbacks)", "db_after")
    log_row(folder / "apps.tsv", "label", "role", "pid", "commit", "port", "pool", "command")
    log_row(folder / "resources.tsv", "run", "phase", "role", "rss_kb", "cpu_seconds")
    session = folder / "session.txt"
    cases = {v: list(matrix(v, quick)) for v in versions}
    expected = sum(map(len, cases.values())) * rounds
    plan = {v: [name for name, _, _ in cases[v]] for v in versions}
    (folder / "plan.json").write_text(json.dumps(plan, indent=2))
    with session.open("w") as info:
        for name, value in tuning(ROOT).items():
            print(f"{name}={value}", file=info)
        for key, val in dict(protocol=3, suite=suite, rounds=rounds, versions=" ".join(versions), started_at=now(),
                expected_runs=expected, nproc=output("nproc"), single_jvm="-Xms256m -Xmx1024m", single_pool=10,
                dual_jvm="-XX:+UseG1GC -Xms128m -Xmx512m", dual_pool=5, settlement_workers="one per JVM",
                redis=output(Path(os.environ["REDIS_BIN_DIR"]) / "redis-server", "--version"),
                warmup_seconds=os.environ["WARMUP_SECONDS"], duration=os.environ["DURATION"], tz="UTC").items():
            print(f"{key}={val}", file=info)
        for k, jar in manifest["jars"].items():
            print(f"{k}_commit={jar['commit']}", file=info)
        for limit in ("cpu", "memory"):
            path = Path("/sys/fs/cgroup") / (limit + ".max")
            print(limit + "_limit=" + (path.read_text().strip() if path.exists() else "unknown"), file=info)
        for cmd in (["lscpu"], ["free", "-m"], [os.environ["NGINX_BIN"], "-v"]):
            sp.run(cmd, stdout=info, stderr=sp.STDOUT, check=True)
    failures = 0
    complete = False
    try:
        with (folder / "database.log").open("w") as log:
            sp.run([DB, "start"], stdout=log, stderr=sp.STDOUT, check=True)
            upgraded = False
            for r in range(rounds):
                for v in versions[r % len(versions):] + versions[:r % len(versions)]:
                    label = f"r{r+1}-{v}"
                    print(now(), label, flush=True)
                    if upgraded != (v != "v0"):
                        sp.run([DB, "rollback" if upgraded else "upgrade"], stdout=log, stderr=sp.STDOUT, check=True)
                        upgraded = not upgraded
                    with start(v, label, folder, state, manifest) as (env, procs):
                        for workload in cases[v]:
                            print(now(), label, workload[0], "starting", flush=True)
                            measure(folder, v, label, workload, env)
                            print("Recorded", len((folder / "runs.tsv").read_text().splitlines()) - 1,
                                  "of", expected, flush=True)
                        if v == "v3-final":
                            try:
                                redis_recovery(label, folder, env, procs)
                            except (OSError, ValueError, RuntimeError, sp.SubprocessError) as exc:
                                failures += 1
                                log_row(folder / "events.log", label, "Redis recovery failed", str(exc))
        reports(folder)
        complete = failures == 0
    except Exception:
        failures += 1
        raise
    finally:
        if (state / "pgdata/.kronyka-disposable-benchmark").exists():
            sp.run([DB, "stop"], timeout=60)
            shutil.copyfile(state / "pgdata/server.log", folder / "postgres-server.log")
        with session.open("a") as info:
            print(f"failed_runs={failures}\nfinished_at={now()}\nscript_exit_code={int(not complete)}", file=info)
        archive(folder, work)
    if not complete:
        raise RuntimeError(f"{failures} execution errors, inspect runs.tsv")


if __name__ == "__main__":
    if sys.argv[1:2] == ["timed"]:
        sys.exit(timed(Path(sys.argv[2]), sys.argv[3]))
    if sys.argv[1:2] == ["snapshot"]:
        snapshot(sys.argv[2], Path(sys.argv[3]))
    else:
        main()
