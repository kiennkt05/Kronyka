"""The calibration protocol must reject corrupted evidence and preserve failed samples."""
from pathlib import Path
from tempfile import TemporaryDirectory
import gzip
import json
import unittest
import zipfile
from types import SimpleNamespace
from unittest.mock import Mock, patch

import calibration as cal
import calibration_report as report
import kaggle_v3 as runner


class CalibrationTest(unittest.TestCase):
    def test_flags_and_matrix(self):
        self.assertEqual(list(cal.MODES.values()), [(False, False, True), (True, False, True),
                         (True, True, True), (True, False, False), (True, True, False)])
        self.assertEqual(cal.RATES["read-heavy"], [50, 100, 150, 200, 250, 300, 400, 500])
        self.assertEqual(cal.RATES["mixed"], cal.READ)
        self.assertEqual(cal.RATES["write-heavy"], [10, 20, 30, 40, 50, 75, 100])
        self.assertEqual(cal.RATES["authentication"], [5, 10, 15, 20, 30, 40])
        for mode in cal.MODES:
            streams = list(cal.streams(mode, cal.RATES, False))
            if "auth-" in mode:
                self.assertEqual([s[0] for s in streams], ["authentication"])
            else:
                self.assertEqual({s[1] for s in streams if s[0] == "dutch-price"}, set(cal.PRICE))
            for group, kind, rates in streams:
                for rate in rates:
                    scenario, cfg = cal.settings(group, kind, rate, 60)
                    self.assertEqual(cfg["WORK_SECONDS"], 60)
                    if scenario == "login-spike":
                        self.assertEqual(cfg["ARRIVAL_RATE"], rate + 10)
                        self.assertEqual(cfg["LOGIN_RATE"], rate)
                    else:
                        self.assertEqual(cfg["LOAD_MODEL"], "arrival")
                        self.assertEqual(cfg["ARRIVAL_RATE"], rate)
                    if group in ("write-heavy", "mixed"):
                        self.assertEqual(cfg["BENCHMARK_ACTORS"], cfg["MAX_VUS"])
                        self.assertGreaterEqual(cfg["FIXTURE_COUNT"], 60 * cfg["MAX_VUS"])
                    else:
                        ips = cfg["K6_LOCAL_IPS"].split(",")
                        self.assertEqual(len(ips), len(set(ips)))
                        self.assertTrue(all(ip.startswith("127.0.0.") for ip in ips))

    def test_first_impaired_point_and_severe_stop(self):
        base = dict(goodput=100, offered_ops_s=100, api_requests=100, seconds=60,
                    http_503=0, rate_limited=0, request_timeouts=0, issues="", dropped=0)
        points = [(50, base), (100, base)]
        self.assertEqual(cal.boundary(points), [100])
        self.assertEqual(cal.boundary(points + [(150, dict(base, rate_limited=1))]), [100, 150])
        self.assertFalse(cal.severe(dict(base, rate_limited=90)))
        self.assertTrue(cal.severe(dict(base, request_timeouts=20)))
        self.assertTrue(cal.severe(dict(base, dropped=600)))
        self.assertTrue(cal.severe(dict(base, recovery_failed=True)))

    def test_probe_precedes_three_repeats_and_severe_load_stops_escalation(self):
        sweep = cal.Sweep(None, {}, SimpleNamespace(quick=False))
        sweep.mode = "calibration-final"
        row = dict(goodput=50, offered_ops_s=50, seconds=60, api_requests=3000, http_503=0,
                   rate_limited=0, request_timeouts=0, issues="", dropped=0)
        sweep.point = Mock(side_effect=lambda g, k, r, a: dict(row, http_503=650 if r == 150 else 0,
                                                               rate_limited=int(r == 100)))
        sweep.run_stream("mixed", "load", [50, 100, 150, 200])
        self.assertEqual([c.args[2:] for c in sweep.point.call_args_list],
                         [(50, "probe"), (100, "probe"), (150, "probe")] +
                         [(r, "repeat" + str(i)) for i in range(1, 4) for r in (50, 100)])

    def test_finished_points_skip_execution_and_retain_failed_status(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            path = root / "mixed"
            path.mkdir()
            cal.save(path / "result.json", dict(summary=dict(issues="k6 threshold failure")))
            progress = {"calibration-final-mixed-load-50-probe": dict(state="failed", path="mixed")}
            sweep = cal.Sweep(root, progress, SimpleNamespace(quick=True))
            sweep.mode = "calibration-final"
            self.assertEqual(sweep.point("mixed", "load", 50, "probe")["issues"], "k6 threshold failure")
            self.assertEqual(sweep.executed, 0)

    def test_preflight_and_deadline_guard(self):
        self.assertIn("deadline", report.guard(Path("."), 999))
        with patch("calibration_report.shutil.disk_usage", return_value=SimpleNamespace(free=100)):
            self.assertIn("512 MiB", report.guard(Path("."), 0))

    def test_attempted_requests_use_the_success_path(self):
        self.assertEqual(report.offered_http("mixed", 100, 60), 124)
        self.assertEqual(report.offered_http("write-heavy", 10, 60), 18)
        self.assertEqual(report.offered_http("login-spike", 15, 60), 15)

    def test_portable_checkpoint_requires_identical_application_tooling_and_results(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            plan = dict(application="a", tooling_sha256="b", tuning=runner.tuning(runner.ROOT))
            self.assertEqual(cal.checkpoint(root, plan, False), {})
            result = root / "read-heavy" / "result.json"
            result.parent.mkdir()
            cal.save(result, dict(summary=dict(issues="failed threshold")))
            entries = {"first": dict(path="read-heavy", state="failed", sha256=runner.sha(result)),
                       "next": dict(path="mixed", state="running")}
            cal.save(root / "progress.json", entries)
            for key in plan:
                with self.assertRaises(ValueError):
                    cal.checkpoint(root, {**plan, key: "changed"}, True)
            check = cal.checkpoint(root, plan, True)
            self.assertEqual(check["next"]["state"], "interrupted")
            self.assertEqual(check["first"]["state"], "failed")
            report.publish(root, check)
            self.assertIn("failed threshold", (root / "report.md").read_text())
            result.write_text("{}")
            with self.assertRaises(ValueError):
                cal.checkpoint(root, plan, True)

    def test_export_and_resume_across_directories_without_private_data(self):
        with TemporaryDirectory() as tmp:
            base = Path(tmp)
            root = base / "calibration-results"
            root.mkdir()
            plan = {"tooling_sha256": "version"}
            cal.checkpoint(root, plan, False)
            cal.save(root / "session.json", [])
            run = root / "mixed" / "trial"
            run.mkdir(parents=True)
            (run / "private.jwt").write_text("must stay out")
            cal.save(run / "result.json", {"summary": {"issues": ""}})
            progress = {"point": dict(path="mixed/trial", state="success", sha256=runner.sha(run / "result.json"))}
            cal.save(root / "progress.json", progress)
            report.publish(root, progress)
            cal.export_checkpoint(root, progress)
            with zipfile.ZipFile(base / "calibration-checkpoint.zip") as archive:
                self.assertTrue(all(not n.endswith(".jwt") for n in archive.namelist()))
                archive.extractall(base / "restored")
            restored = base / "restored" / "calibration-results"
            self.assertEqual(cal.checkpoint(restored, plan, True), progress)

    def test_redis_command_cost_is_cumulative_and_ignores_unrelated_commands(self):
        data = report.store_counters("cmdstat_eval:calls=4,usec=40,usec_per_call=10\ncmdstat_time:calls=60")
        self.assertEqual(data, {"eval_calls": 4, "eval_usec": 40})

    def test_two_replica_quota_deltas(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            for phase, count in (("before", 3), ("after", 7)):
                cal.save(root / f"actuator-{phase}.json",
                         {port: {report.QUOTA + "ordinary": {"COUNT": count}} for port in ("9092", "9093")})
            delta = report.quota_counts(root)
            self.assertEqual(delta["ordinary"], 8)
            self.assertEqual(sum(delta.values()), 8)

    def test_recovery_does_not_inflate_work_or_hide_rejections(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            with gzip.open(root / "raw.json.gz", "wt") as stream:
                for metric, phase, code, value in [("api_requests", "work", "", 4), ("business_completed", "work", "", 1),
                        ("accepted_latency", "work", "", 10), ("accepted_latency", "recovery", "", 500),
                        ("api_requests", "recovery", "", 1), ("rejection_codes", "work", "1011", 1),
                        ("rejection_codes", "work", "2013", 1), ("rejection_codes", "work", "1009", 1)]:
                    tags = dict(phase=phase, endpoint="dutch_price", status="503", code=code)
                    print(json.dumps(dict(type="Point", metric=metric, data=dict(tags=tags, value=value))), file=stream)
            row, _, failures = report.traffic(root, 2)
            self.assertEqual(row["actual_rps"], 2)
            self.assertEqual(row["goodput"], .5)
            self.assertEqual(row["work_p99_ms"], 10)
            self.assertEqual(row["recovery_requests"], 1)
            self.assertEqual(len(failures), 3)
            for code in ("1009", "1011", "2013"):
                self.assertEqual(row["http_503_" + code], 1)
