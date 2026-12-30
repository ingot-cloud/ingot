import unittest

from group_load_capacity import demand


def series(points):
    return {"fields": ["usage_usec", "elapsedMs"], "rows": [[y, x] for x, y in points]}


class GroupLoadCapacityTest(unittest.TestCase):
    def test_exact_window_allows_counter_offset_and_matches_at_target(self):
        points = [(i * 5000 + 425, 8012 + i * 21000000) for i in range(13)]
        self.assertEqual({"startMs": 425, "peakCores": 4.2, "coresAt70Percent": 6},
                         demand(series(points)))

    def test_interpolates_at_both_window_edges(self):
        points = [(0, 0), (3000, 0), (8000, 5000000)]
        points += [(t, (t - 3000) * 1000) for t in range(13000, 63000, 5000)]
        points += [(61500, 58500000), (65500, 64500000), (73000, 64500000)]
        peak = demand(series(points))
        self.assertEqual(5500, peak["startMs"])
        self.assertEqual(1.0333, peak["peakCores"])
        self.assertEqual(2, peak["coresAt70Percent"])

    def test_does_not_invent_missing_samples(self):
        self.assertIsNone(demand(series([])))
        self.assertIsNone(demand(series([(0, 100), (5000, 130)])))
        for values in ([(0, 0), (0, 1)], [(0, 9), (10, 3)], [(0, 0), (11000, 100)], [(True, 0)]):
            with self.assertRaises(ValueError):
                demand(series(values))
        for sample in ({"fields": ["elapsedMs", "usage_usec"], "rows": [[1]]},
                       {"fields": ["elapsedMs", "usage_usec", "elapsedMs"], "rows": []}):
            with self.assertRaises(ValueError):
                demand(sample)
