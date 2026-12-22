"""Render the local five-mode comparison only from complete, matched k6 runs."""
import argparse
import json
from pathlib import Path
from statistics import median

from lab import APPS, LOGIN_BURST, LOGIN_REFILL, MODES, require

AUTH = "kronyka.admission?tag=group:auth&tag=result:"


def count(row, metric):
    return sum(node.get(metric, {}).get("COUNT", 0) for node in row["counters"])


def price(row, event):
    return count(row, "kronyka.dutch.price.cache?tag=event:" + event)


def quota_matches(row, limiter):
    if len(row["counters"]) != len(APPS):
        return False
    if any(row[k] < 0 for k in ("login_ok", "limited", "busy")):
        return False
    allowed = count(row, AUTH + "allowed")
    limited = count(row, AUTH + "limited")
    if count(row, AUTH + "unavailable") or limited != row["limited"]:
        return False
    if not limiter:
        return allowed == limited == 0
    if any(AUTH + "allowed" not in node for node in row["counters"]):
        return False
    elapsed = row.get("login_elapsed_ms")
    if not elapsed or not 0 < elapsed <= (row["seconds"] + 6) * 1000:
        return False
    # One source IP, with one token of tolerance for millisecond rounding.
    # Every BCrypt rejection consumes a token. Actuator includes all three phases.
    admitted = row["login_ok"] + row["busy"]
    ceiling = LOGIN_BURST + int(LOGIN_REFILL * elapsed / 1000) + 1
    return (0 < admitted <= ceiling and row.get("warm_login_ok", 0) > 0
            and allowed == admitted + row["warm_login_ok"] + row["recovered"])


def valid_trial(row, mode):
    seconds = row["seconds"]
    cache, limiter, bulkhead = MODES[mode]
    return (row["exit"] == 0
            and row["dropped_iterations"] == row["timeouts"] == row["unexpected"] == 0
            and not row.get("diagnostics")
            and row["node_a"] > 0 and row["node_b"] > 0
            and row["node_a"] + row["node_b"] == row["auction_ok"]
            and row["auction_ok"] >= 10 * seconds and row["goodput"] == row["auction_ok"] / seconds
            and row["login_ok"] + row["limited"] + row["busy"] >= row["rate"] * seconds
            and row["recovered"] >= 16 and row["auctionSelects"] > 0
            and (price(row, "hit") > 0) == cache
            and (bulkhead or row["busy"] == 0)
            and count(row, "kronyka.auth.bcrypt.rejected") == row["busy"]
            and all(node.get("hikaricp.connections.timeout", {}).get("COUNT") == 0 for node in row["counters"])
            and quota_matches(row, limiter))


def validate(row):
    mode = row["label"].split("-")[0]
    return row["valid"] and row["seconds"] >= 60 and mode in MODES and valid_trial(row, mode)


