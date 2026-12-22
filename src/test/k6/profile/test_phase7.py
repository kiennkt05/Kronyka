"""Verify that Phase 7 partitions the frozen protocol without loss or overlap."""
import gzip
import hashlib
import io
import os
from pathlib import Path
import tarfile
import tempfile
import unittest
from unittest.mock import patch

import audit_phase7
from aggregate_phase7 import summarize
import kaggle_v3
import phase7


class Phase7Test(unittest.TestCase):
    def test_triplets_never_replace_a_failed_round_with_a_partial_median(self):
        attempts = [dict(run=f"r{n}-v3-final-price-hot", eligible=int(n != 2), goodput=n)
                    for n in range(1, 4)]
        result = summarize("core", "price-hot", "v3-final", attempts)
        self.assertEqual((result["scope"], result["eligible"]), ("diagnostic", 2))
        self.assertEqual(result["goodput_median"], 2)
        self.assertIsNone(result["cpu_s_median"])
        attempts[1]["eligible"] = 1
        self.assertEqual(summarize("core", "price-hot", "v3-final", attempts)["scope"], "matched")
        with self.assertRaises(ValueError):
            summarize("core", "price-hot", "v3-final", attempts[:2]+attempts[:1])

    def test_actual_notebook_filters_equal_the_independent_plan(self):
        planned = set()
        for family in ("core", "scale", "login"):
            versions = phase7.family_versions(family)
            driver = phase7.LOGIN_DRIVER if family == "login" else phase7.DRIVER
            with patch.dict(os.environ, FAMILY=family), patch.object(kaggle_v3, "main"), patch.object(
                kaggle_v3, "matrix", kaggle_v3.matrix
            ):
                original = kaggle_v3.matrix
                expected = {v: list(phase7.family_matrix(family, v)) for v in versions}
                exec(driver, {})
                for version in versions:
                    cases = list(kaggle_v3.matrix(version, False))
                    self.assertEqual(cases, expected[version])
                    if family != "login":
                        for name, _, _ in cases:
                            self.assertNotIn((version, name), planned)
                            planned.add((version, name))
                    else:
                        self.assertEqual([cfg["LOGIN_RATE"] for _, _, cfg in cases], [15, 20, 40])
                        for _, _, cfg in cases:
                            self.assertEqual(len(set(cfg["K6_LOCAL_IPS"].split(","))), 20)
            self.assertIs(kaggle_v3.matrix, original)
        self.assertEqual(planned, {(v, name) for v in (*kaggle_v3.VERSIONS, *kaggle_v3.FLAGS)
                                   for name, _, _ in kaggle_v3.matrix(v, False)})
        self.assertEqual(len(planned), 106)

    def test_archives_validate_all_parts_including_trailing_bytes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            hashes = {}
            for suffix, name, data in (("", "manifest.txt", b"run"), ("-raw", "raw.json.gz", gzip.compress(b"k6"))):
                buffer = io.BytesIO()
                with tarfile.open(fileobj=buffer, mode="w:gz") as archive:
                    member = tarfile.TarInfo("run/"+name)
                    member.size = len(data)
                    archive.addfile(member, io.BytesIO(data))
                for i, piece in enumerate((buffer.getvalue()[:20], buffer.getvalue()[20:])):
                    part = f"sample{suffix}.tar.gz.{i:03}"
                    hashes[part] = hashlib.sha256(piece).hexdigest()
                    (root/part).write_bytes(piece)
            self.assertEqual(audit_phase7.unpack(root, root/"first", hashes), {"run"})
            (root/part).write_bytes(piece+b"x")
            with self.assertRaises(ValueError):
                audit_phase7.unpack(root, root/"second", hashes)
