import importlib.util
import json
from pathlib import Path
import unittest

import dependency_probes


spec = importlib.util.spec_from_file_location("resource_monitor", Path(__file__).with_name("resource-monitor.py"))
monitor = importlib.util.module_from_spec(spec)
spec.loader.exec_module(monitor)


def sample(second, cpu, active):
    return {"mysql": {"db": {"cpuSeconds": cpu, "vcpus": 2, "sampledAtMs": second * 1_000}},
            "pools": {"auth": {"active": active, "maximum": 50}}}


class SaturationTests(unittest.TestCase):
    def test_cpu_counts_six_consecutive_intervals_at_boundary(self):
        watch = monitor.SaturationWatch()
        for second in range(0, 30, 5):
            self.assertIsNone(watch.observe(second * 1_000, sample(second, second * 1.8, 0)))
        stop = watch.observe(30_000, sample(30, 54, 0))
        self.assertEqual((stop["family"], stop["source"], stop["firstSampleAtMs"], stop["throughSampleAtMs"]),
                         ("mysql", "db", 0, 30_000))

    def test_pool_recovers_and_a_missing_interval_breaks_continuity(self):
        watch = monitor.SaturationWatch()
        for second in (0, 5, 10, 20, 25, 30, 35, 40, 45):
            self.assertIsNone(watch.observe(second * 1_000, sample(second, 0, 44 if second == 20 else 45)))
        stop = watch.observe(50_000, sample(50, 0, 45))
        self.assertIsNone(stop)
        stop = watch.observe(55_000, sample(55, 0, 45))
        self.assertEqual((stop["family"], stop["source"], stop["firstSampleAtMs"]), ("pool", "auth", 25_000))

    def test_counter_reset_and_quota_change_cannot_be_measured_as_headroom(self):
        for unchanged_quota in (True, False):
            watch = monitor.SaturationWatch()
            watch.observe(0, sample(0, 10, 0))
            changed = sample(5, 3 if unchanged_quota else 11, 0)
            if not unchanged_quota:
                changed["mysql"]["db"]["vcpus"] = 1
            with self.assertRaisesRegex(ValueError, "CPU counter reset or quota change"):
                watch.observe(5_000, changed)


class DependencyTests(unittest.TestCase):
    def test_overdue_excludes_future_work_and_uses_the_due_clock(self):
        def sample(due, overdue):
            row = dict(type="outbox", queue="security", status="RUNNING", items=3,
                       due=due, oldestAgeMs=3600000, oldestOverdueMs=overdue)
            result = dependency_probes.ledger_state('{"type":"ledger_control","mode":"REQUIRED"}\n' + json.dumps(row))
            return result["queues"]["security"]["RUNNING"]

        self.assertIsNone(sample(0, None)["oldestOverdueMs"])
        self.assertEqual(sample(1, 0)["oldestOverdueMs"], 0)
        self.assertEqual(sample(2, 2.25)["oldestOverdueMs"], 2.25)
        for due, overdue in ((0, 1), (1, None), (1, -1), (1, True), (1, float("inf"))):
            with self.assertRaises(ValueError):
                sample(due, overdue)

    def test_disk_floor_uses_available_bytes_and_stops_at_equality(self):
        counters = dependency_probes.disk_counters("Filesystem Blocks Used Available Capacity Mounted\n"
                                                   "/dev/disk 800 600 120 83% /data\n")
        self.assertEqual(counters["availableBytes"], 122_880)
        snapshot = {"disks": {"db": dict(counters, status="ok")}}
        self.assertIsNone(monitor.disk_stop(snapshot, {"db": 122_879}, 5_000))
        result = monitor.disk_stop(snapshot, {"db": 122_880}, 5_000)
        self.assertEqual((result["family"], result["source"], result["throughSampleAtMs"]), ("disk", "db", 5_000))

    def test_info_keeps_only_approved_fields(self):
        counters = [f"{key}:1" for key in dependency_probes.REDIS_COUNTERS]
        result = dependency_probes.redis_info("\r\n".join([*counters, "role:master", "master_host:private-host"]))
        self.assertEqual(result["keyspace_hits"], 1)
        self.assertEqual(result["role"], "master")
        self.assertNotIn("master_host", result)
        with self.assertRaises(ValueError):
            dependency_probes.redis_info("\r\n".join([*counters, "role:master", "keyspace_hits:1"]))


if __name__ == "__main__":
    unittest.main()
