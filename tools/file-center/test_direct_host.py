import unittest
from unittest.mock import patch

from assess_pilot import assess
from direct_campaign import matrix, supplemental
from direct_host import CPUS, SIZES, check_host, check_sets, report
from direct_readiness import PLAN, LaunchGuard, launch


def samples():
    return [
        [
            1_000_000_000 + 100_000_000 * i,
            2_000_000_000 + 100_000_000 * i,
            1000,
            125,
            3,
            *[n * i for n in (50, 10, 20, 10, 80, 20, 10, 8, 5)],
        ]
        for i in range(23)
    ]


class HostTest(unittest.TestCase):
    def test_counter_interval_and_timebase(self):
        rows = [{"window": [1.05, 3.05], "seq": 0, "seconds": 2, "scenario": "mix"}]
        result = report(rows, samples())[0]
        self.assertEqual(result["snapshots"], 20)
        self.assertEqual(result["vm"]["cpuNs"], 47500)
        self.assertEqual(result["vm"]["ipc"], 2)
        self.assertEqual(result["vm"]["pCpuPct"], 50)
        with self.assertRaisesRegex(ValueError, "首尾"):
            report(rows, samples()[:-2])

    def test_no_reset_bad_clock_or_gap(self):
        for key, value in [
            (0, 1),
            (1, 1),
            (2, 9_000_000),
            (4, 4),
            (7, 0),
            (10, 0),
            (13, False),
        ]:
            data = samples()
            data[12][key] = value
            with self.assertRaises(ValueError):
                check_host(data)
        with self.assertRaises(ValueError):
            check_host(samples()[:4] + samples()[10:])

    def test_missing_or_reordered_working_set(self):
        data = [
            [i, core, size, 4096 if size else 65536, 1000 * i + 100 * j, 10, 15, 16]
            for i, core in enumerate(CPUS)
            for j, size in enumerate(SIZES)
        ]
        check_sets(data)
        for bad in [
            data[1:],
            data[:3] + data[:1] + data[4:],
            data[:-1] + [data[-1][:-1] + [1]],
        ]:
            with self.assertRaises(ValueError):
                check_sets(bad)


class MatrixTest(unittest.TestCase):
    @patch("direct_readiness.layout_file", return_value={})
    @patch("direct_readiness.pilot")
    def test_full_launch_uses_exact_plans_and_separate_prep(self, pilot, _layout):
        from pathlib import Path
        from tempfile import TemporaryDirectory

        def measure(folder, path, plan, **kw):
            guard = kw["guard"]
            guard.completed += len(PLAN) if plan == PLAN else 1

        pilot.side_effect = measure
        with TemporaryDirectory() as tmp:
            pre, out = Path(tmp) / "pre", Path(tmp) / "out"
            launch(pre, out, full=True, cache="low", linked=True)
            first, second = pilot.call_args_list
            self.assertEqual(first.args[2], PLAN)
            self.assertEqual(second.args[2], matrix(True))
            self.assertEqual(len(second.args[2]), 51)
            self.assertIs(first.kwargs["guard"], second.kwargs["guard"])
            self.assertEqual(second.kwargs["guard"].cache, "low")
            self.assertTrue(second.kwargs["guard"].warm.linked)
            for kwargs in [
                {"full": True, "warm_only": True},
                {"linked": True},
                {"cache": "low"},
            ]:
                with self.assertRaises(ValueError):
                    launch(pre, out, **kwargs)

    def test_cannot_mix_shared_short_and_matrix(self):
        with self.assertRaises(ValueError):
            LaunchGuard({}, cache="cold")
        with self.assertRaisesRegex(ValueError, "双专池"):
            assess([], "hot", False, full=True)
        with self.assertRaisesRegex(ValueError, "不可合并"):
            assess([], "hot", False, full=True, baseline=True)

    def test_supplemental_is_independent_and_only_two_rps(self):
        for linked in (True, False):
            a, b = supplemental(linked)
            self.assertEqual(a, b)
            self.assertIsNot(a, b)
            self.assertEqual(len(a), 15)
            self.assertTrue(
                all((w.rate, w.seconds, w.linked) == (2, 60, linked) for w in a)
            )
            self.assertEqual(
                [i for i, w in enumerate(a) if w.mode == "base"], [0, 7, 14]
            )
            self.assertEqual(a, a[::-1])
        opts = {"gates": True, "iam_file": True, "auth_file": True}
        for repeat in (0, True, 3, 1.0):
            with self.assertRaisesRegex(ValueError, "轮次无效"):
                assess([], "low", True, repeat=repeat, **opts)
        with self.assertRaisesRegex(ValueError, "双专池"):
            assess([], "low", True, repeat=1)
        with self.assertRaisesRegex(ValueError, "不可合并"):
            assess([], "low", True, repeat=2, full=True, **opts)
        with self.assertRaisesRegex(ValueError, "窗口数错误"):
            assess([{}] * 16, "low", True, repeat=2, **opts)


