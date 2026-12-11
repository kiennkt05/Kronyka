"""B05 report helper for deploy/scale-test (standard library only).

  python b05_report.py dutch <k6-log> <db-rows>    checks each Dutch trial against the stored auction
  python b05_report.py failover <k6-log> <events>  error rate, goodput and latency around an outage

Exit status 1 when a check fails.
"""
import json
import sys


def json_lines(path, key):
    with open(path, encoding="utf-8", errors="replace") as source:
        for line in source:
            line = line.strip()
            if line.startswith("{") and key in line:
                yield json.loads(line)


def percentile(sorted_values, p):
    if not sorted_values:
        return None
    index = min(len(sorted_values) - 1, max(0, -(-p * len(sorted_values) // 100) - 1))
    return sorted_values[int(index)]


def dutch(log_path, rows_path):
    stored = {}
    with open(rows_path, encoding="utf-8") as rows:
        for row in rows:
            parts = row.strip().split("|")
            if len(parts) == 6:
                auction, status, winner, price, version, sold_writes = parts
                stored[auction] = dict(status=status, winner=winner, price=price, version=version, sold_writes=sold_writes)
    ok = True
    trials = list(json_lines(log_path, '"trial"'))
    if not trials:
        print("FAIL: no trial result in the k6 output")
        return False
    for trial in trials:
        buyers = trial["buyers"]
        statuses = trial["statuses"]
        db = stored.get(trial["auction"], {})
        winners = trial["winners"]
        winner = winners[0] if len(winners) == 1 else {}
        checks = {
            "one 200": statuses.get("200") == 1,
            "others 409": statuses.get("409") == buyers - 1,
            "stored SOLD": db.get("status") == "SOLD",
            "stored winner = 200 response": db.get("winner") == winner.get("buyer") == winner.get("winner_id"),
            "stored price = response": db.get("price") == str(winner.get("final_price")),
            "version 1": db.get("version") == "1",
            "one committed SOLD write": db.get("sold_writes") == "1",
        }
        failed = [name for name, passed in checks.items() if not passed]
        ok &= not failed
        print(
            f"trial {trial['trial']}: buyers={buyers} statuses={statuses} instances={trial['upstreams']} "
            f"wall={trial['wall_ms']}ms p50={trial['p50_ms']} p95={trial['p95_ms']} p99={trial['p99_ms']} "
            f"max={trial['max_ms']}ms | stored status={db.get('status')} price={db.get('price')} "
            f"version={db.get('version')} sold_writes={db.get('sold_writes')} | "
            + ("PASS" if not failed else "FAIL: " + ", ".join(failed))
        )
    return ok


def failover(log_path, events_path):
    with open(events_path, encoding="utf-8") as source:
        events = dict(line.strip().split("=", 1) for line in source if "=" in line)
    down, up, healthy = int(events["t_down"]), int(events["t_up"]), int(events["t_healthy"])
    killed = events["instance_after"]
    requests = sorted(json_lines(log_path, '"t"'), key=lambda r: r["t"])
    if not requests:
        print("FAIL: no request in the k6 output")
        return False
    start, end = requests[0]["t"], requests[-1]["t"]
    windows = [("before", start, down), ("instance down", down, healthy), ("after recovery", healthy, end + 1)]
    served_while_down = 0
    print(f"service={events['service']} mode={events['mode']} rate={events['rate']}/s "
          f"down_at={(down - start) / 1000:.1f}s start_at={(up - start) / 1000:.1f}s healthy_at={(healthy - start) / 1000:.1f}s")
    for name, lo, hi in windows:
        chosen = [r for r in requests if lo <= r["t"] < hi]
        seconds = max((hi - lo) / 1000, 0.001)
        good = [r for r in chosen if 200 <= r["s"] < 300]
        bad = [r for r in chosen if not 200 <= r["s"] < 300]
        by_status = {}
        for r in bad:
            key = f"{r['k']}:{r['s']}"
            by_status[key] = by_status.get(key, 0) + 1
        latencies = sorted(r["d"] for r in good)
        instances = {}
        for r in chosen:
            instances[r["u"] or "none"] = instances.get(r["u"] or "none", 0) + 1
        rate = 100 * len(bad) / len(chosen) if chosen else 0
        if name == "instance down":
            served_while_down = len(good)
        print(f"  {name:15} {seconds:5.1f}s requests={len(chosen)} ok={len(good)} errors={len(bad)} "
              f"({rate:.2f}%) goodput={len(good) / seconds:.1f}/s p95={percentile(latencies, 95)}ms "
              f"p99={percentile(latencies, 99)}ms errors_by_kind={by_status} instances={instances}")
    errors_after_down = [r for r in requests if r["t"] >= down and not 200 <= r["s"] < 300]
    last_error = (errors_after_down[-1]["t"] - down) if errors_after_down else None
    served_again = [r for r in requests if r["t"] >= up and r["u"] == killed and 200 <= r["s"] < 300]
    back = (served_again[0]["t"] - up) if served_again else None
    print(f"  last error {last_error} ms after the outage began; restarted instance healthy {healthy - up} ms "
          f"and serving {back} ms after its start command")
    # Pass: the other instance served while one was down, and the restarted one serves again.
    return served_while_down > 0 and back is not None


if __name__ == "__main__":
    mode, *paths = sys.argv[1:]
    passed = {"dutch": dutch, "failover": failover}[mode](*paths)
    sys.exit(0 if passed else 1)
