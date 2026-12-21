"""成员写入诊断的窗口校验、配对与时间块重采样。"""
import unittest

from assess_writes import (COUNT, KINDS, ORDER, SERIAL, download_rates, interval, percentile,
                           serial_summary, summarize, validate)


def window(name, elapsed=100, order=ORDER):
    active = name.startswith("load")
    # 调度、准备、排队、首字节、正文和校验耗时分别计入两个口径。
    sample = [1, 2, 1, elapsed - 6, 1, 1, elapsed, elapsed - 4, 90, 89, 60]
    intervals = [[i * 8000, (i + 1) * 8000] for i in range(8)]
    return dict(name=name, gateway="3s/3s", members=59 + order.index(name) * COUNT, requests=360,
                downloads=40 if active else 0, complete=40 if active else 0,
                lanes=[intervals] * 5 if active else [], verified=True,
                auth={kind: [[11, 9] for _ in range(COUNT)] for kind in KINDS},
                gap={kind: [5] * COUNT for kind in KINDS},
                snapshot={kind: [None] * COUNT for kind in KINDS},
                **{kind: [sample.copy() for _ in range(COUNT)] for kind in KINDS})


class WriteAssessmentTest(unittest.TestCase):
    def test_nearest_rank_and_fixed_seed(self):
        self.assertEqual(percentile(range(1, 121)), 114)
        self.assertEqual(interval([100] * COUNT, [115] * COUNT, draws=20), [15, 15])
        seq = list(range(1, COUNT + 1))
        self.assertEqual(interval(seq, seq, draws=50), interval(seq, seq, draws=50))

    def test_both_sides_and_both_clocks_are_independent(self):
        rows = [window(name, {"load1": 110, "b4": 92}.get(name, 100)) for name in ORDER]
        report = summarize(rows, draws=5)
        pairs = report["pairs"]
        self.assertEqual(len(pairs), 24)
        self.assertEqual([(v["base"], v["metric"], v["over"]) for v in pairs[:4]],
                         [("b3", "total", False), ("b4", "total", True),
                          ("b3", "http", True), ("b4", "http", True)])
        self.assertEqual(report["stability"]["b3/b4"]["status"], "variable")

    def test_no_excluding_failures_or_changing_baselines(self):
        cases = [lambda rows: rows.pop(), lambda rows: rows.reverse(),
                 lambda rows: rows[1]["list"].pop(), lambda rows: rows[2].update(verified=False),
                 lambda rows: rows[3].update(complete=39), lambda rows: rows[3]["lanes"].pop(),
                 lambda rows: rows[2].update(gateway="5m/30m"),
                 lambda rows: rows[1]["snapshot"]["receipt"].pop(),
                 lambda rows: rows[3]["snapshot"]["receipt"].__setitem__(0, 7),
                 lambda rows: rows[3].update(requests=359), lambda rows: rows[0].update(members=7),
                 lambda rows: rows[1]["receipt"][1].__setitem__(0, float("nan")),
                 lambda rows: rows[6]["create"][0].__setitem__(7, 97)]
        for idx, change in enumerate(cases):
            with self.subTest(case=idx), self.assertRaises(ValueError):
                rows = [window(name) for name in ORDER]
                change(rows)
                validate(rows)

    def test_baseline_drift_is_independent_from_pressure(self):
        rows = [window(name) for name in ORDER]
        rows[1] = window("b2", 112)
        report = summarize(rows, draws=4)
        self.assertTrue(all(not pair["over"] for pair in report["pairs"]))
        self.assertEqual(report["stability"]["b2/b3"]["status"], "unstable")
        self.assertEqual(report["stability"]["b2/b3"]["metric"], "http")
        self.assertEqual(report["stability"]["b2/b3"]["percent"], 12.5)

    def test_incomplete_attribution_keeps_slow_samples(self):
        rows = [window(name) for name in ORDER]
        for i in range(10):
            rows[3]["auth"]["receipt"][i] = None
            rows[3]["gap"]["receipt"][i] = None
            rows[3]["receipt"][i] = window("load1", 150)["receipt"][0]
        entry = summarize(rows, draws=4)["windows"]["load1"]["receipt"]
        self.assertEqual(entry["authMatched"], 110)
        self.assertEqual(entry["total"][1], 150)
        self.assertEqual(entry["residual"][1], 9)

    def test_snapshot_is_a_subset_of_the_auth_gap(self):
        rows = [window(name) for name in ORDER]
        rows[2]["snapshot"]["receipt"][:7] = [15] * 7
        rows[2]["gap"]["receipt"][:7] = [20] * 7
        entry = summarize(rows, draws=4)["windows"]["b3"]["receipt"]
        self.assertEqual(entry["snapshotMatched"], 7)
        self.assertEqual(entry["gapWithSnapshot"][0], 20)
        self.assertEqual(entry["gapWithoutSnapshot"][0], 5)

    def test_lanes_cover_the_window_with_no_overlap_on_one_stream(self):
        self.assertEqual(download_rates(window("load1")), [8] * 5)
        for start, end in [(1, 8000), (-250, 8001), (-250, -500), (-250, float("nan"))]:
            row = window("load2")
            row["lanes"][0][0] = [start, end]
            with self.subTest(start=start, end=end), self.assertRaises(ValueError):
                download_rates(row)

    def test_serial_uses_wall_clock_and_keeps_all_pairs(self):
        rows = []
        for i, name in enumerate(SERIAL):
            count = 12 if name.startswith("sload") else 0
            rows.append(dict(name=name, members=50 + 12 * i, verified=True, requests=36,
                             downloads=count, complete=count, chain=[[151 + i, 90, 20, 40]] * 12))
        report = serial_summary(rows)
        self.assertEqual(report["load"]["chain"], 153)
        self.assertEqual(report["base"]["chain"], 154)
        with self.assertRaises(ValueError):
            serial_summary(rows[:-1])
        rows[1]["chain"][0] = [149, 90, 20, 40]
        with self.assertRaises(ValueError):
            serial_summary(rows)

    def test_difference_precedes_percentile(self):
        rows = [window(name) for name in ORDER]
        for i, sample in enumerate(rows[2]["create"]):
            sample[9], sample[10] = (70, 30) if i < 60 else (80, 70)
        report = summarize(rows, draws=4)
        self.assertEqual(report["windows"]["b3"]["create"]["outsideMvc"][1], 40)


if __name__ == "__main__":
    unittest.main()
