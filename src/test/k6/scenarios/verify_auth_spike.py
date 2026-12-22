"""Validate original measurements, a replacement pair and isolated saturation runs."""
import argparse
import hashlib
import json
import statistics
from pathlib import Path

HERE = Path(__file__).resolve().parent


def load(folder):
    manifest = json.loads((folder / "manifest.json").read_text())
    return {"manifest": manifest, "runs": {
        run["id"]: json.loads((folder / (run["id"] + ".json")).read_text()) for run in manifest["runs"]
    }}


def verify(bundle, name, mode, rate):
    run, = [row for row in bundle["manifest"]["runs"] if row["id"] == name]
    data = bundle["runs"][name]
    flags = set(run["settings"])
    expected = {"KRONYKA_AUTH_BCRYPTBULKHEAD_ENABLED=" + mode, "KRONYKA_CACHE_DUTCHPRICE_ENABLED=false",
                "KRONYKA_AUTH_BCRYPTBULKHEAD_MAXCONCURRENT=2", "KRONYKA_AUTH_BCRYPTBULKHEAD_WAITTIMEOUT=100ms"}
    if not expected <= flags or run["exitCode"] != 0:
        raise ValueError(f"Invalid settings or exit for {name}")
    if (data["profile"], data["readRate"], data["loginRate"], data["spikeRate"]) != ("full", 10, 2, rate):
        raise ValueError(f"Unexpected workload for {name}")
    rows = data["rows"]
    if [(r["phase"], r["seconds"]) for r in rows] != [
        ("warmup", 30), ("baseline", 60), ("spike", 60), ("recovery", 60)
    ]:
        raise ValueError(f"Unexpected phases for {name}")
    for row in rows:
        if any(row[key] for key in ("unexpected", "timeouts", "auctionDropped", "loginDropped")):
            raise ValueError(f"Failed integrity for {name}")
        target = rate if row["phase"] == "spike" else 2
        if row["auctionOk"] < 10 * row["seconds"] - 1 or row["loginOk"] + row["authBusy"] < target * row["seconds"] - 1:
            raise ValueError(f"Missing arrivals for {name}")
        if not row["loginOk"] or (row["phase"] != "spike" and row["authBusy"]):
            raise ValueError(f"Invalid baseline or recovery for {name}")
    return rows[2]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("original", type=Path, help="Original measurements.json")
    parser.add_argument("replacement", type=Path)
    parser.add_argument("saturation", type=Path)
    parser.add_argument("out", type=Path)
    parser.add_argument("--diagnostic", type=Path, help="Preserve the separate lower-VU trial")
    args = parser.parse_args()
    original = json.loads(args.original.read_text())
    replacement = load(args.replacement)
    saturation = load(args.saturation)
    for key in ("commit", "jarSha256", "scriptSha256", "docker", "images", "limits", "k6"):
        if not original["manifest"][key] == replacement["manifest"][key] == saturation["manifest"][key]:
            raise ValueError(f"Mismatch in {key}")
    script = (HERE / "auth-spike-auction.js").read_bytes().replace(b"\r\n", b"\n")
    hashes = {hashlib.sha256(s).hexdigest() for s in (script, script.replace(b"\n", b"\r\n"))}
    if original["manifest"]["scriptSha256"] not in hashes:
        raise ValueError("Workload script changed since measurement")
    for mode, enabled in (("off", "false"), ("on", "true")):
        rows = [verify(replacement if i == 1 else original, f"pair{i}-{mode}", enabled, 20) for i in (1, 2, 3)]
        print(mode, {k: statistics.median(row[k] for row in rows)
                     for k in ("goodput", "auctionP95", "auctionP99", "loginOk", "authBusy")})
    spike = verify(saturation, "saturation", "true", 60)
    if not spike["authBusy"] or not saturation["manifest"]["saturationPassed"]:
        raise ValueError("No evidence of saturation and recovery")
    print("60/s", spike)
    args.out.mkdir(parents=True, exist_ok=True)
    for filename, data in (("replacement", replacement), ("saturation", saturation)):
        (args.out / (filename + ".json")).write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
    if args.diagnostic:
        (args.out / "diagnostic.json").write_text(json.dumps(load(args.diagnostic), indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
