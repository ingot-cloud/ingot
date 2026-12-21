"""两档单机采集、双侧 P95、部署归属与旧报告兼容。"""

import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

from assess_pilot import assess, recovery_checks
from direct_campaign import Window, matrix
from direct_readiness import PLAN, check_layout, launch, ports
from direct_slo import MS, compare, paired


def samples(n):
    return [[i, i % 2, 200, 1, 0, 0, n, n, n] for i in range(2)]


class MatrixTest(unittest.TestCase):
    def test_alert_can_pass_but_old_report_is_unchanged(self):
        args = samples(10 * MS), samples(13 * MS), 1, False
        old = compare(*args)["members.http"]
        self.assertTrue(old["over"])
        self.assertNotIn("alert10", old)
        new = compare(*args, deployment="enhanced")["members.http"]
        self.assertTrue(new["alert10"])
        self.assertFalse(new["over"])
        self.assertEqual(new["allowedDeltaMs"], 3)
        with self.assertRaises(ValueError):
            compare(*args, deployment="unknown")

    def test_one_nanosecond_over_one_side_fails_the_whole_window(self):
        plan = [Window(mode, 1, 1) for mode in ("base", "mix", "base")]
        rows = [
            {"seq": i, "rate": 1, "seconds": 1, "observations": samples(n * MS)}
            for i, n in enumerate((20, 24, 21))
        ]
        self.assertTrue(paired(plan, rows, False, deployment="enhanced")["timingPassed"])
        rows[1]["observations"][1][8] += 1
        result = paired(plan, rows, False, deployment="enhanced")
        self.assertFalse(result["timingPassed"])
        left, right = result["checks"][0]["sides"]
        self.assertTrue(left["bootstrap.plan"]["over"])
        self.assertFalse(right["bootstrap.plan"]["over"])
        self.assertTrue(paired(plan, rows, False, deployment="standard")["timingPassed"])

    def test_above_cap_rejected_even_if_constant(self):
        rows = [{"observations": samples(30 * MS + 1)}] * 3
        self.assertFalse(recovery_checks(rows, False, deployment="enhanced")["stable"])
        self.assertTrue(recovery_checks(rows, False, deployment="standard")["stable"])

    def test_cannot_switch_budget_or_drop_sampling(self):
        args = [{}], "hot", False
        res = {key: {"deployment": "enhanced"} for key in ("before", "after")}
        res["samples"] = [{}]
        with self.assertRaisesRegex(ValueError, "分区"):
            assess(*args, full=True, deployment="standard", resources=res, gates=True)
        with self.assertRaisesRegex(ValueError, "实例"):
            assess(*args, full=True, deployment="enhanced", resources=res, gates=True)
        with self.assertRaisesRegex(ValueError, "分区"):
            assess(*args, repeat=1, deployment="standard", gates=True)

    def test_split_and_shared_readiness_never_mixed(self):
        check_layout({}, "standard")
        check_layout({"authFile": True, "iamFile": True}, "enhanced")
        self.assertEqual(set(ports("enhanced")) - set(ports("standard")), {"iamFile", "authFile"})
        for row, name in [({}, "enhanced"), ({"iamFile": True}, "standard"), ({}, "other")]:
            with self.assertRaises(ValueError):
                check_layout(row, name)

    @patch("direct_readiness.layout_file", return_value={})
    @patch("direct_readiness.pilot")
    def test_standard_runs_all_windows_and_requires_gates(self, pilot, _layout):
        def collect(folder, target, plan, **opts):
            self.assertFalse(opts["iam_file"] or opts["auth_file"])
            self.assertTrue(opts["gates"] and opts["http"])
            opts["guard"].completed += len(PLAN) if plan == PLAN else 1

        pilot.side_effect = collect
        with TemporaryDirectory() as tmp:
            launch(Path(tmp) / "pre", Path(tmp) / "run", full=True, linked=True, deployment="standard")
        self.assertEqual([call.args[2] for call in pilot.call_args_list], [PLAN, matrix(True)])