class ControlTest(unittest.TestCase):
    @patch("direct_host.report")
    def test_only_compare_equal_duty_and_original_order(self, compute):
        from direct_host import NS, control

        periods = []
        for i, kib in enumerate((0, 16, 32768, 32768, 16, 0)):
            counts = [12 * NS, 8192, 0] if kib else [100, 0, 0]
            periods.append([i, kib, (i * 24 + 1) * NS, *counts, *counts])
        control([], [], periods)
        self.assertEqual(compute.call_args.args[0][0]["window"], [2, 24])
        for i, j, x in [
            (1, 1, 0),
            (2, 2, 5),
            (3, 3, 5 * NS),
            (4, 8, 130),
            (5, 4, 1024),
        ]:
            with self.subTest(i=i):
                bad = [r.copy() for r in periods]
                bad[i][j] = x
                with self.assertRaises(ValueError):
                    control([], [], bad)

    def test_summary_preserves_both_sides_and_linked_counts(self):
        from direct_replay import totals

        ok = {"growthPct": 10, "over": False}
        over = {"growthPct": 11, "over": True}
        raw = [
            {
                "observations": [[], []],
                "verifiedBySlot": [2, 1],
                "outcomes": [["linked"], ["photos"]],
            }
        ]
        result = totals(
            raw,
            {
                "complete": True,
                "errors": {},
                "timingPassed": False,
                "checks": [
                    {
                        "index": 4,
                        "baselines": [3, 5],
                        "stability": {"a": {"band": "unstable"}},
                        "sides": [{"a": ok, "b": ok}, {"a": over, "b": ok}],
                    }
                ],
            },
        )
        self.assertEqual(result["fileSamples"], 1)
        self.assertEqual(result["linkedSamples"], 1)
        self.assertEqual(result["comparisons"], 4)
        self.assertEqual(result["excess"], 1)
        self.assertEqual(result["stablePressureWindows"], 0)
        self.assertEqual(result["stableWithExcess"], 0)
        self.assertEqual(result["excessByMetric"], {"a": 1, "b": 0})
        self.assertEqual(result["worst"]["baseline"], 5)
        self.assertEqual(result["unstablePairs"], 1)
        self.assertFalse(result["timingPassed"])

    def test_scenario_matches_both_sides_and_normalizes_time(self):
        from direct_replay import by_scenario

        rows = [{"scenario": key} for key in ("base", "mix", "base")]
        host = [
            {
                "vm": {
                    "elapsedNs": t,
                    "cpuNs": 3 * t,
                    "instructions": n,
                    "pCpuPct": p,
                    "ipc": 1.0,
                }
            }
            for t, n, p in [(1, 5, 80), (2, 18, 60), (3, 21, 90)]
        ]
        check = {
            "index": 1,
            "baselines": [0, 2],
            "sides": [
                {"a": {"growthPct": 12, "over": True}},
                {"a": {"growthPct": -4, "over": False}},
            ],
        }
        result = by_scenario(rows, {"checks": [check]}, host)["mix"]
        self.assertEqual(result["medianGrowthPct"], 4)
        self.assertEqual(result["medianDeltaGips"], 3)
        self.assertEqual(result["medianDeltaPPercentagePoints"], -25)
        self.assertEqual(result["medianDeltaCpuSecondsPerSecond"], 0)
        self.assertEqual(result["excess"], 1)
        with self.assertRaisesRegex(ValueError, "窗口数不符"):
            by_scenario(rows, {"checks": [check]}, host[:-1])

    def test_cold_uses_original_counters_without_rewriting(self):
        from direct_counts import EMPTY
        from direct_replay import verify_cold

        m = {
            **dict.fromkeys(EMPTY, 0),
            "control": 1,
            "batch": 1,
            "session": 1,
            "gateway": 0,
            "transfer": 1,
            "businessAccess": 0,
            "fileAccess": 3,
            "fileBff": 0,
            "businessSession": 0,
            "businessBff": 0,
            "businessGateway": 0,
            "members": 0,
            "bootstrap": 0,
            "authorityTotal": 3,
            "businessBatch": 0,
            "fileMembers": 0,
            "fileBootstrap": 0,
            "gets": 50,
            "hits": 0,
        }
        verify_cold(m)
        self.assertNotIn("bff", m)
        for key in [
            "access",
            "bff",
            "businessBatch",
            "businessSession",
            "fileAccess",
            "gets",
        ]:
            with self.subTest(key=key), self.assertRaises(ValueError):
                verify_cold({**m, key: 1})

    def test_failed_host_is_reproduced_and_cannot_substitute_a_good_run(self):
        from direct_replay import verify_rejection

        rows = [{"window": [1.05, 3.05], "seq": 0, "seconds": 2, "scenario": "mix"}]
        raw = samples()
        expected = {"error": "宿主计时异常"}
        with self.assertRaisesRegex(ValueError, "未复现"):
            verify_rejection(rows, raw, None, expected)
        raw[4][2] = 5000001
        verify_rejection(rows, raw, None, expected)
        with self.assertRaisesRegex(ValueError, "原因不一致"):
            verify_rejection(rows, raw, None, {"error": "其他"})


