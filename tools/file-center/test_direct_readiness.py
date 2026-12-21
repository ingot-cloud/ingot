import unittest
from unittest.mock import patch

from direct_readiness import PLAN, attribution, verify, warm_rejections


def fixture():
    gates = {role: {"rejected": 0} for role in ("auth", "iam", "member")}
    return {
        "outcomes": [["photos", 0, 429, True], ["photos", 1, 429, False]],
        "timingUs": [["photos", 1, 20, 39], ["photos", 0, 50, 61]],
        "results": {"linked": {}, "photos": {"429": 2}, "public": {}, "directory": {}},
        "receiverGates": [gates, {**gates, "iam": {"rejected": 1}}],
        "authFile": True,
        "iamFile": True,
    }


class ReadinessTest(unittest.TestCase):
    def test_plan_is_separate_from_full_download_warmup(self):
        self.assertEqual([s.counts(0)["photos"] for s in PLAN], [24, 60, 180])
        self.assertEqual([s.counts(0)["members"] for s in PLAN], [60, 120, 450])
        for step in PLAN:
            with self.assertRaises(ValueError):
                step.counts(1)
        with self.assertRaises(ValueError):
            verify([])

    def test_correlates_by_kind_and_index_not_completion_order(self):
        data = attribution(fixture())
        self.assertEqual(data["receiverRejects"], {"auth": 0, "iam": 1, "member": 0})
        self.assertEqual(
            data["rejected"],
            [
                {"kind": "photos", "index": 0, "edge": True, "elapsedUs": 11},
                {"kind": "photos", "index": 1, "edge": False, "elapsedUs": 19},
            ],
        )

    def test_overlap_uses_scheduled_offsets_and_only_the_same_load(self):
        row = dict(
            fixture(),
            scenario="warm",
            linked=False,
            rate=25,
            seconds=1,
            verifiedBySlot=[1] * 5,
        )
        row["timingUs"] = []
        row["outcomes"] = []
        for kind, count in (("photos", 10), ("directory", 2), ("public", 5)):
            row["results"][kind] = {"200": count}
            for i in range(count):
                row["timingUs"].append([kind, i, 1, 130000])
                row["outcomes"].append([kind, i, 200, False])
        row["results"]["photos"] = {"200": 9, "429": 1}
        row["outcomes"][4] = ["photos", 4, 429, True]
        self.assertEqual(warm_rejections(row)["rejected"][0]["clientOverlap"], 1)
        with self.assertRaises(ValueError):
            warm_rejections({**row, "linked": True})

    def test_requires_one_valid_result_per_scheduled_request(self):
        for change in (
            {"outcomes": None},
            {"outcomes": []},
            {"timingUs": [["photos", 0, 0, 1]] * 2},
            {"outcomes": [["photos", 1, 429, False]] * 2},
            {"outcomes": [["photos", True, 429, False], ["photos", 0, 429, True]]},
            {"outcomes": [["photos", 0, 200, True], ["photos", 1, 429, False]]},
            {"outcomes": [["photos", 0, 0, False], ["photos", 1, 429, False]]},
            {"results": {**fixture()["results"], "photos": {"429": 1}}},
        ):
            with self.subTest(change=change), self.assertRaises(ValueError):
                attribution({**fixture(), **change})

    @patch("direct_readiness.audit")
    def test_even_successful_audits_cannot_hide_rejections_or_interleaving(self, audit):
        rows = [fixture() for _ in PLAN]
        with self.assertRaisesRegex(ValueError, "拒绝"):
            verify(rows)
        for row in rows:
            row["outcomes"] = [["photos", i, 200, False] for i in range(2)]
            row["results"]["photos"] = {"200": 2}
        with self.assertRaisesRegex(ValueError, "其他文件请求"):
            verify(rows)
        for row in rows:
            row["receiverGates"][1] = row["receiverGates"][0]
        audit.reset_mock()
        verify(rows)
        self.assertEqual(audit.call_count, len(PLAN))


