"""查单分段、时间边界和独立基线。"""
import unittest

from assess_receipts import TAIL, assess, callbacks, split_request, window
from assess_writes import COUNT, TRACE_ORDER, validate
from match_receipt_sql import PATTERN
from test_assess_writes import window as business_window


def sample():
    # IAM 的 30 ms 含 10 ms 的第二次鉴权。
    return [[5, 25, 20000, 13000, 1, 120, 16, 6500, 1, 320, 1500, 15, 1100, 500],
            [35, 15, 10000, 6200, 1, 80, 12, 3200, 1, 260, 800, 10, 700, 300],
            [30, 20, 30000, 7300, 4, 260, 14, 5400, 0, 0, 1200, 12, 900, 400]]


def fixture(name):
    row = business_window(name, order=TRACE_ORDER)
    row.update(gateway="5m/30m", trace=[sample() for _ in range(COUNT)], sql=[])
    for parts in row["trace"]:
        commands = []
        for stage, kind in zip(parts, ("bff", "access", "iam")):
            stage[7] = 400 * stage[6]
            stage[10] = 100 * stage[6]
            stage[12] = 100 * PATTERN[kind].count("select")
            stage[13] = 100
            commands.append([[400, 100] for _ in range(stage[6])])
        row["sql"].append(commands)
    return row


class ReceiptTest(unittest.TestCase):
    def test_browser_interval_and_account_controls(self):
        rows = [fixture(n) for n in TRACE_ORDER]
        for idx, row in enumerate(rows):
            row["account"] = "same" if idx < 5 else "different"
            row["callbacks"] = [[300, 100, 600, 0, 0, 0] for _ in range(COUNT)]
        rows[-1]["callbacks"][-1][5] = 2
        result = assess(rows, draws=5)["windows"]["b6"]["callbacks"]
        self.assertEqual(result["withLongTask"], 1)
        self.assertEqual(result["settle"]["tailMean"], .6)
        self.assertEqual(result["encrypted"], 0)
        rows[-1]["account"] = "same"
        with self.assertRaisesRegex(ValueError, "账号"):
            assess(rows, draws=5)
        row = rows[0]
        row["callbacks"][0][0] += 100
        with self.assertRaisesRegex(ValueError, "区间"):
            callbacks(row)
        row["callbacks"].pop()
        with self.assertRaisesRegex(ValueError, "缺样"):
            callbacks(row)

    def test_nested_access_is_counted_once(self):
        row = fixture("b1")
        result = split_request(sample(), row["receipt"][0])["auth"]
        self.assertEqual(result["wall"], 30000)
        self.assertEqual(result["iamWithoutAccess"], 20000)
        self.assertEqual(result["outside"], 46000)
        self.assertEqual(result["driverMinusServer"], 7400)
        self.assertEqual(result["maxStatement"], 500)
        self.assertEqual(result["dispatchAll"], 60)

    def test_fixed_order_and_no_shared_baseline(self):
        rows = [fixture(n) for n in TRACE_ORDER]
        with self.assertRaises(ValueError):
            validate(rows)
        report = assess(rows, draws=4)
        self.assertEqual(len(report["pairs"]), 24)
        self.assertEqual({(p["load"], p["base"]) for p in report["pairs"]},
                         {("load1", "b3"), ("load1", "b4"), ("load2", "b5"), ("load2", "b6")})
        self.assertEqual(len(report["stability"]), 5)
        with self.assertRaises(ValueError):
            assess(rows[:-1], draws=4)

    def test_tail_uses_http_order_and_includes_p95(self):
        row = fixture("b3")
        self.assertEqual(TAIL, 7)
        for i in range(TAIL):
            row["receipt"][i][7] += 10
            row["trace"][i][0][3] = 10000
        row["trace"][0][1][-4:] = [None] * 4
        for pair in row["sql"][0][1]:
            pair[1] = None
        v = window(row)["auth"]["tail"]
        self.assertEqual(v["cpu"]["n"], 7)
        self.assertEqual(v["cpu"]["mean"], 16.2)
        self.assertEqual(v["server"]["n"], 6)
        self.assertEqual(v["http"]["mean"], 106)

    def test_driver_and_server_details_must_agree_with_the_trace(self):
        for pair in ([600, 100], [400, 90], [400, None], [400, 500]):
            row = fixture("b1")
            row["sql"][0][1][0] = pair
            with self.subTest(pair=pair), self.assertRaises(ValueError):
                window(row)

    def test_plan_and_http_can_choose_different_requests(self):
        row = fixture("b2")
        for seq in range(TAIL):
            row["receipt"][seq][6] += 10
            row["receipt"][seq][5] += 10
        plan = window(row)["planned"]
        self.assertEqual(plan["index"], 0)
        self.assertEqual(plan["overlap"], 0)
        self.assertEqual(plan["atP95"]["total"], 110)
        self.assertEqual(plan["atP95"]["verify"], 11)
        self.assertEqual(plan["atP95"]["http"], 96)

    def test_broken_or_partial_trace_is_rejected(self):
        cases = [lambda t: t.pop(), lambda t: t[0].pop(), lambda t: t[1].__setitem__(1, -1),
                 lambda t: t[0].__setitem__(4, 0), lambda t: t[1].__setitem__(0, 1),
                 lambda t: t[2].__setitem__(2, 80000), lambda t: t[0].__setitem__(3, 21000),
                 lambda t: t[1].__setitem__(10, None), lambda t: t[0].__setitem__(10, 7000),
                 lambda t: t[2].__setitem__(12, 2000), lambda t: t[1].__setitem__(1, float("nan"))]
        for index, mutate in enumerate(cases):
            row = fixture("b1")
            mutate(row["trace"][0])
            with self.subTest(index=index), self.assertRaises(ValueError):
                window(row)

    def test_missing_sequence_and_lab_ttl_are_rejected(self):
        for change in [dict(trace=[sample()] * 119), dict(gateway="3s/3s")]:
            with self.assertRaises(ValueError):
                window({**fixture("b1"), **change})


if __name__ == "__main__":
    unittest.main()