class BackgroundTest(unittest.TestCase):
    @patch("direct_affinity.affinity")
    @patch("direct_affinity.check_group")
    def test_only_retry_missing_background_file(self, _check, _affinity):
        import json
        import os
        import time
        from pathlib import Path
        from tempfile import TemporaryDirectory

        from direct_affinity import sample

        with TemporaryDirectory() as folder:
            path = Path(folder) / "now"
            point = {"timeNs": time.monotonic_ns(), "blocks": 512}
            path.write_text(json.dumps(point))
            opener = os.open
            attempts = []

            def interrupted(*args):
                attempts.append(args)
                if len(attempts) < 3:
                    raise FileNotFoundError
                return opener(*args)

            with patch("direct_affinity.os.open", side_effect=interrupted):
                self.assertEqual(sample({}, path), point)
            self.assertEqual(len(attempts), 3)
            with patch(
                "direct_affinity.os.open", side_effect=FileNotFoundError
            ) as missing:
                with self.assertRaisesRegex(ValueError, "未收到"):
                    sample({}, path)
                self.assertEqual(missing.call_count, 3)
            with patch(
                "direct_affinity.os.open", side_effect=PermissionError
            ) as denied:
                with self.assertRaises(PermissionError):
                    sample({}, path)
                self.assertEqual(denied.call_count, 1)
            path.write_text("{")
            with self.assertRaises(json.JSONDecodeError):
                sample({}, path)
            path.write_text('{"timeNs": 0}')
            with self.assertRaisesRegex(ValueError, "已失效"):
                sample({}, path)
            alias = path.with_name("alias")
            alias.symlink_to(path)
            with self.assertRaises(OSError):
                sample({}, alias)
            with self.assertRaisesRegex(ValueError, "普通文件"):
                sample({}, path.parent)


class StabilityTest(unittest.TestCase):
    def test_baseline_has_no_pressure_comparisons(self):
        from direct_replay import totals

        result = totals(
            [],
            {
                "baseline": True,
                "stable": False,
                "complete": True,
                "errors": {},
                "checks": [{"results": {"a": {"spreadPct": x}}} for x in (10, 10.01)],
            },
        )
        self.assertEqual(result["unstablePairs"], 1)
        self.assertEqual(result["baselineSpreads"], [10, 10.01])
        self.assertNotIn("excess", result)
