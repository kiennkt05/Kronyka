"""Regression cases for the local k6 acceptance rules. No Docker dependency."""
import unittest

from report import render, validate


def trial(ok=188, busy=0, limited=713, mode="final"):
    # 60 warm-up logins and 16 recovery logins are outside the measured spike.
    nodes = [{"kronyka.admission?tag=group:auth&tag=result:allowed": {"COUNT": allowed},
              "kronyka.admission?tag=group:auth&tag=result:limited": {"COUNT": rejected},
              "hikaricp.connections.timeout": {"COUNT": 0},
              "kronyka.dutch.price.cache?tag=event:hit": {"COUNT": 200},
              "kronyka.auth.bcrypt.rejected": {"COUNT": refused}}
             for allowed, rejected, refused in ((100, 0, 0), (ok + busy + 76 - 100, limited, busy))]
    return dict(label=mode + "-1", valid=True, seconds=60, rate=15, exit=0, dropped_iterations=0,
                timeouts=0, unexpected=0, node_a=300, node_b=300, auction_ok=600, goodput=10,
                login_ok=ok, limited=limited, busy=busy, recovered=16, warm_login_ok=60,
                login_elapsed_ms=60000, auctionSelects=100, counters=nodes)


class ReportTest(unittest.TestCase):
    def test_both_replicas_and_all_phases_are_counted(self):
        self.assertTrue(validate(trial(ok=186, busy=2)))
        row = trial()
        row["counters"][1]["kronyka.admission?tag=group:auth&tag=result:limited"]["COUNT"] -= 1
        self.assertFalse(validate(row))

    def test_one_rejection_does_not_prove_the_quota(self):
        row = trial(ok=900, limited=1)
        self.assertFalse(validate(row))
        with self.assertRaisesRegex(RuntimeError, "Invalid evidence marked valid"):
            render({"runs": [row]})

    def test_busy_logins_already_consumed_a_token(self):
        self.assertFalse(validate(trial(ok=188, busy=6, limited=707)))

    def test_elapsed_time_bounds_refill_with_one_token_tolerance(self):
        self.assertTrue(validate(trial(ok=191, limited=710)))
        self.assertFalse(validate(trial(ok=192, limited=709)))
        self.assertTrue(validate(dict(trial(ok=192, limited=709), login_elapsed_ms=60400)))
        self.assertFalse(validate(trial(ok=188, busy=-1, limited=714)))

    def test_missing_or_implausible_timing_and_missing_replica_fail(self):
        for ms in (0, 120000, None):
            self.assertFalse(validate(dict(trial(), login_elapsed_ms=ms)))
        self.assertFalse(validate(dict(trial(), counters=trial()["counters"][:1])))

    def test_matching_counts_with_no_quota_telemetry_do_not_pass(self):
        row = trial()
        for node in row["counters"]:
            del node["kronyka.admission?tag=group:auth&tag=result:allowed"]
        self.assertFalse(validate(row))

    def test_unavailable_and_limiting_while_disabled_are_rejected(self):
        row = trial()
        row["counters"][0]["kronyka.admission?tag=group:auth&tag=result:unavailable"] = {"COUNT": 1}
        self.assertFalse(validate(row))
        self.assertFalse(validate(trial(mode="cache")))

    def test_retry_is_one_read_and_unexpected_outcomes_fail(self):
        self.assertFalse(validate(dict(trial(), node_b=301)))
        self.assertFalse(validate(dict(trial(), unexpected=1)))
        self.assertFalse(validate(dict(trial(), dropped_iterations=1)))


if __name__ == "__main__":
    unittest.main()
