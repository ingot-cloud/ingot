"""直连接收端计时必须与独立接收计数同窗、同服务、同调用类别。"""

import gzip
import unittest
from copy import deepcopy
from pathlib import Path
from tempfile import TemporaryDirectory

from direct_receiver import read_trace, summarize, tail


def window():
    return {
        "seq": 0,
        "window": [10, 45],
        "seconds": 35,
        "verifiedBySlot": [],
        "counters": {
            "members": 1,
            "bootstrap": 1,
            "businessBff": 2,
            "businessGateway": 2,
            "session": 1,
            "batch": 1,
            "authorityTotal": 5,
        },
    }


def sample(kind, stamp=10001):
    return f"{stamp} {kind} 30000 1700000 800000 130000 410000 2"


def calls():
    return {
        "auth": [
            sample(kind)
            for kind in ["business.bff"] * 2
            + ["business.access"] * 2
            + ["file.access"] * 3
            + ["file.session"]
        ],
        "iam": [sample(kind) for kind in ["business.members", "business.bootstrap", "file.batch"]],
    }


class ReceiverTest(unittest.TestCase):
    def test_dual_driver_and_ledger(self):
        from direct_receiver import DUAL

        values = window()
        values.update(authFile=True, iamFile=True)
        values["counters"].update(businessSession=0, fileBff=0, businessAccess=2, fileAccess=3)
        events = {k: [] for k in DUAL}
        for group in calls().values():
            for line in group:
                kind = line.split()[1]
                role = next(n for n, allowed in DUAL.items() if kind in allowed)
                events[role].append(line + " 800000 6 " + ("900000 1" if kind.endswith(".access") else "0 0"))
        summary = summarize([values], events, dual=True)[0]
        self.assertEqual(summary["file.access"]["lookup"], [0.9] * 3)
        self.assertEqual(summary["business.access"]["commands"], [6] * 3)
        for replacement in ("1 0 100 1", "1 1 0 0", "1900000 1 100 1", "1 1 1 2"):
            invalid = deepcopy(events)
            invalid["auth-file"][0] = sample("file.access") + " " + replacement
            with self.assertRaises(ValueError):
                summarize([values], invalid, dual=True)
        events["auth"].append(events["auth-file"].pop())
        with self.assertRaises(ValueError):
            summarize([values], events, dual=True)

    def test_units_and_staggered_start(self):
        data = calls()
        result = summarize([window()], data)[0]
        self.assertEqual(result["business.bff"]["n"], 2)
        self.assertEqual(result["file.access"]["runnable"], [0.13] * 3)
        self.assertEqual(result["business.members"]["dispatch"], [0.03] * 3)
        self.assertEqual(result["business.members"]["borrows"], [2] * 3)
        data["auth"][-1] = sample("file.session", 3600)
        with self.assertRaises(ValueError):
            summarize([window()], data)
        row = window()
        row["verifiedBySlot"] = [1] * 5
        self.assertEqual(summarize([row], data)[0], result)
        for stamp in (3600, 55001):
            data["iam"][0] = sample("business.members", stamp)
            with self.assertRaises(ValueError):
                summarize([row], data)

    def test_archive_round_trip(self):
        with TemporaryDirectory() as temp:
            paths = {}
            for name, lines in calls().items():
                path = Path(temp, name + (".tsv.gz" if name == "iam" else ".tsv"))
                payload = "\n".join(lines).encode("ascii")
                path.write_bytes(gzip.compress(payload) if name == "iam" else payload)
                paths[name] = read_trace(path)
            self.assertEqual(summarize([window()], paths), summarize([window()], calls()))

    def test_tail_keeps_ambiguous_samples_out_of_candidates(self):
        row = dict(window(), rate=2, seconds=1, linked=False, scenario="base")
        row["observations"] = [
            [i, i % 2, 200, 1, 0, 0, http, http, http]
            for i, http in enumerate((600_000_000, 10_000_000, 10_000_000, 20_000_000))
        ]
        times = [10000, 2000000, 600000, 30000, 40000, 1]
        grouped = {
            "business.members": [(10501, times), (10002, times)],
            "business.bootstrap": [(10753, times), (10252, times)],
        }
        result = tail(row, grouped)
        self.assertEqual(result["members"]["atOrAboveP95"], {"n": 0, "total": 1})
        self.assertEqual(result["members"]["belowP95"], {"n": 0, "total": 1})
        self.assertEqual(result["bootstrap"]["atOrAboveP95"]["n"], 1)
        self.assertEqual(result["bootstrap"]["httpP95Ms"], 20)
        with self.assertRaises(ValueError):
            tail(dict(row, linked=True), grouped)

    def test_missing_camouflaged_or_malformed(self):
        reference = calls()
        for new in (
            [],
            [sample("business.access")],
            [sample("file.session", -1)],
            [sample("file.session").replace("30000 ", "-1 ")],
            [sample("file.session").replace("410000", "7800000")],
            [sample("file.session").replace("410000", "0")],
            [sample("file.session")] * 2,
            [sample("file.session") + " extra"],
        ):
            changed = deepcopy(reference)
            changed["auth"][-1:] = new
            with self.assertRaises(ValueError):
                summarize([window()], changed)
        reference["iam"].append(reference["auth"].pop())
        with self.assertRaises(ValueError):
            summarize([window()], reference)

    def test_windows_and_backend_counts_are_independent(self):
        row = window()
        row["counters"]["businessGateway"] -= 1
        with self.assertRaises(ValueError):
            summarize([row], calls())
        with self.assertRaises(ValueError):
            summarize([window(), dict(window(), seq=1)], calls())
        with self.assertRaises(ValueError):
            summarize(
                [dict(window(), counters=dict(window()["counters"], session=True))],
                calls(),
            )