class LaunchTest(unittest.TestCase):
    def setUp(self):
        from direct_readiness import ROLES

        self.starts = dict.fromkeys(ROLES, 150)
        self.gates = {
            r: {"active": 0, "accepted": 8} for r in ("auth", "iam", "member")
        }
        self.old = {
            "continuity": {"endMs": self.starts, "counts": {"members": 3}},
            "counters": {"members": 4},
            "receiverGates": [None, self.gates],
            "background": [None, {"run": "same"}],
        }
        self.fresh = {"startMs": self.starts.copy(), "counts": {"members": 7}}

    def test_no_handoff_after_restart_gap_traffic_or_background_change(self):
        from direct_readiness import same_epoch

        same_epoch(self.old, self.fresh, self.gates, {"run": "same"})
        for state, gates, run in [
            (
                {**self.fresh, "startMs": dict(self.starts, iamFile=151)},
                self.gates,
                "same",
            ),
            ({**self.fresh, "startMs": {}}, self.gates, "same"),
            ({**self.fresh, "counts": {"members": 8}}, self.gates, "same"),
            (self.fresh, {**self.gates, "auth": {"active": 1}}, "same"),
            (self.fresh, {**self.gates, "auth": {"active": 0, "accepted": 9}}, "same"),
            (self.fresh, self.gates, "other"),
        ]:
            with self.assertRaises(ValueError):
                same_epoch(self.old, state, gates, {"run": run})

    @patch("direct_readiness.layout_file", return_value={"layout": 1})
    @patch("direct_readiness.pilot")
    def test_preparation_failure_stops_before_warm_and_never_reuses_a_file(
        self, pilot, _layout
    ):
        from pathlib import Path
        from tempfile import TemporaryDirectory

        from direct_readiness import launch

        with TemporaryDirectory() as tmp:
            pre = Path(tmp) / "prep"
            out = Path(tmp) / "pressure"
            with self.assertRaises(ValueError):
                launch(pre, pre)
            pilot.assert_not_called()
            with self.assertRaisesRegex(ValueError, "准备尚未完成"):
                launch(pre, out)
            self.assertEqual(pilot.call_count, 1)
            pre.touch()
            with self.assertRaises(ValueError):
                launch(pre, out)
            self.assertEqual(pilot.call_count, 1)

    @patch("direct_readiness.validate_partition")
    @patch("direct_readiness.attribution", return_value={"rejected": []})
    @patch("direct_readiness.audit")
    def test_first_failed_step_does_not_advance_or_authorize_pressure(
        self, audit, attribution_mock, partition
    ):
        from direct_readiness import WARM, LaunchGuard

        guard = LaunchGuard({})
        row = {
            "authFile": True,
            "iamFile": True,
            "continuity": {**self.fresh, "endMs": self.starts},
            "receiverGates": [self.gates, self.gates],
            "counters": {"members": 0},
            "background": [{"run": "a"}, {"run": "a"}],
            "window": [1, 2],
        }
        audit.side_effect = ValueError("错误窗")
        with self.assertRaisesRegex(ValueError, "错误窗"):
            guard.accept(row)
        self.assertEqual(guard.completed, 0)
        audit.side_effect = None
        for i in range(len(PLAN)):
            guard.accept({**row, "window": [i + 1, i + 2]})
            self.assertEqual(audit.call_args.args[:2], (i, PLAN[i]))
        with self.assertRaisesRegex(ValueError, "窗口重叠"):
            guard.accept(row)
        warm = {**row, "window": [5, 65]}
        warm["continuity"] = {**self.fresh, "endMs": dict(self.starts, iam=152)}
        with self.assertRaisesRegex(ValueError, "窗内 JVM"):
            guard.accept(warm)
        warm["continuity"] = row["continuity"]
        attribution_mock.return_value = {"rejected": [1]}
        with self.assertRaisesRegex(ValueError, "拒绝"):
            guard.accept(warm)
        self.assertEqual(guard.completed, len(PLAN))
        attribution_mock.return_value = {"rejected": []}
        guard.accept(warm)
        audit.assert_called_with(0, WARM, warm, "hot")
        partition.assert_called_with(warm, {}, {"run": "a"})
        with self.assertRaisesRegex(ValueError, "重复预热"):
            guard.accept(warm)
