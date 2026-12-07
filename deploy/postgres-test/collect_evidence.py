"""Collect the PostgreSQL race-suite results into one evidence file.

Usage (after running the suite, see README.md):
    python deploy/postgres-test/collect_evidence.py <output-file> "<application code description>"

Reads build/test-results/test/TEST-example.kronyka.integration.postgres.*.xml and writes, per test run,
PASSED/FAILED, the first assertion message and the [race-evidence] lines the test printed.
"""

import datetime
import glob
import os
import sys
import xml.etree.ElementTree as ET

RESULTS_DIR = os.path.join("build", "test-results", "test")
PREFIX = "TEST-example.kronyka.integration.postgres."


def main() -> None:
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    output, code_description = sys.argv[1], sys.argv[2]

    summary, details = [], []
    reports = sorted(glob.glob(os.path.join(RESULTS_DIR, PREFIX + "*.xml")))
    if not reports:
        sys.exit("No PostgreSQL race-suite reports found; run the suite first.")

    for path in reports:
        root = ET.parse(path).getroot()
        name = root.get("name").rsplit(".", 1)[1]
        summary.append(
            f"{name}: {root.get('tests')} runs, {root.get('failures')} failed, "
            f"{root.get('errors')} errors, {root.get('skipped')} skipped"
        )
        for case in root.findall("testcase"):
            problem = case.find("failure")
            if problem is None:
                problem = case.find("error")
            verdict = "SKIPPED" if case.find("skipped") is not None else ("FAILED" if problem is not None else "PASSED")
            details.append(f"{verdict:7} {name} > {case.get('name')}")
            if problem is not None:
                message = (problem.get("message") or "").split(" at ")[0].replace("\n", " ")[:300]
                details.append(f"        {message}")
        for line in (root.findtext("system-out") or "").splitlines():
            if "[race-evidence]" in line:
                details.append("        " + line[line.find("[race-evidence]"):].strip())

    header = [
        "PostgreSQL race suite results",
        "=============================",
        f"Application code : {code_description}",
        f"Recorded         : {datetime.date.today().isoformat()}",
        "",
        "A FAILED run means the tested invariant was violated (before-fix evidence), not a harness error.",
        "The [race-evidence] lines of a test class follow its runs, one line per run, in execution order.",
        "",
        "Summary",
        "-------",
        *summary,
        "",
        "Details",
        "-------",
    ]
    with open(output, "w", encoding="utf-8", newline="\n") as handle:
        handle.write("\n".join(header + details) + "\n")
    print("\n".join(summary))


if __name__ == "__main__":
    main()
