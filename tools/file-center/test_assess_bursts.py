"""突发负载的时序、完整性和业务资源预留。"""
import unittest

from assess_bursts import POOLS, RECEIVERS, SERIES, arrivals, assess, downloads, pools


def window(name):
    tuned = name in SERIES[2:]
    rows = [[i, j, k, 100, 50000, 1] for i in range(750) for k in (0, 1)
            for j in range(6 if i % 125 == 100 else 1)]
    network = [[k, i * 40000 + 100, i * 40000 + 200, i * 40000 + 49000]
               for i, _, k, *_ in rows] if name != "peak" else []
    plan = {"slots": {s: {k: [16, 12, 2, 2] for k in ("requests", "jdbc", "redis")}
                      for s in RECEIVERS}, "replicas": 1, "databaseLimit": 151, "clientsLimit": 10000,
            "businessPools": {s: 12 for s in (*POOLS, "gateway", "security", "bff")}}
    samples = {s: [[t, {"biz.request": [0, 8, 104], "biz.dispatch": [0, 50, 104]}]
                   for t in range(1000, 31000, 1000)] for s in (*POOLS, "security") if tuned or s != "security"}
    system = [[t, dict(Threads_connected=20, connected_clients=10, blocked_clients=0,
                       evicted_keys=0, rejected_connections=0, Innodb_row_lock_time=0,
                       Innodb_row_lock_waits=0, Slow_queries=0, ping=10, cpu={"iam": 8},
                       disk=t, rx=t, tx=t)] for t in range(0, 31000, 1000)]
    files = [[i, t, t + 8000, 200, 67108864, 1] for i in range(5) for t in range(-1000, 30000, 8000)]
    return dict(name=name, durationMs=30010, rows=rows, network=network, plan=plan,
                pools=samples, system=system, downloads=files if name == "mix" else [])


class BurstTest(unittest.TestCase):
    def test_failed_controls_are_retained(self):
        rows = [window(name) for name in SERIES]
        rows[1]["pools"]["auth"][1][1]["biz.request"][1] = 20
        report = assess(rows)
        self.assertEqual(report["peak"]["issues"], ["business"])
        self.assertEqual(report["uncached"]["issues"], ["auth.biz.request"])
        self.assertEqual(report["mix"]["mibPerSec"], 40)
        self.assertFalse(report["mix"]["issues"])
        rows[-1]["plan"]["slots"]["iam"]["jdbc"][1] -= 1
        with self.assertRaisesRegex(ValueError, "配置"):
            assess(rows)

    def test_duplicates_and_missing_network(self):
        row = window("before")
        row["rows"][0] = row["rows"][1]
        with self.assertRaisesRegex(ValueError, "突发"):
            arrivals(row)
        row = window("mix")
        row["network"].pop()
        with self.assertRaisesRegex(ValueError, "网络"):
            arrivals(row)

    def test_replica_and_fixed_overhead_are_counted(self):
        rows = [window(name) for name in SERIES]
        for row in rows:
            row["plan"]["databaseLimit"] = 105
        mix = assess(rows)["mix"]
        self.assertEqual(mix["mysqlBound"], 102)
        self.assertEqual(mix["mysqlPlan"], 108)
        self.assertIn("mysql", mix["issues"])
        del rows[0]["plan"]["businessPools"]["file2"]
        with self.assertRaisesRegex(ValueError, "清单"):
            pools(rows[0])

    def test_download_failures_and_overlap(self):
        row = window("mix")
        row["downloads"][0][-1] = 0
        with self.assertRaisesRegex(ValueError, "摘要"):
            downloads(row)
        row["downloads"][0][-1] = 1
        row["downloads"][1][1] -= 2
        with self.assertRaisesRegex(ValueError, "区间"):
            downloads(row)

    def test_shared_budget_and_missing_seconds(self):
        row = window("after")
        row["plan"]["businessPools"]["auth"] += 1
        with self.assertRaisesRegex(ValueError, "连接池"):
            pools(row)
        row = window("before")
        row["pools"]["iam"].pop(5)
        with self.assertRaisesRegex(ValueError, "采样"):
            pools(row)

    def test_queue_background_and_file_are_distinct(self):
        row = window("mix")
        row["pools"]["iam"][0][1].update({"job.jdbc": [0, 2, 5], "other.jdbc": [0, 1, 1],
                                          "file.request": [0, 3, 5]})
        self.assertCountEqual(pools(row)[1], ["iam.overhead.jdbc", "iam.file.request"])