def render(data):
    runs = data["runs"]
    require(len({row["label"] for row in runs}) == len(runs), "Duplicate run")
    require(len({(row["seconds"], row["rate"]) for row in runs}) == 1, "Inconsistent workload")
    groups = {}
    excluded = []
    for row in runs:
        mode = row["label"].split("-")[0]
        require(mode in MODES, "Unknown mode")
        if not validate(row):
            require(not row["valid"], "Invalid evidence marked valid: " + row["label"])
            excluded.append(row)
            continue
        groups.setdefault(mode, []).append(row)
    for mode in MODES:
        require(len(groups.get(mode, [])) == 3, "Expected three valid trials in " + mode)

    def spread(rows, value, precision=2):
        v = list(map(value, rows))
        return f"{median(v):.{precision}f} [{min(v):.{precision}f}–{max(v):.{precision}f}]"

    lines = ["# Local five-mode comparison", "",
             f"Image `{data['image']}`. JAR SHA-256 `{data['jarSha256']}`.", "",
             f"Each of three valid repetitions per mode requests {runs[0]['rate']} logins/s "
             f"and 10 auction reads/s for {runs[0]['seconds']} seconds. "
             "Cells show the median [minimum–maximum] of run values. Latency is for accepted auction reads.", "",
             "| Mode | Reads/s | P50 ms | P95 ms | P99 ms | Login OK | 429/1010 | 503/1009 |",
             "|---|---:|---:|---:|---:|---:|---:|---:|"]
    for mode in MODES:
        rows = groups[mode]
        cells = [mode, spread(rows, lambda r: r["goodput"])]
        cells.extend(spread(rows, lambda r: r["latency"][k]) for k in ("med", "p(95)", "p(99)"))
        cells.extend(spread(rows, lambda r: r[k], 0) for k in ("login_ok", "limited", "busy"))
        lines.append("| " + " | ".join(cells) + " |")
    lines += ["", "The following counters cover the whole trial including warm-up and recovery. SQL includes "
              "worker scans and multiple statements per page. Cache counters are Redis lookups. "
              "DB loads count requests for price terms. End memory is a cgroup snapshot.", "",
              "| Mode | Auction SELECTs | Price loads | Hits | Misses | App CPU cores | Redis CPU cores | DB CPU cores | Proxy CPU cores | Total service MiB |",
              "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|"]
    for mode in MODES:
        rows = groups[mode]
        cells = [mode, spread(rows, lambda r: r["auctionSelects"], 0)]
        cells.extend(spread(rows, lambda r: price(r, k), 0) for k in ("db_load", "hit", "miss"))
        for names in (("app", "app-2"), ("redis", "admission-redis"), ("postgres",), ("nginx",)):
            cells.append(spread(rows, lambda r: sum(r["resources"][n]["cores"] for n in names), 3))
        cells.append(spread(rows, lambda r: sum(v["endBytes"] for v in r["resources"].values()) / 2**20, 0))
        lines.append("| " + " | ".join(cells) + " |")

    lines += ["", "Maxima across the three runs and both processes. Gauges and locks are sampled. "
              "An empty queue between samples can hide short waits. Timer maxima may roll across repetitions.", "",
              "| Mode | Active DB | Pending DB | Waiting locks | Active BCrypt | Waiting BCrypt | Wait ms | Execution ms |",
              "|---|---:|---:|---:|---:|---:|---:|---:|"]
    for mode in MODES:
        cells = [mode]
        for key in ("hikaricp.connections.active.VALUE", "hikaricp.connections.pending.VALUE", "waitingLocks",
                    "kronyka.auth.bcrypt.active.VALUE", "kronyka.auth.bcrypt.waiting.VALUE",
                    "kronyka.auth.bcrypt.wait.MAX", "kronyka.auth.bcrypt.execution.MAX"):
            values = [r["observations"][key] for r in groups[mode] if key in r["observations"]]
            cells.append("n/a" if not values else
                         f"{max(values)*1000:.2f}" if key.endswith(".MAX") else str(int(max(values))))
        lines.append("| " + " | ".join(cells) + " |")
    lines += ["", "Every included run has zero unexpected responses, timeouts, dropped iterations "
              "and pool timeouts. Both peers receive traffic and recovery admits at least 16 logins.",
              f"With admission enabled, the single-IP budget allows a burst of {LOGIN_BURST} and "
              f"refills at {LOGIN_REFILL}/s. The spike includes BCrypt refusals in its token count. "
              "The bound uses time through the last response and one token for rounding. "
              "Both JVMs' total auth counters reconcile with k6 across all phases.", ""]
    for label, value in (("P95", lambda r: r["latency"]["p(95)"]),
                         ("auction SELECTs", lambda r: r["auctionSelects"])):
        change = median(map(value, groups["cache"])) / median(map(value, groups["direct"])) - 1
        lines.append(f"* Cache-only change in median {label} versus direct reads was {change:+.1%}.")
    for row in excluded:
        lines.append(f"* Excluded {row['label']} with k6 exit {row['exit']}. "
                     f"Dropped iterations = {row['dropped_iterations']}, timeouts = {row['timeouts']}, "
                     f"unexpected outcomes including timeouts = {row['unexpected']}.")
        for entry in row.get("diagnostics", []):
            lines.append(f"  * {entry['scenario']} / {entry['endpoint']} / {entry['replica']} "
                         f"returned {entry['status']}/{entry['code']} {entry['count']} time(s).")
    return "\n".join(lines) + "\n"


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("measurements", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    output = render(json.loads(args.measurements.read_text(encoding="utf8")))
    args.output.write_text(output, encoding="utf8")
