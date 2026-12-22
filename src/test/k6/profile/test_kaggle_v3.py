"""Unit tests for the C06 matrix and evidence parser. No Kaggle credentials required."""
import csv
from contextlib import redirect_stdout
import gzip
import io
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import kaggle_v3 as runner
import package_kaggle
import check_c06
import c06_report
import summary


class KaggleRunnerTest(unittest.TestCase):
    def test_phase5_profile_is_packaged_and_binds_complete_buckets(self):
        profile = runner.ROOT / "deploy/v3/phase5.env"
        self.assertIn(profile, package_kaggle.inputs())
        self.assertEqual(runner.tuning(runner.ROOT), {
            "KRONYKA_ADMISSION_READ_BURST": "500",
            "KRONYKA_ADMISSION_READ_PERSECOND": "300",
            "KRONYKA_ADMISSION_WRITE_BURST": "100",
            "KRONYKA_ADMISSION_WRITE_PERSECOND": "100",
            "KRONYKA_ADMISSION_ORDINARY_BURST": "60",
            "KRONYKA_ADMISSION_ORDINARY_PERSECOND": "60",
            "KRONYKA_AUTH_BCRYPTBULKHEAD_MAXCONCURRENT": "2",
        })

    def test_phase5_rejects_partial_duplicate_and_unrelated_properties(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            profile = root / "deploy/v3/phase5.env"
            profile.parent.mkdir(parents=True)
            valid = (runner.ROOT / "deploy/v3/phase5.env").read_text()
            for invalid in (valid.replace("V3_READ_BURST=500", ""), valid + "\nV3_PERMITS=1",
                            valid + "\nJWT_SECRET=x", valid.replace("V3_PERMITS=2", "V3_PERMITS=0")):
                profile.write_text(invalid)
                with self.assertRaises(ValueError):
                    runner.tuning(root)

    def test_admission_unavailable_is_not_an_expected_rate_limit(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "k6.log").write_text("")
            metrics = {k: {"count": 2} for k in ("api_requests", "http_reqs", "rate_limited")}
            manifest = {"limiter": "true"}
            for phase, n in (("before", 10), ("after", 11)):
                node = {"kronyka.admission?tag=result:limited": {"COUNT": n},
                        "kronyka.admission?tag=result:unavailable": {"COUNT": 4}}
                (root / f"actuator-{phase}.json").write_text(json.dumps({"a": node, "b": node}))
            self.assertEqual(check_c06.sample_issues(root, manifest, metrics), [])
            after = root / "actuator-after.json"
            data = json.loads(after.read_text())
            data["b"]["kronyka.admission?tag=result:unavailable"]["COUNT"] += 1
            data["b"]["kronyka.admission.failure?tag=reason:deadline"] = {"COUNT": 1}
            after.write_text(json.dumps(data))
            delta = check_c06.admission_delta(root)
            self.assertEqual((delta["limited"], delta["unavailable"], delta["deadline"]), (2, 1, 1))
            self.assertEqual(check_c06.sample_issues(root, manifest, metrics),
                             ["admission unavailable during timed workload"])

    def test_price_diagnostics_distinguish_timeout_events_from_rejections(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            for phase, n in (("before", 2), ("after", 5)):
                node = {k: {"VALUE": 0} for k in runner.PRICE_GAUGES}
                for event, count in (("rejected", n), ("db_wait_timeout", n), ("wait_timeout", n + 2)):
                    node["kronyka.dutch.price.cache?tag=event:" + event] = {"COUNT": count}
                (root / f"actuator-{phase}.json").write_text(json.dumps({"9092": node, "9093": node}))
            (root / "gauges.jsonl").write_text(json.dumps({
                "metrics": {"9093": {runner.PRICE_GAUGES[0]: {"VALUE": 2}}}
            }))
            peaks, errors = check_c06.price_diagnostics(root)
            self.assertFalse(errors)
            self.assertEqual(peaks, {"9093/kronyka.dutch.price.db.active": 2})
            self.assertEqual(check_c06.cache_delta(root)["db_wait_timeout"], 6)
            path = root / "actuator-after.json"
            snapshot = json.loads(path.read_text())
            snapshot["9092"][runner.PRICE_GAUGES[0]]["VALUE"] = 1
            snapshot["9093"]["kronyka.dutch.price.cache?tag=event:flight_limit"] = {"COUNT": 1}
            path.write_text(json.dumps(snapshot))
            self.assertEqual(len(check_c06.price_diagnostics(root)[1]), 2)

    def test_price_diagnostics_detect_offsetting_replica_errors_and_allow_legacy_jars(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            before, after = (root / f"actuator-{phase}.json" for phase in ("before", "after"))
            for path in (before, after):
                path.write_text(json.dumps({"9092": {}, "9093": {}}))
            self.assertEqual(check_c06.price_diagnostics(root), ({}, []))
            gauges = {k: {"VALUE": 0} for k in runner.PRICE_GAUGES}
            before.write_text(json.dumps({"9092": gauges, "9093": gauges}))
            prefix = "kronyka.dutch.price.cache?tag=event:"
            after.write_text(json.dumps({
                "9092": {**gauges, prefix + "rejected": {"COUNT": 1}},
                "9093": {**gauges, prefix + "flight_limit": {"COUNT": 1}},
            }))
            self.assertEqual(len(check_c06.price_diagnostics(root)[1]), 2)

    def test_k6_setup_data_stays_out_of_results(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / "private"
            summary = root / "summary.json"
            source.write_text(json.dumps(dict(setup_data={"seller": {"token": "private"}}, metrics={"checks": {}})))
            runner.publish_summary(source, summary)
            self.assertEqual(json.loads(summary.read_text()), {"metrics": {"checks": {}}})

    def test_sample_gate_catches_incomplete_work_and_js_errors(self):
        with TemporaryDirectory() as tmp:
            directory = Path(tmp)
            log = directory / "k6.log"
            log.write_text("level=error msg=\"thresholds on metrics 'checks' have been crossed\"")
            manifest = dict(load_model="arrival", work_seconds="20", arrival_rate="10")
            metrics = {k: {"count": 201} for k in ("api_requests", "http_reqs", "business_started")}
            self.assertEqual(check_c06.sample_issues(directory, manifest, metrics), [])
            metrics["business_started"]["count"] = 199
            metrics["dropped_iterations"] = {"count": 1}
            log.write_text("level=error msg=\"Error: Vickrey fixture pool exhausted\"")
            self.assertEqual(len(check_c06.sample_issues(directory, manifest, metrics)), 3)

    def test_spike_report_uses_the_scheduled_work_window_and_excludes_bad_rounds(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            run = "r1-v3-final-login-spike"
            folder = root / run
            folder.mkdir()
            (root / "locks").mkdir()
            (root / "locks" / (run + ".csv")).write_text("time,0,1\n")
            (root / "session.txt").write_text("protocol=2\nsuite=quick\nrounds=1\n")
            (root / "plan.json").write_text(json.dumps({"v3-final": ["login-spike"]}))
            (root / "runs.tsv").write_text(
                "label\tversion\tworkload\tscenario\texit_code\tdb_before(deadlocks,commits,rollbacks)\tdb_after\n"
                "r1-v3-final\tv3-final\tlogin-spike\tlogin-spike\t0\t0,1,0\t0,2,0\n")
            (folder / "manifest.txt").write_text(
                "scenario=login-spike\nwork_seconds=20\nload_model=parallel-arrival\nlogin_rps=20\nprice_rps=10\n")
            (folder / "k6.log").write_text("complete")
            counts = dict(api_requests=621, http_reqs=621, recovery_ok=20, business_started=601)
            (folder / "summary.json").write_text(json.dumps({"metrics": {k: {"count": v} for k, v in counts.items()}}))
            (root / "endpoint-latency.csv").write_text(
                f"run,phase,endpoint,samples\n{run},work,dutch_price,201\n{run},work,auth_login,400\n"
                f"{run},recovery,auth_login,20\n")
            (root / "accepted-latency.csv").write_text(
                f"run,phase,endpoint,samples,p50_ms,p95_ms,p99_ms\n{run},work,dutch_price,201,3,5,8\n"
                f"{run},work,auth_login,69,60,80,90\n{run},recovery,auth_login,20,100,200,300\n")
            (root / "rejection-codes.csv").write_text(
                f"run,phase,endpoint,status,code,count\n{run},work,auth_login,429,1010,331\n")
            for dropped in (0, 1):
                (root / "run-counters.txt").write_text(run + " " + json.dumps(dict(counts, dropped_iterations=dropped)))
                report = io.StringIO()
                with redirect_stdout(report):
                    c06_report.report(root)
                output = report.getvalue()
                self.assertIn("work dutch_price accepted=201/201 ok/s 10.05", output)
                self.assertIn("work auth_login accepted=69/400 ok/s 3.45", output)
                self.assertIn("recovery auth_login accepted=20/20 ok/s 2.0", output)
                self.assertIn("'429/1010': 331", output)
                self.assertEqual("insufficient valid rounds" in output, bool(dropped))

    def test_both_cache_cases_prime_the_same_keys_and_clear_only_the_cold_case_again(self):
        with TemporaryDirectory() as tmp:
            directory = Path(tmp)
            state = directory / "state.json"
            state.write_text(json.dumps(dict(stores={"cache": 123}, management=[])))
            streams = []
            for temperature in ("hot", "cold"):
                env = dict(BENCHMARK_V3_STATE=str(state), CACHE_STATE=temperature, WORK_SECONDS="20", ARRIVAL_RATE="10")
                with patch.dict(runner.os.environ, env, clear=True), patch.object(runner, "redis_stats", return_value={}), \
                        patch.object(runner, "redis", return_value="OK") as redis, patch.object(runner, "output"), \
                        patch.object(runner.time, "sleep"), patch.object(runner, "get") as get:
                    get.return_value = {"code": 1000, "result": {"current_price": 2000}}
                    runner.snapshot("before", directory)
                    streams.append(get.call_args_list)
                    self.assertEqual(get.call_count, 201)
                    self.assertEqual(redis.call_count, 1 if temperature == "hot" else 2)
            self.assertEqual(*streams)

    def test_revision_two_pairs_identical_workloads_and_controls(self):
        for quick in (True, False):
            reference = list(runner.matrix_v2("v2-dual", quick))
            for version in ("v3-direct", "v3-cache", "v3-final"):
                self.assertEqual(reference, list(runner.matrix_v2(version, quick)))
            for version in ("v3-limiter", "v3-bulkhead"):
                self.assertEqual(reference[:2], list(runner.matrix_v2(version, quick)))
            self.assertEqual([20, 40], [args["LOGIN_RATE"] for _, _, args in reference[:2]])
            config = {name: args for name, _, args in reference}
            self.assertEqual(len(config), len(reference))
            self.assertNotIn("CLIENT_MODE", config["read-heavy"])
            for name in ("read-clients", "mixed-clients", "write-clients"):
                self.assertEqual(config[name]["CLIENT_MODE"], "distinct")
                self.assertEqual(config[name]["LOAD_MODEL"], "arrival")
            for name, scenario, args in reference:
                if scenario in ("mixed", "write-heavy"):
                    self.assertGreaterEqual(args["FIXTURE_COUNT"], args["BENCHMARK_ACTORS"] * args["WORK_SECONDS"])
                    self.assertLessEqual(args["FIXTURE_COUNT"], 200000)
            self.assertEqual(config["vickrey-backlog"]["BENCHMARK_ACTORS"], config["vickrey-backlog"]["BACKLOG"] * 3)
            self.assertEqual({**config["price-cold"], "CACHE_STATE": "hot"}, config["price-hot"])

    def test_protocol_three_distributes_only_capacity_traffic(self):
        for quick in (True, False):
            reference = list(runner.matrix("v2-dual", quick))
            for version in ("v3-direct", "v3-cache", "v3-final"):
                self.assertEqual(reference, list(runner.matrix(version, quick)))
            for version in runner.VERSIONS + ("v3-limiter", "v3-bulkhead"):
                old = list(runner.matrix_v2(version, quick))
                new = list(runner.matrix(version, quick))
                self.assertEqual(len(new), len(old))
                for (name, scenario, cfg), previous in zip(new, old):
                    if name == "read-heavy":
                        self.assertEqual(cfg["CLIENT_MODE"], "anonymous")
                        self.assertEqual(cfg["ARRIVAL_RATE"], 50)
                        self.assertEqual(cfg["K6_LOCAL_IPS"].split(","),
                                         [f"127.0.0.{n}" for n in range(2, 22)])
                        self.assertEqual(cfg["VUS"], cfg["MAX_VUS"])
                        self.assertEqual(cfg["VUS"], 20)
                    else:
                        self.assertEqual((name, scenario, cfg), previous)
                    if scenario in ("mixed", "write-heavy") or name == "read-clients":
                        self.assertEqual(cfg["CLIENT_MODE"], "distinct")
                        self.assertEqual(cfg["BENCHMARK_ACTORS"], cfg.get("MAX_VUS", cfg.get("VUS", 20)))

    def test_actor_validation_rejects_duplicate_misordered_or_missing_clients(self):
        actors = [dict(id=f"00000000-0000-4000-8000-01{i:010d}", token=str(i)) for i in (1, 2)]
        runner.validate_clients(actors, 2)
        for bad in (actors[:1], actors[::-1], [actors[0]] * 2,
                    [actors[0], dict(actors[1], token="1")], [actors[0], dict(actors[1], token="")]):
            with self.assertRaises(ValueError):
                runner.validate_clients(bad, 2)

    def test_collapsed_identities_invalidate_a_successful_run(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "k6.log").touch()
            metrics = {k: {"count": 50} for k in ("api_requests", "http_reqs")}
            manifest = dict(protocol="3", client_mode="distinct", scenario="mixed", actors="20", load_model="vus")
            for n in (0, 1, 19, 21):
                metrics["active_benchmark_clients"] = {"count": n}
                self.assertTrue(check_c06.sample_issues(root, manifest, metrics))
            metrics["active_benchmark_clients"] = {"count": 20}
            self.assertFalse(check_c06.sample_issues(root, manifest, metrics))
            for phase in ("before", "after"):
                (root / f"actuator-{phase}.json").write_text(json.dumps({"a": {}, "b": {}}))
            manifest.update(client_mode="anonymous", scenario="read-heavy", limiter="true", vus="20")
            for n in (1, 20):
                (root / "anonymous.json").write_text(json.dumps(dict(observed=n, unexpected=0)))
                self.assertEqual(bool(check_c06.sample_issues(root, manifest, metrics)), n != 20)

    def test_durations_do_not_include_recovery_or_warmup(self):
        self.assertEqual(c06_report.window(dict(work_seconds="20", warmup_seconds="10"), "login-spike"), 20)
        self.assertEqual(c06_report.window(dict(duration="60s", load_model="spike"), "mixed"), 76)
        self.assertEqual(c06_report.window({}, "dutch-race"), 0)
        self.assertEqual(c06_report.spread([]), "n/a")

    def test_cache_requires_observed_hit_or_database_load(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            def write(phase, hits, misses, loads):
                counters = {f"kronyka.dutch.price.cache?tag=event:{event}": {"COUNT": value}
                            for event, value in zip(("hit", "miss", "db_load"), (hits, misses, loads))}
                (root / f"actuator-{phase}.json").write_text(json.dumps({"9092": counters, "9093": {}}))
            write("before", 10, 5, 3)
            write("after", 10, 405, 203)
            self.assertTrue(check_c06.verify_cache(root, "cold", 200))
            self.assertFalse(check_c06.verify_cache(root, "hot", 200))
            write("after", 210, 5, 3)
            self.assertTrue(check_c06.verify_cache(root, "hot", 200))
            self.assertFalse(check_c06.verify_cache(root, "hot", 201))
            write("after", 210, 6, 4)
            self.assertFalse(check_c06.verify_cache(root, "hot", 200))

    def test_fault_probe_does_not_hide_a_failed_request_behind_last_success(self):
        data = [dict(role="cache", phase="timeout", result=[200, 1000, 2000]) for _ in range(8)]
        self.assertNotIn("cache timeout missing or incorrect", check_c06.check_probes(data, True))
        data[0]["result"] = [503, 1011, None]
        self.assertIn("cache timeout missing or incorrect", check_c06.check_probes(data, True))

    def test_full_comparison_and_ablation(self):
        workloads = {v: dict((name, args) for name, _, args in runner.workloads(v, False))
                     for v in runner.VERSIONS}
        self.assertEqual(set(workloads["v0"]), {"smoke", "read-heavy"})
        self.assertEqual(len(workloads["v1"]), 11)
        self.assertEqual(workloads["v1"], workloads["v2-single"])
        for version in ("v3-direct", "v3-cache", "v3-final"):
            self.assertEqual(workloads[version], workloads["v2-dual"])
            self.assertEqual(workloads[version]["price-cold"]["ARRIVAL_RATE"],
                             workloads[version]["price-hot"]["ARRIVAL_RATE"])
        for v in ("v3-limiter", "v3-bulkhead"):
            self.assertEqual(list(runner.workloads(v, False)), [("login-spike", "login-spike", {})])

    def test_v2_installation_is_unchanged(self):
        tools = (runner.HERE / "profile/kaggle_tools.sh").read_text()
        self.assertIn("postgresql=18.7=h11d9da8_3", tools)
        self.assertIn("k6-v1.6.1", tools)
        self.assertIn("25.0.5.1", tools)

    def test_tamper_check_before_start(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            sample = root / "run.sh"
            sample.write_text("test")
            info = dict(files={"run.sh": runner.sha(sample)}, jars={})
            (root / "inputs.json").write_text(json.dumps(info))
            self.assertEqual(runner.validate(root), info)
            sample.write_text("changed")
            with self.assertRaises(ValueError):
                runner.validate(root)

    def test_fast_rejection_does_not_improve_accepted_latency(self):
        with TemporaryDirectory() as tmp:
            folder = Path(tmp)
            (folder / "manifest.txt").write_text("exit_code=99\n")
            tags = dict(phase="work", endpoint="auth_login")
            with gzip.open(folder / "raw.json.gz", "wt") as stream:
                for metric, value, extra in [("endpoint_latency", 201, {}), ("accepted_latency", 201, {}),
                        ("endpoint_latency", 1, {}), ("rejection_codes", 1, {"status": "429", "code": "1010"})]:
                    print(json.dumps(dict(type="Point", metric=metric, data=dict(value=value, tags={**tags, **extra}))),
                          file=stream)
            accepted, rejected = io.StringIO(), io.StringIO()
            data = list(summary.summarize(folder, csv.writer(accepted), csv.writer(rejected)))
            self.assertEqual(data[0]["samples"], 2)
            self.assertEqual(data[0]["p50_ms"], 101)
            self.assertEqual(data[0]["exit_code"], "99")
            self.assertIn("work,auth_login,1,201.0,201.0,201.0", accepted.getvalue())
            self.assertIn("work,auth_login,429,1010,1", rejected.getvalue())


if __name__ == "__main__":
    unittest.main()
