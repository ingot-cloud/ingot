import unittest

from direct_cpu import compare, snapshot


class CpuTest(unittest.TestCase):
    def test_thread_reuse_and_exits_are_not_billed_to_replacement(self):
        aliases = {}
        before = snapshot(
            "801 675 http 100 5 8 7 6 5\n900 690 compiler 1 2 3 4 5 6", aliases
        )
        after = snapshot(
            "801 675 http 108 7 9 8 7 7\n900 701 compiler 1 1 1 1 1 1", aliases
        )
        self.assertTrue(set(after) == {"1", "3"})
        out = compare(before, after)
        self.assertEqual(out["gone"], 1)
        self.assertEqual(out["started"], 1)
        self.assertEqual(
            out["groups"],
            {
                "http": {
                    "runNs": 8,
                    "waitNs": 2,
                    "slices": 1,
                    "migrations": 1,
                    "voluntary": 1,
                    "involuntary": 2,
                }
            },
        )
        after["1"][0] = "vm"
        with self.assertRaises(ValueError):
            compare(before, after)

    def test_rejects_names_duplicate_partial_and_reversed_samples(self):
        raw = "21 10 http 8 7 6 5 4 3"
        for text in [
            "",
            raw + "\n" + raw,
            raw[:-2],
            raw.replace("http", "private"),
            raw + " 1",
        ]:
            with self.assertRaises(ValueError):
                snapshot(text, {})
        a = snapshot(raw, {})
        for v in [2, -1, True]:
            with self.assertRaises(ValueError):
                compare(a, {"1": ["http", 8, 7, 6, 5, 4, v]})

    def test_startup_must_share_its_last_resource_boundary_with_warmup(self):
        from direct_cpu import report

        for boundaries in [None, [], [{"time": 2}]]:
            with self.assertRaisesRegex(ValueError, "边界"):
                report(
                    [{}],
                    {"samples": [{"time": 1}]},
                    startup=[{}],
                    boundaries=boundaries,
                )
