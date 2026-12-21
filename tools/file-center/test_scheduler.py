import unittest

from scheduler import delta, snapshot


class SchedulerTest(unittest.TestCase):
    def test_use_total_slices_and_elapsed(self):
        before = dict(time=0, threads={"1-45": [10, 0, 5], "3-62": [0, 200, 1]})
        after = dict(time=1000000000, threads={"1-45": [1000010, 10000, 7], "3-62": [0, 5200, 2]})
        self.assertEqual(delta(before, after), dict(threads=2, seconds=1, cpuMs=1, waitMs=.015,
                                                  slices=3, waitUsPerSlice=5))

    def test_invalid_samples(self):
        before = dict(time=0, threads={"1-45": [1, 1, 1]})
        self.assertIsNone(delta(before, dict(time=1, threads=before["threads"]))["waitUsPerSlice"])
        for sample in ({"1-46": [5, 4, 2]}, {"1-45": [0, 1, 2]}, {"1-45": [5, 4, 1]}):
            with self.assertRaises(ValueError):
                delta(before, dict(time=1, threads=sample))
        with self.assertRaises(ValueError):
            snapshot("ingot")