class ArchiveTest(unittest.TestCase):
    def test_shared_cold_and_dedicated_cold_are_distinct(self):
        from direct_campaign import direct_counts
        from direct_counts import EMPTY
        from single_host_matrix import verify_cold_calls

        counters = direct_counts(1, 0, 0, 0)
        counters.update(dict.fromkeys(EMPTY, 0))
        counters.update(
            members=0,
            bootstrap=0,
            authorityTotal=counters.pop("access"),
            businessBff=counters.pop("bff"),
            businessGateway=0,
            gets=50,
            hits=0,
        )
        calls = [{"kind": k, "metrics": counters} for k in ("directory", "public", "download", 0, 1, 2, 3, 0)]
        verify_cold_calls(calls, "standard")
        with self.assertRaises(ValueError):
            verify_cold_calls(calls, "enhanced")
        counters["fileAccess"] = 3
        with self.assertRaises(ValueError):
            verify_cold_calls(calls, "standard")

    def test_cannot_reuse_a_pair_or_swap_containers(self):
        from single_host_matrix import consecutive

        first = {"time": 1, "topology": {}, "services": {"auth": {"instance": "one"}}}
        consecutive(first, {**first, "time": 2})
        for other in (first, {**first, "time": 2, "services": {"auth": {"instance": "other"}}}):
            with self.assertRaises(ValueError):
                consecutive(first, other)

    def test_matrix_cannot_skip_readiness(self):
        from single_host_matrix import evaluate

        with self.assertRaisesRegex(ValueError, "就绪"):
            evaluate([], {}, deployment="standard", cache="hot", linked=False, phase="matrix")

    def test_first_pass_can_miss_but_recheck_must_hit(self):
        from direct_campaign import direct_counts
        from direct_counts import EMPTY
        from direct_prime import PAGES, verify_pages

        data = direct_counts(1, 0, 0, 0)
        data.update(dict.fromkeys(EMPTY, 0))
        data.update(members=0, bootstrap=0, authorityTotal=3, businessBff=0, businessGateway=0)
        rows = [
            {"kind": k, "metrics": {**data, "gets": 50 if i < 4 else 0, "hits": 0 if i < 4 else 50}}
            for i, k in enumerate(PAGES)
        ]
        verify_pages(rows, "standard", "hot")
        with self.assertRaises(ValueError):
            verify_pages(rows[:4], "standard", "hot")
        with self.assertRaises(ValueError):
            verify_pages(rows, "standard", "low")
        rows[-1]["metrics"].update(gets=1, hits=49)
        with self.assertRaisesRegex(ValueError, "回源"):
            verify_pages(rows, "standard", "hot")

    def test_low_cache_is_measured_across_the_four_pages(self):
        from direct_campaign import direct_counts
        from direct_counts import EMPTY
        from direct_prime import PAGES, verify_pages

        item = direct_counts(1, 0, 0, 0)
        item.update(dict.fromkeys(EMPTY, 0))
        item.update(members=0, bootstrap=0, authorityTotal=3, businessBff=0, businessGateway=0)
        rows = [
            {"kind": page, "metrics": {**item, "gets": 50 if page % 2 else 0, "hits": 0 if page % 2 else 50}}
            for page in PAGES
        ]
        verify_pages(rows, "standard", "low")
        rows[-1]["metrics"].update(gets=49, hits=1)
        with self.assertRaisesRegex(ValueError, "低命中"):
            verify_pages(rows, "standard", "low")

    def test_sample_cannot_be_substituted_for_matrix(self):
        from direct_campaign import single_host_sample

        self.assertEqual(single_host_sample(), [Window(mode, 20, 25, True) for mode in ("base", "mix", "base")])
        with self.assertRaisesRegex(ValueError, "不可合并"):
            assess([], "low", True, sample=True, full=True)
        with self.assertRaisesRegex(ValueError, "显式部署"):
            assess([], "low", True, sample=True)
