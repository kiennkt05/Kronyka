"""Guard the fixed acceptance matrix and independent business probes."""
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase
from unittest.mock import Mock, patch

import phase6


class Phase6Test(TestCase):
    def test_repeats_all_targets_and_runs_real_scenario_definitions(self):
        with TemporaryDirectory() as root, patch.object(phase6.k, "measure") as measure:
            for group, (ramp, targets) in phase6.GRID.items():
                sweep = Mock(root=Path(root), env={"CALIBRATION": "1"})
                sweep.point.return_value = dict(http_503=0, request_timeouts=0, api_requests=100,
                                                dropped=0, offered_ops_s=10, seconds=10)
                phase6.paired_stream(sweep, group, "load", list(ramp + targets))
                expected = [(rate, "ramp") for rate in ramp]
                expected.extend((rate, f"repeat{i}") for i in range(1, 5) for rate in targets)
                self.assertEqual([call.args[2:] for call in sweep.point.call_args_list], expected)
            self.assertEqual([call.args[3][1] for call in measure.call_args_list],
                             ["dutch-race", "vickrey-lifecycle"] * 4)
            for call in measure.call_args_list:
                self.assertNotIn("CALIBRATION", call.args[4])

    def test_severe_overload_stops_the_series(self):
        sweep = Mock()
        sweep.point.return_value = {"recovery_failed": True}
        with self.assertRaises(RuntimeError):
            phase6.paired_stream(sweep, "write-heavy", "load", [15, 30, 70, 90])
        sweep.point.assert_called_once()
