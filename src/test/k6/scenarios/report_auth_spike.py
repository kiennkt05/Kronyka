"""Summarize one completed six-run C05 comparison."""
import json
import statistics
import sys
from pathlib import Path


def report(folder):
    folder = Path(folder)
    manifest = json.loads((folder / "manifest.json").read_text(encoding="utf-8"))
    runs = {run["id"]: json.loads((folder / (run["id"] + ".json")).read_text(encoding="utf-8"))
            for run in manifest["runs"]}
    output = ["# C05 single-replica login spike", "",
              f"Run started at {manifest['startedUtc']} (UTC). Application commit `{manifest['commit'][:12]}`.",
              "", "The same four accounts and four Dutch auctions were reused. Auction reads ran at 10/s throughout the full "
              "profile. Login arrivals rose from 2/s to 20/s during the spike and returned to 2/s for recovery. "
              "Each reported phase lasted 60 seconds after a 30-second warm-up. The application was recreated for each run.",
              "", "## Results by phase", "",
              "Each cell shows the median [minimum, maximum] of three run-level measurements. "
              "Goodput counts successful price reads per second. Latencies are in milliseconds.",
              "", "| Phase | Bulkhead | Auction goodput | Auction P95 | Auction P99 | Login successes | Login 503/1009 | Dropped GETs | Dropped logins |",
              "|---|---|---:|---:|---:|---:|---:|---:|---:|"]

    def fmt(value):
        return f"{value:.2f}".rstrip("0").rstrip(".")

    for phase in ("baseline", "spike", "recovery"):
        for mode in ("off", "on"):
            rows = [next(r for r in runs[f"pair{i}-{mode}"]["rows"] if r["phase"] == phase) for i in range(1, 4)]
            cells = [phase, mode]
            for metric in ("goodput", "auctionP95", "auctionP99", "loginOk", "authBusy", "auctionDropped", "loginDropped"):
                values = [row.get(metric) for row in rows]
                if None in values:
                    cells.append("insufficient samples")
                else:
                    cells.append(f"{fmt(statistics.median(values))} [{fmt(min(values))}, {fmt(max(values))}]")
            output.append("| " + " | ".join(cells) + " |")

    output += ["", "## Run integrity", "",
               "| Run | k6 exit | Unexpected responses | Timeouts | Dropped GETs | Dropped logins |",
               "|---|---:|---:|---:|---:|---:|"]
    for run in manifest["runs"]:
        rows = runs[run["id"]]["rows"]
        totals = [sum(row[k] for row in rows) for k in ("unexpected", "timeouts", "auctionDropped", "loginDropped")]
        output.append("| " + " | ".join(map(str, [run["id"], run["exitCode"], *totals])) + " |")
    output += ["", "## Spike comparison by pair", "",
               "Each delta is enabled minus disabled. A pair qualifies for the matched comparison only "
               "when both runs passed all thresholds.", "",
               "| Pair | Both runs passed | Goodput delta (GET/s) | P95 delta (ms) | P99 delta (ms) | Login 503/1009 off / on |",
               "|---|---|---:|---:|---:|---:|"]
    exits = {run["id"]: run["exitCode"] for run in manifest["runs"]}
    for i in range(1, 4):
        ids = [f"pair{i}-{mode}" for mode in ("off", "on")]
        off, on = [next(r for r in runs[run]["rows"] if r["phase"] == "spike") for run in ids]
        cells = [str(i), "yes" if all(exits[run] == 0 for run in ids) else "no"]
        for metric in ("goodput", "auctionP95", "auctionP99"):
            cells.append(fmt(on[metric] - off[metric]) if all(r.get(metric) is not None for r in (off, on)) else "insufficient samples")
        cells.append(f"{off['authBusy']} / {on['authBusy']}")
        output.append("| " + " | ".join(cells) + " |")
    output += ["", "The integrity table includes warm-up. A nonzero exit or dropped arrivals flags a run for review. "
               "Login capacity rejections are counted separately. Goodput can differ slightly from the target "
               "at phase boundaries because it uses the actual completed request count.", "",
               "The [measurement bundle](measurements.json) contains every phase, both accepted-request latency "
               "distributions' P95/P99, sample counts, application flags, resource limits and immutable image identifiers."]
    (folder / "RESULTS.md").write_text("\n".join(output) + "\n", encoding="utf-8")
    (folder / "measurements.json").write_text(json.dumps({"manifest": manifest, "runs": runs}, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    report(sys.argv[1])
