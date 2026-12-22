"""Build the four pinned jars and package only benchmark inputs for a private Kaggle dataset."""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import tarfile
import tempfile

ROOT = Path(__file__).resolve().parents[4]
K6 = ROOT / "src/test/k6"
OUT = ROOT / "build/kaggle-v3"
COMMITS = {
    "v0": "12b4314157a22f0b18f1a0931a61eac363e23cce",
    "v1": "64f0d0a42ec5cb4cb5c8d50adf305a744498acb9",
    "v2": "a7175bbda1fedeca4cb808a0523914b87ff08b8a",
    "v3": "f4053720beefd4d6bd39ed3c9261ec115217c5a4",
}


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def build(version, commit, offline):
    target = OUT / "jars" / f"{version}.jar"
    target.parent.mkdir(exist_ok=True, parents=True)
    with tempfile.TemporaryDirectory(dir=OUT) as tmp:
        tree = Path(tmp)
        source = subprocess.check_output([
            "git", "archive", "--format=tar", commit, "gradlew", "gradlew.bat", "gradle",
            "build.gradle.kts", "settings.gradle.kts", "src/main",
        ], cwd=ROOT)
        with tarfile.open(fileobj=io.BytesIO(source)) as files:
            files.extractall(tree, filter="data")
        gradle = tree / ("gradlew.bat" if os.name == "nt" else "gradlew")
        subprocess.run([str(gradle), "--console=plain", "--max-workers=2", *(["--offline"] if offline else []),
                        "bootJar"], cwd=tree, check=True)
        jar, = (tree / "build/libs").glob("*.jar")
        jar.replace(target)
    return {"commit": commit, "sha256": digest(target)}


def inputs():
    yield ROOT / "deploy/v3/phase5.env"
    for path in ["run_kaggle_v3.sh", "run_test.sh", "seed/reset.sql", "seed/benchmark-db.sh",
                 "profile/kaggle_tools.sh", "profile/kaggle_v3.py", "profile/summary.py",
                 "profile/compare_versions.py", "profile/c06_report.py", "profile/check_c06.py"]:
        yield K6 / path
    for name in ("calibration.py", "calibration_report.py"):
        yield K6 / "profile" / name
    for folder in ("lib", "scenarios"):
        yield from sorted((K6 / folder).glob("*.js"))
    for path in ("db/migrations/001_baseline.sql", "db/migrations/002_auction_pagination.sql",
                 "db/rollback/002_auction_pagination.sql", "deploy/v3/nginx.conf"):
        yield ROOT / path


def package():
    jars = json.loads((OUT / "jars.json").read_text())
    archive = OUT / "revision3/kronyka-v3.bundle"
    archive.parent.mkdir(exist_ok=True, parents=True)
    with tarfile.open(archive.with_suffix(".tmp"), "w:gz", compresslevel=1) as bundle:
        def add(name, payload, mode=0o600):
            entry = tarfile.TarInfo(name)
            entry.size, entry.mode = len(payload), mode
            bundle.addfile(entry, io.BytesIO(payload))

        for version, commit in COMMITS.items():
            jar = OUT / "jars" / f"{version}.jar"
            if {"commit": commit, "sha256": digest(jar)} != jars[version]:
                raise ValueError(f"Rebuild {version} before packaging")
            add(f"jars/{version}.jar", jar.read_bytes())
        hashes = {}
        for path in inputs():
            name = path.relative_to(ROOT).as_posix()
            payload = path.read_bytes().replace(b"\r\n", b"\n")
            hashes[name] = hashlib.sha256(payload).hexdigest()
            add(name, payload, 0o700 if path.suffix == ".sh" else 0o600)
        add("inputs.json", json.dumps(dict(jars=jars, files=hashes), indent=2).encode())
    archive.with_suffix(".tmp").replace(archive)
    print(archive, digest(archive))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--build-only", action="store_true")
    parser.add_argument("--reuse-jars", action="store_true")
    parser.add_argument("--v3-ref", help="Build the V3 jar from this committed revision instead of the historical pin")
    args = parser.parse_args()
    if args.v3_ref:
        COMMITS["v3"] = subprocess.check_output(
            ["git", "rev-parse", "--verify", "--end-of-options", args.v3_ref + "^{commit}"], cwd=ROOT, text=True
        ).strip()
    print("V3 application commit", COMMITS["v3"])
    if not args.reuse_jars:
        results = {v: build(v, sha, args.offline) for v, sha in COMMITS.items()}
        (OUT / "jars.json").write_text(json.dumps(results, indent=2))
    if not args.build_only:
        package()
