"""Compare the versions in one B06 or C06 archive.

Usage: python3 compare_versions.py EXTRACTED_RESULTS_DIR

Reads endpoint-latency.csv, runs.tsv, resources.tsv, the per-run summary.json and manifest.txt,
and locks/*.csv. Prints, per workload and version, the median of the three run-level values with
the min-max spread: exit codes and error counters, work-phase P50/P95/P99, completed business
operations per second, per-endpoint P95/P99, Vickrey settlement lag, deadlocks, rollbacks,
lock waiters and CPU seconds per process.
"""
import csv, json, os, statistics, sys
from collections import defaultdict

root = sys.argv[1]
VERS = ["v1", "v2-single", "v2-dual"]
ROUNDS = range(1, 4)
WL = ["smoke", "read-heavy", "mixed-vus-20", "mixed-vus-100", "mixed-vus-500", "mixed-vus-1000",
      "mixed-spike", "mixed-arrival", "write-heavy-vus-100", "dutch-race", "vickrey-backlog"]
if os.path.isfile(os.path.join(root, "inputs.json")):
    from c06_report import report
    report(root)
    sys.exit(0)

def split(run):
    r, rest = run.split("-", 1)
    for v in sorted(VERS, key=len, reverse=True):
        if rest.startswith(v + "-"):
            return int(r[1:]), v, rest[len(v) + 1:]
    raise ValueError(run)

lat = defaultdict(dict)  # (v,wl) -> {(phase,endpoint): [(round,p50,p95,p99,n)]}
with open(os.path.join(root, "endpoint-latency.csv"), encoding="utf-8") as f:
    for row in csv.DictReader(f):
        rnd, v, wl = split(row["run"])
        lat[(v, wl)].setdefault((row["phase"], row["endpoint"]), []).append(
            (rnd, float(row["p50_ms"]), float(row["p95_ms"]), float(row["p99_ms"]), int(row["samples"])))

summ, exits, dead, locks = {}, {}, {}, {}
for d in sorted(os.listdir(root)):
    p = os.path.join(root, d, "summary.json")
    if not (d.startswith("r") and os.path.isfile(p)):
        continue
    rnd, v, wl = split(d)
    m = json.load(open(p, encoding="utf-8"))["metrics"]
    g = lambda k, f="count": (m.get(k, {}).get("values", m.get(k, {})) or {}).get(f, 0)
    summ[(v, wl, rnd)] = dict(done=g("business_completed"), started=g("business_started"),
        rate=g("business_completed", "rate"), timeouts=g("request_timeouts"), s5xx=g("server_errors"),
        u4xx=g("unexpected_4xx"), missing=g("missing_prerequisites"), dropped=g("dropped_iterations"),
        e4xx=g("expected_4xx"))
    man = open(os.path.join(root, d, "manifest.txt"), encoding="utf-8").read()
    exits[(v, wl, rnd)] = [l.split("=", 1)[1] for l in man.splitlines() if l.startswith("exit_code=")][0]
    lf = os.path.join(root, "locks", d + ".csv")
    if os.path.isfile(lf):
        w = [int(x.split(",")[1]) for x in open(lf, encoding="utf-8") if x.count(",") == 2]
        locks[(v, wl, rnd)] = (max(w) if w else 0, sum(1 for x in w if x > 0), len(w))

with open(os.path.join(root, "runs.tsv"), encoding="utf-8") as f:
    for row in csv.reader(f, delimiter="\t"):
        if row[0] == "label":
            continue
        rnd = int(row[0].split("-")[0][1:])
        b, a = [list(map(int, x.split(","))) for x in (row[5], row[6])]
        dead[(row[1], row[3] if row[2] == row[3] else row[2], rnd)] = (a[0] - b[0], a[2] - b[2])

def med(xs):
    return statistics.median(xs) if xs else float("nan")

def fmt(xs, nd=1):
    xs = sorted(xs)
    if not xs:
        return "-"
    return f"{med(xs):.{nd}f} ({xs[0]:.{nd}f}-{xs[-1]:.{nd}f})"

