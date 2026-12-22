"""Exercise independent report validation without a live cluster."""
import gzip
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from audit_calibration import audit, inspect_stream


class AuditTest(unittest.TestCase):
    def test_raw_stream_separates_http_codes_and_successful_work(self):
        with TemporaryDirectory() as tmp:
            path = Path(tmp) / "raw.json.gz"
            with gzip.open(path, "wt") as stream:
                def emit(metric, value, **tags):
                    print(json.dumps(dict(type="Point", metric=metric, data=dict(value=value, tags=tags))), file=stream)

                for code in ("1009", "1011", "2013"):
                    emit("http_reqs", 1, status="503")
                    emit("rejection_codes", 1, status="503", phase="work", code=code, endpoint="sample")
                emit("accepted_latency", 11, phase="work")
                emit("accepted_latency", 90, phase="verify")
                emit("dropped_iterations", 3)
            statuses, totals, codes, accepted = inspect_stream(path)
            self.assertEqual(statuses["503"], 3)
            self.assertEqual(totals["dropped_iterations"], 3)
            self.assertEqual({key[3] for key in codes}, {"1009", "1011", "2013"})
            self.assertEqual(accepted, [11])

    def test_missing_or_duplicate_summary_points_fail(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "progress.json").write_text('{"trial": {}}')
            for name in ("quota-breakdown", "resource-usage", "rejection-codes"):
                (root / (name + ".csv")).write_text("point\n")
            for count in (0, 2):
                (root / "summary.csv").write_text("point\n" + "trial\n" * count)
                with self.assertRaisesRegex(ValueError, "summary point mismatch"):
                    audit(root)
