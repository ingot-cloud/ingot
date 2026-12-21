import unittest

from direct_transit import report, stages, vm_intervals
from direct_vm import ROLES, extract, overlaps


class VmTest(unittest.TestCase):
    def setUp(self):
        self.data = [
            "[2000ms][2ms][gc] Using Serial",
            "[2020ms][22ms][jit,compilation]   411 %     4    internal.Foo::loop (16 bytes)",
            "[2022ms][24ms][jit,compilation]  411 %     4    internal.Foo::loop (16 bytes)   made not entrant",
            "[2030ms][32ms][gc    ] GC(1) Pause Full (Allocation Failure) 12M->4M(61M) 5.250ms",
            '[2031ms][33ms][safepoint  ] Safepoint "test", Reaching safepoint: 800 ns, Cleanup: 7 ns, Total: 6000000 ns',
        ]

    def test_relative_projection_never_stores_method_names(self):
        self.assertEqual(
            extract(self.data, 2010),
            {
                "bootMs": -12,
                "clockMs": [[-1, 0, 0], [0, 0, 0]],
                "collector": "Serial",
                "events": [
                    [10, "compile", 4, 0],
                    [20, "full", 5250000, 0],
                    [21, "stop", 6000000, 800],
                ],
            },
        )

    def test_missing_tags_restart_and_drift_are_rejected(self):
        for extra in [
            "abc",
            "[2033ms][35ms][gc] Using Serial",
            "[2033ms][52ms][gc] GC(1)",
        ]:
            with self.assertRaises(ValueError):
                extract(self.data + [extra], 2010)

    def test_overlap_is_half_open_and_does_not_add_double_counts(self):
        self.assertFalse(overlaps(2, 4, [(1, 2), (4, 6)]))
        self.assertTrue(overlaps(2, 4, [(1, 3), (2, 6)]))


class TransitTest(unittest.TestCase):
    def setUp(self):
        self.event = {
            "seq": 0,
            "i": 0,
            "http": 110,
            "toBff": 10,
            "toIam": 20,
            "toAccess": 4,
        }
        for name, sql in (("bff", 15), ("iam", 28), ("access", 10)):
            self.event[name + ".lastSql"] = sql
            self.event[name + ".service"] = sql + 1
            self.event[name + ".queue"] = 2
        markers = {
            "ingress": -1,
            "bffSend": 2,
            "bffStart": 11,
            "bffEnd": 27,
            "bffHeaders": 29,
            "iamSend": 34,
            "iamStart": 46,
            "accessStart": 50,
            "accessEnd": 61,
            "iamEnd": 75,
            "iamHeaders": 80,
            "reply": 88,
        }
        self.points = {
            k: [v, 1, 100 + v, 3 if k.endswith("End") else 1, 1]
            for k, v in markers.items()
        }
        self.data = {
            "requests": [[0, self.points]],
            "vm": {
                k: [["CPULoad", -100, 0, 0, 0], ["CPULoad", 200, 0, 0, 0]]
                for k in ROLES
            },
        }

    def test_queue_and_vm_events_are_not_reclassified_as_network_time(self):
        self.data["vm"]["gateway"].extend(
            [
                ["GCPhasePause", 87, 8, 0, 1],
                ["Compilation", -10, 30, 4, 2],
                ["SafepointBegin", 20, 2, 9, 1],
                ["SafepointEnd", 29, 1, 9, 1],
            ]
        )
        result = report([self.event], self.data)[0]["tailMeanMs"]
        self.assertEqual(result["gateway.gc"], 1e-6)
        self.assertEqual(result["gateway.compile"], 21e-6)
        self.assertEqual(result["gateway.stop"], 10e-6)
        self.assertEqual(result["iamIn"], 11e-6)
        self.assertEqual(result["iamRunnable"], 2e-6)
        self.assertEqual(result["outsideHeaders"], 21e-6)

    def test_wrong_markers_clocks_threads_and_recording_gaps_fail(self):
        for name, column, value in (
            ("bffSend", 0, 15),
            ("iamEnd", 1, 2),
            ("accessEnd", 3, 0),
            ("reply", 0, 115),
        ):
            points = {k: list(v) for k, v in self.points.items()}
            points[name][column] = value
            with self.assertRaises(ValueError):
                stages(0, points, self.event)
        with self.assertRaises(ValueError):
            stages(0, dict(self.points, other=[1] * 5), self.event)
        with self.assertRaises(ValueError):
            vm_intervals([["Compilation", 10, -1, 4, 2]])
        self.data["vm"]["iam"].pop()
        with self.assertRaises(ValueError):
            report([self.event], self.data)

    def test_gateway_handoff_does_not_subtract_across_threads(self):
        self.points["bffSend"][1] = 2
        self.points["iamSend"][3] = 43
        segments = report([self.event], self.data)[0]["gatewaySameThread"]
        self.assertNotIn("preBff", segments)
        self.assertEqual(segments["route"], {"count": 1, "waitP95Ms": 42 / 1e6})
        self.points["iamSend"][3] = 0
        with self.assertRaises(ValueError):
            report([self.event], self.data)

    def test_gaps_and_unpaired_safepoints_are_rejected(self):
        self.data["vm"]["iam"].append(["CPULoad", 3 * 10**9, 0, 0, 0])
        with self.assertRaises(ValueError):
            report([self.event], self.data)
        self.data["vm"]["iam"][-1] = ["SafepointBegin", 1, 2, 8, 0]
        with self.assertRaises(ValueError):
            report([self.event], self.data)

    def test_parallel_compilations_overlap_independently(self):
        from direct_transit import overlap_index

        index = overlap_index([(-10, 5), (1, 50), (2, 3), (3, 8), (10, 30), (100, 130)])
        self.assertEqual(index(0, 10), 5 + 9 + 1 + 5)
        self.assertEqual(index(50, 100), 0)


