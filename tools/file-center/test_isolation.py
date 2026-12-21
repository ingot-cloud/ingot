import unittest
from copy import deepcopy
from unittest.mock import patch

from affinity import GROUPS, affinity, cpuset, validate_layout
from db_waits import summarize
from isolation import assignments, verify


class IsolationTest(unittest.TestCase):
    def setUp(self):
        self.layout = {name: [i] for i, name in enumerate(GROUPS)}
        self.layout["business"].extend([8, 9])
        self.before = {"time": 10, "topology": self.layout, "services": {
            name: dict(effective=cpus, usage_usec=100, cpuWaitUs=10, memory=1, swap=0,
                       instance="a"*64, restarts=0, oom=0, oom_kill=0, throttled_usec=0, max=0)
            for name, cpus in assignments(self.layout).items()}}
        self.after = deepcopy(self.before)
        self.after["time"] = 80
        for item in self.after["services"].values():
            item["usage_usec"] += 1
        self.windows = [{"window": [15, 75], "profile": {"topology": self.layout, "fileBackground": False},
                         "affinity": {k: self.layout[k] for k in ("businessLoad", "fileLoad")}}]

    def test_invalid_layout(self):
        self.assertEqual([0, 1, 2, 5], cpuset("0-2,5"))
        for cpus in [[], [1, 1], [False], [-1], [0], [8], "2"]:
            with self.assertRaises(ValueError):
                validate_layout(dict(self.layout, storage=cpus))
        with self.assertRaises(ValueError):
            validate_layout({})

    def test_role_drift(self):
        verify(self.before, self.after, self.windows)
        for key, value in (("oom", 1), ("restarts", 1), ("instance", "b"*64), ("throttled_usec", 1),
                           ("effective", [7]), ("usage_usec", 99), ("cpuWaitUs", 1)):
            changed = deepcopy(self.after)
            changed["services"]["file"][key] = value
            with self.assertRaises(ValueError):
                verify(self.before, changed, self.windows)
        self.after["time"] = 70
        with self.assertRaises(ValueError):
            verify(self.before, self.after, self.windows)

    def test_load_drift(self):
        with patch("os.sched_getaffinity", return_value={0}, create=True):
            with self.assertRaises(RuntimeError):
                affinity(self.layout, "businessLoad")
        self.windows[0]["affinity"]["businessLoad"] = self.layout["fileLoad"]
        with self.assertRaises(ValueError):
            verify(self.before, self.after, self.windows)

    def test_shared_stats(self):
        samples = [dict(time=t, Innodb_row_lock_waits=0, Innodb_row_lock_time=0, Threads_running=2,
                        Uptime=t, mysqlSelects=t * 10, mysqlSelectPs=t * 95000000,
                        redisCalls=t * 4, redisUs=t * 5) for t in range(0, 31, 2)]
        stats = summarize(samples, 0, 30)
        self.assertEqual(9.5, stats["mysqlSelectMeanUs"])
        self.assertEqual(1.25, stats["redisMeanUs"])
        self.assertEqual(300, stats["mysqlSelects"])
        self.assertEqual(120, stats["redisCalls"])
        samples[3]["redisCalls"] = 0
        with self.assertRaises(ValueError):
            summarize(samples, 0, 30)
        del samples[3]["redisCalls"]
        with self.assertRaises(ValueError):
            summarize(samples, 0, 30)

    def test_waits_coverage(self):
        samples = [dict(time=t, Innodb_row_lock_waits=t, Innodb_row_lock_time=t*2, Threads_running=3,
                        Uptime=10+t) for t in range(1, 30, 2)]
        self.assertEqual(56, summarize(samples, 0, 30)["lockWaitMs"])
        with self.assertRaises(ValueError):
            summarize(samples[4:], 0, 30)
        samples[3]["Uptime"] = 0
        with self.assertRaises(ValueError):
            summarize(samples, 0, 30)

    def test_evidence_pair(self):
        from accept_isolated import check_pair, validate_resources
        hot = {"before": self.before, "after": self.after,
               "cold": {"profile": {"authHeapMiB": 448, "clock": "CLOCK_MONOTONIC timerfd"}}}
        low = deepcopy(hot)
        low["before"]["time"] = 81
        with self.assertRaises(ValueError):
            check_pair(hot, low)
        low["before"]["services"]["file"]["instance"] = "b"*64
        check_pair(hot, low)
        low["cold"]["profile"]["fetchMode"] = "cors"
        with self.assertRaises(ValueError):
            check_pair(hot, low)
        hot["cold"]["profile"]["fetchMode"] = "cors"
        check_pair(hot, low)
        low["before"]["services"]["auth"]["instance"] = "c"*64
        with self.assertRaises(ValueError):
            check_pair(hot, low)
        names = ("auth", "iam", "file", "fileAuth", "fileIam")
        sample = dict(duration=60, dbWaits=dict(sampleSeconds=57, peakRunning=2, lockWaitMs=0, lockWaits=0),
                      server={k+"Gc": dict(count=1, totalMs=2) for k in names}, peaks={k: [50] for k in names})
        validate_resources(sample)
        sample["server"]["authGc"]["totalMs"] = -1
        with self.assertRaises(ValueError):
            validate_resources(sample)
