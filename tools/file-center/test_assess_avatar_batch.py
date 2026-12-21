"""头像批次样本完整性、工作量等价和存储计数回归。"""
import unittest

from assess_avatar_batch import PROFILES, ROUNDS, SIZES, batches, display


def fixture():
    sql = [["insert.fw_file_nonce", 10], ["select.fw_file_reference", 20], ["commit", 30]]
    return [dict(profile=p, round=i, n=n, status=200, reads=1, bytes=2000, parses=counts[0],
                 lookups=counts[1], order=f"{n:064x}", digest=f"{n + 1:064x}", queries=3, sql=sql,
                 first=50, total=60, readNs=80000, elapsed=90000, parseNs=10 if counts[0] else 0, cpu=70000)
            for p, counts in PROFILES.items() for i in range(ROUNDS)
            for n in (reversed(SIZES) if i % 2 else SIZES)]


def pages():
    return [dict(step=i, cold=i % 2 == 0, valid=50, timings=list(range(100, 150)),
                 delta=[1, 1, 1, 1, 50, 0, 0, 0, 50] if not i % 2 else [1, 1, 1, 1, 0, 50, 0, 0, 0])
            for i in range(40)]


class TestBatch(unittest.TestCase):
    def test_order_and_authorization(self):
        rows = fixture()
        self.assertEqual(batches(rows)["on"][50]["samples"], ROUNDS)
        rows[1]["reads"] = 2
        with self.assertRaisesRegex(ValueError, "来源"):
            batches(rows)
        with self.assertRaisesRegex(ValueError, "正反序"):
            batches(rows[:-1])

    def test_rule_and_content_drift(self):
        for change, expected in [({"digest": "0" * 64}, "摘要"), ({"queries": 4}, "SQL"),
                                 ({"parses": 2}, "解析")]:
            rows = fixture()
            rows[-1].update(change)
            with self.assertRaisesRegex(ValueError, expected):
                batches(rows)

    def test_warm_get_and_cold_deletion(self):
        rows = pages()
        self.assertEqual(display(rows)["warm"]["images"], 1000)
        rows[1]["delta"][4] += 1
        with self.assertRaisesRegex(ValueError, "存储"):
            display(rows)
        with self.assertRaisesRegex(ValueError, "窗口"):
            display(rows[1:])

    def test_first_image_threshold_is_independent_of_last(self):
        rows = pages()
        for r in rows:
            r["timings"] = [501] * 50
        self.assertTrue(display(rows)["warm"]["over"])
        self.assertFalse(display(rows)["cold"]["over"])
        rows[0]["timings"].pop()
        with self.assertRaisesRegex(ValueError, "缺失"):
            display(rows)