class VmWindowTest(unittest.TestCase):
    def test_last_scheduled_request_is_not_always_last_to_finish(self):
        from direct_vm import report as vm_report

        row = {
            "seconds": 1,
            "rate": 1,
            "scenario": "base",
            "window": [100, 101],
            "seq": 0,
            "observations": [
                [0, 0, 200, 1, 0, 0, 1, 1100000000, 1100000000],
                [1, 1, 200, 1, 1, 0, 1, 10, 11],
            ],
        }
        record = {
            "bootMs": -5000,
            "clockMs": [[-300, 0, 0], [0, 10, 11], [1, 10, 11]],
            "collector": "G1",
            "events": [
                [505, "compile", 4, 0],
                [1070, "pause", 10000000, 0],
                [1500, "stop", 120, 12],
            ],
        }
        records = {role: record for role in ROLES}
        window = vm_report([row], records)[0]["gateway"]
        self.assertEqual(window["level4"], 1)
        self.assertEqual(window["members"]["tailGc"], 1)
        self.assertEqual(window["bootstrap"]["tailGc"], 0)
        record["clockMs"].append([2, 18, 19])
        with self.assertRaises(ValueError):
            vm_report([row], records)
        record["clockMs"].pop()
        record["events"] = record["events"][:1]
        with self.assertRaises(ValueError):
            vm_report([row], records)


class FixedWorkTest(unittest.TestCase):
    def setUp(self):
        self.rows = [
            {
                "profile": {"topology": {"business": [2, 3, 6], "authority": [0, 1]}},
                "seq": 0,
                "scenario": "base",
                "window": [0, 2],
                "seconds": 2,
            }
        ]
        self.samples = [
            [n, [0, 2, 3, 6][n % 4], n * 75_000_000, 250_000, 300_000]
            for n in range(30)
        ]

    def test_clock_samples_cover_window_and_exclude_neighbors(self):
        from direct_compute import batch, measure

        batch()
        self.samples[-1][3] = 5000
        v = measure(self.rows, self.samples)[0]["cpus"]
        self.assertEqual(v["0"]["count"], 7)
        self.assertEqual(v["2"]["cpuP50Us"], 250)
        self.assertEqual(v["3"]["wallP50Us"], 300)
        self.assertEqual(v["6"]["busyPct"], 0.075)

    def test_sampling_gaps_invalid_time_and_wrong_placement_fail(self):
        from direct_compute import measure

        for field, value in ((0, 5), (1, 3), (2, 1), (3, 0), (4, 1)):
            samples = [list(s) for s in self.samples]
            samples[4][field] = value
            with self.assertRaises(ValueError):
                measure(self.rows, samples)
        with self.assertRaises(ValueError):
            measure(self.rows, self.samples[:5])