print("## exit codes and errors per run (round:exit)")
for wl in WL:
    for v in VERS:
        cells = []
        for r in ROUNDS:
            s = summ.get((v, wl, r))
            if not s:
                cells.append(f"r{r}:missing")
                continue
            bad = {k: int(s[k]) for k in ("timeouts", "s5xx", "u4xx", "missing", "dropped") if s[k]}
            cells.append(f"r{r}:{exits[(v, wl, r)]}" + (f" {bad}" if bad else "") +
                         f" done/started={int(s['done'])}/{int(s['started'])}")
        print(f"{wl:22} {v:10} " + " | ".join(cells))

print("\n## work,all latency: median of the three run percentiles (min-max), ms; throughput completed/s")
print(f"{'workload':22} {'version':10} {'P50':>24} {'P95':>26} {'P99':>26} {'ops/s':>22}")
for wl in WL:
    for v in VERS:
        rows = lat[(v, wl)].get(("work", "all"), [])
        rates = [summ[(v, wl, r)]["rate"] for r in ROUNDS if (v, wl, r) in summ]
        print(f"{wl:22} {v:10} {fmt([x[1] for x in rows]):>24} {fmt([x[2] for x in rows]):>26} "
              f"{fmt([x[3] for x in rows]):>26} {fmt(rates):>22}")

print("\n## per-endpoint P95 / P99 medians (ms) for mixed and write workloads")
for wl in ["mixed-vus-100", "mixed-vus-1000", "write-heavy-vus-100", "mixed-arrival"]:
    eps = sorted({k for v in VERS for k in lat[(v, wl)] if k[0] == "work" and k[1] != "all"})
    for ph, ep in eps:
        cells = []
        for v in VERS:
            rows = lat[(v, wl)].get((ph, ep), [])
            cells.append(f"{v}: p95 {med([x[2] for x in rows]):8.1f} p99 {med([x[3] for x in rows]):8.1f}")
        print(f"{wl:20} {ep:16} " + " | ".join(cells))

print("\n## settlement lag (verify,settlement_lag) for vickrey-backlog, ms")
for v in VERS:
    rows = lat[(v, "vickrey-backlog")].get(("verify", "settlement_lag"), [])
    print(f"{v:10} p50 {fmt([x[1] for x in rows], 0)}  p95 {fmt([x[2] for x in rows], 0)}  "
          f"p99 {fmt([x[3] for x in rows], 0)}  samples {[x[4] for x in rows]}")

print("\n## deadlocks / rollbacks (db delta) and lock waiters (max, samples>0 / total)")
for wl in ["mixed-vus-1000", "mixed-spike", "write-heavy-vus-100", "dutch-race", "vickrey-backlog"]:
    for v in VERS:
        dl = [dead.get((v, wl, r)) for r in ROUNDS]
        lk = [locks.get((v, wl, r)) for r in ROUNDS]
        print(f"{wl:22} {v:10} deadlocks/rollbacks {dl}  locks {lk}")
cpu_before, cpu = {}, defaultdict(dict)
with open(os.path.join(root, "resources.tsv"), encoding="utf-8") as f:
    for row in csv.DictReader(f, delimiter="\t"):
        k = (row["run"], row["role"])
        if row["phase"] == "before":
            cpu_before[k] = int(row["cpu_seconds"])
        elif k in cpu_before:
            cpu[row["run"]][row["role"]] = int(row["cpu_seconds"]) - cpu_before[k]
print("\n## CPU seconds per process during the run (median of three)")
for wl in ["mixed-vus-20", "mixed-vus-100", "mixed-vus-1000", "write-heavy-vus-100"]:
    for v in VERS:
        rows = [cpu.get(f"r{r}-{v}-{wl}", {}) for r in ROUNDS]
        roles = sorted({k for x in rows for k in x})
        print(f"{wl:22} {v:10} " + ", ".join(f"{ro} {med([x.get(ro, 0) for x in rows]):g}" for ro in roles))
print("\ntotal deadlocks across all runs:", sum(x[0] for x in dead.values()), "runs:", len(dead))
