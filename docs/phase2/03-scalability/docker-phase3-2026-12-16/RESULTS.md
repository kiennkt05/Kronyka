# Docker measurement validation, 2026-12-16

The local runner completed all 12 points. Nine passed their gates. Exclude the three
failed points from capacity estimates. No quota or application behavior was changed
during this verification. The short windows are for tool validation only.

## Environment and reproduction

Working tree based on 2b3aff7 with local calibration changes. The tested V3 JAR had
SHA-256 `ef8702c5f2dca2b05cf6b6f66f09d348e0308067630934b9e8ade4f163a6cc09`.
The rebuilt archive differed only in build time after extraction. Keep the original
bundle for resume. The local Docker image was `kronyka-c06-local:check` with
`--network none --cpus 4 --memory 4g`. Two JVMs served requests on 18081 and 18082
with five DB connections each. Management ports were 9092 and 9093.

Run the following inside the prepared Linux lab with the same output directory for
the first two invocations and a fresh output directory for each higher rate.

```sh
python3 src/test/k6/profile/calibration.py --quick --modes calibration-final --groups read-heavy mixed write-heavy dutch-price --limit 3
python3 src/test/k6/profile/calibration.py --quick --modes calibration-final --groups read-heavy mixed write-heavy dutch-price --resume
# Repeat with mixed 500, write-heavy 100 and authentication 40.
python3 src/test/k6/profile/calibration.py --quick --modes calibration-final --groups read-heavy --rates 500
```

## Evidence

[Per-point results](points.csv) cover 3 s warm-up and 6 s measurement windows.
Goodput counts completed business operations per measurement second. A single
operation may issue multiple HTTP requests. Blank fields are inapplicable to the
probe or identity type. The fault probe counts injected failures separately.

- The checkpoint after three points resumed to eight unique successes. Both
  replicas recorded admission decisions. All five output archives passed validation.
- Baseline reads used 20 IPs. Mixed and write workloads activated 50/50 and 20/20
  distinct accounts. High loads reached 63/63 read IPs, 250/250 mixed accounts,
  100/100 write accounts and 20 authentication IPs.
- Cold prices made 60 DB reads, hot prices served 61 hits without DB reads.
  The shared key incurred one DB read across 301 requests, distinct keys incurred 301.
- Cache Redis on 16379 fell back to the DB eight times. Admission Redis on 16380
  produced 16 controlled 503/1011 responses across eight timeouts and eight connection
  errors. Both recovered. Authentication produced seven 503/1009 responses and
  recovered. No new 503/2013 occurred. Archived Docker raw samples verified 325
  price rejections at mixed 1000 and 24 during spike alongside 45 admission failures.
- All 567 HTTP 429/1010 responses matched quota counter deltas across replicas.
  Mixed recorded 91 write and 10 ordinary, write-heavy recorded 344 write, and
  authentication recorded 122 auth.
- Read 500 and mixed 500 dropped 1,129 and 1,689 iterations respectively. Write 100
  missed a k6 threshold with zero drops. Inspect point states even when the runner
  exits successfully. Authentication 40 with 10 concurrent auction operations per
  second passed its probe.

## Checks from repository root

Gradle test and bootJar succeeded with PostgreSQL and Redis. All 358 JVM tests ran
with zero skips, failures or errors. All 31 Python tests passed.

```powershell
.\gradlew.bat --offline --max-workers=2 test bootJar
python -m unittest discover -s src/test/k6/profile
$paths = (Get-ChildItem build/phase3-*/calibration-results -Directory).FullName
python src/test/k6/profile/audit_calibration.py $paths
```

The independent audit recomputed rates, work percentiles, drops and rejection counts
from local raw data and compared them with the reports and Actuator snapshots. It
accepted all twelve records including the three correctly flagged failures and rejected
a copy with altered goodput. Raw work directories under `build/` are local and
disposable. Preserve them separately before cleaning to repeat this audit.
