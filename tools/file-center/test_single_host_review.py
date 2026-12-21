"""单机重算只对归档的增强版双专池样本做候选值比较。"""

import hashlib
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from direct_campaign import Window, matrix
from single_host_review import LIMITS, MS, exceeds, review, run


class SingleHostReviewTest(unittest.TestCase):
    def test_short_baseline(self):
        for limits in LIMITS.values():
            base = 10 * MS
            edge = base + limits[2] * MS
            self.assertFalse(exceeds(base, edge, limits))
            self.assertTrue(exceeds(base, edge + 1, limits))

    def test_long_baseline(self):
        for limits in LIMITS.values():
            base = 22 * MS
            edge = base + base * limits[1] // 100
            self.assertFalse(exceeds(base, edge, limits))
            self.assertTrue(exceeds(base, edge + 1, limits))

    def test_hard_cap_in_both_windows(self):
        for limits in LIMITS.values():
            cap = limits[0] * MS
            self.assertFalse(exceeds(cap, cap, limits))
            self.assertTrue(exceeds(cap + 1, cap, limits))
            self.assertTrue(exceeds(cap, cap + 1, limits))

    def test_invalid_timings(self):
        for n in (False, True, None, -1, 0, 1.5):
            with self.assertRaises(ValueError):
                exceeds(n, MS, LIMITS["enhanced"])
            with self.assertRaises(ValueError):
                exceeds(MS, n, LIMITS["standard"])

    def test_incomplete_or_different_deployment(self):
        with self.assertRaisesRegex(ValueError, "缺少原始窗口"):
            review([], "hot", False, None)
        with self.assertRaisesRegex(ValueError, "双专池"):
            review([{"iamFile": True} for _ in matrix(False)], "hot", False, None)

    def test_warmup_error_is_not_dropped(self):
        plan = matrix(False)
        warm = plan[0]
        row = {
            "seq": 0,
            "rate": warm.rate,
            "seconds": warm.seconds,
            "iamFile": True,
            "authFile": True,
            "observations": [
                [i, i % 2, 429 if i == 0 else 200, 1, 0, 0, 1, MS, MS]
                for i in range(2 * warm.rate * warm.seconds)
            ],
        }
        with self.assertRaisesRegex(ValueError, "业务错误"):
            review([row] * len(plan), "hot", False, None)

    def test_one_bad_side_is_enough_even_when_base_pair_is_unstable(self):
        plan = [Window(mode, 1, 1) for mode in ("base", "mix", "base")]
        rows = [
            {
                "seq": seq,
                "rate": 1,
                "seconds": 1,
                "iamFile": True,
                "authFile": True,
                "observations": [
                    [0, 0, 200, 1, 0, 0, 1, 10 * MS, 10 * MS],
                    [1, 1, 200, 1, 0, 0, 1, 10 * MS, latency * MS],
                ],
            }
            for seq, latency in enumerate((10, 14, 12))
        ]
        with (
            patch("single_host_review.matrix", return_value=plan),
            patch("single_host_review.audit"),
        ):
            result, _ = review(rows, "hot", False, None)
        self.assertEqual(result["comparisons"], 8)
        self.assertEqual(result["unstable"], [1])
        self.assertEqual(result["enhanced"]["windows"], [1])
        self.assertEqual(result["enhanced"]["byMetric"], {"bootstrap.plan": 1})
        self.assertEqual(result["enhanced"]["stableWithExcess"], 0)
        self.assertEqual(result["standard"]["windows"], [])

    def test_reject_bad_archive(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "SHA256SUMS").write_text(
                hashlib.sha256(b"").hexdigest() + "  summary.json\n"
            )
            (root / "summary.json").write_text("{}")
            with self.assertRaisesRegex(ValueError, "摘要不符"):
                run(root)
