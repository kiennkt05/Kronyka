"""Collect the PostgreSQL race-suite results into one evidence file.

Usage (after running the suite, see README.md):
    python deploy/postgres-test/collect_evidence.py <output-file> "<application code description>"

Reads build/test-results/test/TEST-example.kronyka.integration.postgres.*.xml and writes, per test run,
its verdict, the first line of its message and the [race-evidence] lines the test printed.

Verdicts:
    PASSED  - every assertion held.
    FAILED  - an assertion failed: the tested invariant was violated in this run.
    ERROR   - the run did not reach its assertions (harness or infrastructure problem: a pause that never
              arrived or timed out, a database error, a timeout). An ERROR is not evidence of a violation.
    SKIPPED - the run did not execute (for example KRONYKA_PG_TEST_URL was not set).
"""

import datetime
import glob
import os
import subprocess
import sys
import xml.etree.ElementTree as ET

RESULTS_DIR = os.path.join("build", "test-results", "test")
PREFIX = "TEST-example.kronyka.integration.postgres."


def git_revision() -> str:
    try:
        sha = subprocess.run(["git", "rev-parse", "--short", "HEAD"], capture_output=True, text=True, check=True).stdout.strip()
        dirty = subprocess.run(["git", "status", "--porcelain", "--untracked-files=no"], capture_output=True, text=True, check=True).stdout.strip()
        return sha + (" (with uncommitted changes)" if dirty else "")
    except (OSError, subprocess.CalledProcessError):
        return "unknown (git not available)"


def first_line(text: str, limit: int = 400) -> str:
    line = (text or "").strip().splitlines()[0] if (text or "").strip() else ""
    return line[:limit]


def main() -> None:
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    output, code_description = sys.argv[1], sys.argv[2]

    summary, details, warnings = [], [], []
    totals = {"runs": 0, "failed": 0, "errors": 0, "skipped": 0}
    reports = sorted(glob.glob(os.path.join(RESULTS_DIR, PREFIX + "*.xml")))
    if not reports:
        sys.exit("No PostgreSQL race-suite reports found; run the suite first.")

    for path in reports:
        root = ET.parse(path).getroot()
        name = root.get("name").rsplit(".", 1)[1]
        runs, failed, errors, skipped = (int(root.get(key) or 0) for key in ("tests", "failures", "errors", "skipped"))
        totals["runs"] += runs
        totals["failed"] += failed
        totals["errors"] += errors
        totals["skipped"] += skipped
        summary.append(f"{name}: {runs} runs, {failed} failed, {errors} errors, {skipped} skipped")
        for case in root.findall("testcase"):
            if case.find("skipped") is not None:
                verdict, problem = "SKIPPED", None
            elif case.find("failure") is not None:
                verdict, problem = "FAILED", case.find("failure")
            elif case.find("error") is not None:
                verdict, problem = "ERROR", case.find("error")
            else:
                verdict, problem = "PASSED", None
            details.append(f"{verdict:7} {name} > {case.get('name')}")
            if problem is not None:
                details.append("        " + first_line(problem.get("message") or problem.text))
        for line in (root.findtext("system-out") or "").splitlines():
            if "[race-evidence]" in line:
                details.append("        " + line[line.find("[race-evidence]"):].strip())

    if totals["skipped"]:
        warnings.append(f"WARNING: {totals['skipped']} runs were skipped; they are not evidence of anything.")
    if totals["errors"]:
        warnings.append(f"WARNING: {totals['errors']} runs ended in ERROR (harness/infrastructure), not in a verdict.")
    if totals["runs"] == totals["skipped"]:
        warnings.append("WARNING: no run executed. Was KRONYKA_PG_TEST_URL set?")

    header = [
        "PostgreSQL race suite results",
        "=============================",
        f"Application code : {code_description}",
        f"Git revision     : {git_revision()}",
        f"Recorded         : {datetime.datetime.now().astimezone().isoformat(timespec='seconds')}",
        "",
        "PASSED = every assertion held. FAILED = an assertion failed (the invariant was violated in that run).",
        "ERROR = the run never reached its assertions (harness or infrastructure problem); not a violation.",
        "The [race-evidence] lines of a test class follow its runs in execution order; a run that ends in",
        "ERROR before recording prints no line, so match lines to runs by their content, not by position.",
        "",
        *warnings,
        *([""] if warnings else []),
        "Summary",
        "-------",
        *summary,
        f"Total: {totals['runs']} runs, {totals['failed']} failed, {totals['errors']} errors, {totals['skipped']} skipped",
        "",
        "Details",
        "-------",
    ]
    with open(output, "w", encoding="utf-8", newline="\n") as handle:
        handle.write("\n".join(header + details) + "\n")
    print("\n".join(warnings + summary))


if __name__ == "__main__":
    main()
