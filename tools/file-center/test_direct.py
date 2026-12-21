"""历史 A 和直连 B 的判定不能互相替代。"""

import unittest
from copy import deepcopy

from direct_campaign import (
    Window,
    diagnostic,
    direct_counts,
    matrix,
    special,
    stability,
    supplemental,
)
from direct_counts import EMPTY, cold, verify_requests, verify_storage, verify_totals
from direct_slo import baselines, compare, ordered, paired


def observations(plan, index, value=100):
    samples = [[i, i % 2, 200, 1, 1, 0, 10, value, value + 5] for i in range(plan.seconds * plan.rate * 2)]
    return {"seq": index, "seconds": plan.seconds, "rate": plan.rate, "observations": samples}


def event(kind, seq):
    business = kind in ("members", "linked", "bootstrap")
    return {
        "kind": kind,
        "seq": seq,
        "status": 200,
        "verified": True,
        "context": False,
        "unmatched": 0,
        "file": direct_counts(*(int(kind == k) for k in ("photos", "directory", "download", "public"))),
        "business": dict.fromkeys(("gateway", "bff", "access", "iam"), int(business)),
        "pool": "business" if business else "file",
        "items": 50,
        "visible": seq % 4,
        "listSeq": seq,
        "listReady": True,
    }


class DirectCampaignTest(unittest.TestCase):
    def test_fixed_and_linked_are_separate(self):
        for linked in (False, True):
            plan = matrix(linked)
            self.assertEqual(len(plan), 51)
            self.assertEqual(len(stability(linked)), 13)
            self.assertEqual(sum(w.mode == "base" for w in plan), 12)
            self.assertEqual(sum(w.rate * w.seconds for w in plan), 35425)
            self.assertEqual([len(p) for p in supplemental(linked)], [15, 15])
            self.assertTrue(all(w.linked == linked for w in plan))
            totals = [w.counts(int(w.mode in ("pair", "mix", "warm", "large"))) for w in plan]
            self.assertEqual(
                [sum(row[k] for row in totals) for k in ("photos", "directory", "public")],
                [10600, 1500, 3750],
            )
            self.assertEqual(sum(row["linked"] for row in totals), sum(w.seconds for w in plan) * 10 * linked)
        self.assertEqual(len(special()["soak"]), 32)
        with self.assertRaises(ValueError):
            Window("mix", 60, 25).counts(0)

    def test_directory_has_no_byte_consumption(self):
        self.assertEqual(direct_counts(10600, 1500, 754, 3750)["transfer"], 15104)
        self.assertEqual(direct_counts(10592, 1500, 754, 3750)["transfer"], 15096)
        self.assertEqual(direct_counts(10600, 1500, 754, 3750)["access"], 53602)
        counts = Window("directory", 60, 2).counts(0)
        metrics = dict(
            direct_counts(0, 120, 0, 0),
            members=120,
            bootstrap=120,
            businessGateway=240,
            businessBff=240,
            authorityTotal=1200,
            gets=0,
            hits=0,
            **dict.fromkeys(EMPTY, 0),
        )
        verify_totals(metrics, counts, "hot")
        for key in ("transfer", "control", "session", "bff", "access", "gateway", "businessGateway"):
            with self.subTest(key=key), self.assertRaises(ValueError):
                verify_totals(dict(metrics, **{key: metrics[key] + 1}), counts, "hot")

    def test_cold_and_low_misses(self):
        data = dict(
            direct_counts(1, 0, 0, 0),
            members=0,
            bootstrap=0,
            businessGateway=0,
            businessBff=0,
            authorityTotal=3,
            gets=50,
            hits=0,
            **dict.fromkeys(EMPTY, 0),
        )
        cold(data)
        verify_storage(dict(data, gets=25, hits=25), 1, "low")
        for cache in ("cold", "hot", "low"):
            with self.assertRaises(ValueError):
                verify_storage(dict(data, gets=24, hits=26), 1, cache)
        with self.assertRaises(ValueError):
            cold(dict(data, access=2))
        with self.assertRaises(ValueError):
            cold(dict(data, generated=1))

    def test_offsets_never_cancel_and_lists_must_match(self):
        counts = Window("photos", 1, 2, True).counts(0)
        rows = [event(k, i) for k, n in counts.items() for i in range(n)]
        verify_requests(rows, counts, range(4))
        for error in [
            {"seq": 1},
            {"pool": "business"},
            {"unmatched": 1},
            {"listSeq": 0},
            {"visible": 0},
            {"listReady": False},
            {"status": 429},
            {"context": True},
        ]:
            with self.assertRaises(ValueError):
                verify_requests(rows[:-1] + [dict(rows[-1], **error)], counts, range(4))
        with self.assertRaises(ValueError):
            verify_requests(rows[:-1], counts, range(4))
        rows[-1]["file"]["access"] -= 1
        rows[-2]["file"]["access"] += 1
        with self.assertRaises(ValueError):
            verify_requests(rows, counts, range(4))


class DirectClockTest(unittest.TestCase):
    def test_exact_bounds_and_symmetric_drift(self):
        w = Window("base", 5, 2)
        for value, band, over in [
            (105, "stable", False),
            (110, "variable", False),
            (111, "unstable", True),
            (90, "unstable", False),
        ]:
            a, b = [observations(w, 0, val)["observations"] for val in (100, value)]
            result = compare(a, b, 2, False)["members.http"]
            self.assertEqual((band, over), (result["band"], result["over"]))
        self.assertEqual(compare(a, a, 2)["members.http"]["growth95"], [0, 0])

    def test_stability_cannot_ignore_one_interface_or_clock(self):
        rows = [observations(s, i) for i, s in enumerate(stability())]
        self.assertTrue(baselines(rows, False)["stable"])
        for row in rows[4]["observations"][1::2]:
            row[8] += 20
        self.assertFalse(baselines(rows, False)["stable"])
        with self.assertRaises(ValueError):
            baselines(rows[1:], False)

    def test_no_missing_or_invalid_timing(self):
        w = Window("base", 60, 2)
        data = observations(w, 0)
        for col, value in [
            (0, 0),
            (1, 0),
            (2, 429),
            (3, 0),
            (4, -1),
            (5, 11),
            (6, 102),
            (7, 109),
            (8, 0),
            (8, True),
        ]:
            bad = deepcopy(data)
            bad["observations"][1][col] = value
            with self.assertRaises(ValueError):
                ordered(bad, w, 0)

    def test_paired_both_sides_and_instability(self):
        plan = [Window(k, 5, 2) for k in ("base", "mix", "base")]
        rows = [observations(s, i) for i, s in enumerate(plan)]
        self.assertTrue(paired(plan, rows, False)["timingPassed"])
        rows[1] = observations(plan[1], 1, 111)
        self.assertFalse(paired(plan, rows, False)["timingPassed"])
        rows[1] = observations(plan[1], 1, 90)
        rows[2] = observations(plan[2], 2, 118)
        self.assertFalse(paired(plan, rows, False)["timingPassed"])


class DirectPackageTest(unittest.TestCase):
    def test_deployment_and_resource_drift(self):
        from affinity import GROUPS
        from assess_pilot import check_resources
        from direct_isolation import assignments, verify

        layout = {name: [i] for i, name in enumerate(GROUPS)}
        self.assertNotIn("filedb", assignments(layout, "standard"))
        expected = assignments(layout, "enhanced")
        self.assertNotIn("fileGateway", expected)
        self.assertEqual(expected["iam"], layout["business"])
        before = {
            "time": 1,
            "deployment": "enhanced",
            "topology": layout,
            "services": {
                k: {
                    "effective": cpus,
                    "instance": "e" * 64,
                    "usage_usec": 5,
                    "cpuWaitUs": 1,
                    "memory": 128,
                    "swap": 0,
                    "max": 0,
                    "restarts": 0,
                    "oom": 0,
                    "oom_kill": 0,
                    "throttled_usec": 0,
                }
                for k, cpus in expected.items()
            },
        }
        after = deepcopy(before)
        after["time"] = 102
        for node in after["services"].values():
            node["usage_usec"] += 100
        window = {
            "window": [5, 65],
            "affinity": {k: layout[k] for k in ("businessLoad", "fileLoad")},
            "profile": {"topology": layout, "fileBackground": False},
        }
        verify(before, after, [window], "enhanced")
        window.update(seconds=60, background=[point(1), point(62)])
        resources = {"before": before, "after": after}
        check_resources([window], resources)
        for rows, stored in (([window], None), ([{}], resources), ([window, {}], resources), ([window], {})):
            with self.assertRaises(ValueError):
                check_resources(rows, stored)
        with self.assertRaises(ValueError):
            verify(before, after, [window, window], "enhanced")
        with self.assertRaises(ValueError):
            assignments(layout, "standard", iam_file=True)
        with self.assertRaises(ValueError):
            assignments(layout, "enhanced", iam_file=1)
        self.assertEqual(assignments(layout, "enhanced", iam_file=True)["iam-file"], layout["files"])
        for state in (before, after):
            state["iamFile"] = True
            state["services"]["iam-file"] = dict(state["services"]["iam"], effective=layout["files"])
        with self.assertRaisesRegex(ValueError, "放置"):
            verify(before, after, [window], "enhanced")
        window["iamFile"] = True
        with self.assertRaisesRegex(ValueError, "实例重复"):
            verify(before, after, [window], "enhanced")
        for state in (before, after):
            state["services"]["iam-file"]["instance"] = "f" * 64
        verify(before, after, [window], "enhanced")
        after["services"]["auth"]["restarts"] += 1
        with self.assertRaises(ValueError):
            verify(before, after, [window], "enhanced")

    def test_main_and_linked_baselines_are_not_interchangeable(self):
        from direct_pack import validate_window

        spec = Window("base", 5, 2, True)
        counts = spec.counts(0)
        metrics = dict(
            direct_counts(0, 0, 0, 0),
            members=60,
            bootstrap=10,
            authorityTotal=70,
            businessGateway=70,
            businessBff=70,
            gets=0,
            hits=0,
            **dict.fromkeys(EMPTY, 0),
        )
        row = {
            "window": [0, 5],
            "scenario": "base",
            "linked": True,
            "errors": [],
            "stoppedEarly": False,
            "verifiedBySlot": [],
            "downloadMiBps": 0,
            "metrics": metrics,
            "requests": [event(k, i) for k, n in counts.items() for i in range(n)],
            "results": {k: {"200": v} if v else {} for k, v in counts.items()},
        }
        validate_window(spec, row, "low", range(4))
        with self.assertRaises(ValueError):
            validate_window(Window("base", 5, 2), row, "low", range(4))
        row["metrics"]["members"] -= 50
        with self.assertRaises(ValueError):
            validate_window(spec, row, "low", range(4))

    def test_cross_version_rejected(self):
        from direct_campaign import VERSION
        from direct_pack import descriptor

        hashes = dict.fromkeys(
            ("artifacts", "budget", "config", "fixtures", "identity", "policy", "load", "background"),
            "b" * 64,
        )
        data = {
            "deployment": "standard",
            "version": VERSION,
            "protocol": "HTTP/1.1",
            "storage": "MINIO",
            "cache": "hot",
            "cacheMiB": 128,
            "linked": False,
            "context": False,
            "sha256": hashes,
            "pages": [str(i) * 64 for i in range(4)],
        }
        self.assertEqual(len(descriptor(data, "hot")), 64)
        for override in [
            {"version": "A"},
            {"cacheMiB": 1},
            {"storage": "LOCAL"},
            {"context": True},
            {"sha256": {}},
            {"deployment": "independent"},
        ]:
            with self.assertRaises(ValueError):
                descriptor(dict(data, **override), "hot")


def point(second):
    from affinity import GROUPS

    return {
        "run": "a" * 32,
        "cpus": [GROUPS.index("background")],
        "timeNs": second * 10**9,
        "cpuNs": second * 900_000_000,
        "blocks": 512 * second,
    }


class PartitionTest(unittest.TestCase):
    def test_resource_sample_must_cover_window_and_counters_cannot_reset(self):
        from direct_telemetry import CGROUP, GC, MYSQL, NET, REDIS, resources_by_window

        sample = {
            "start": 1,
            "end": 2,
            "iam": dict.fromkeys(CGROUP + NET, 100),
            "gc": {role: [3, 50] for role in GC},
            "db": dict.fromkeys(MYSQL, 4),
            "rd": dict.fromkeys(REDIS, 3),
        }
        after = deepcopy(sample)
        after.update(start=13, end=14)
        after["gc"]["iam"] = [4, 80]
        rows = [{"window": [2, 13]}]
        result = resources_by_window(rows, [sample, after], ["iam"])
        self.assertEqual(result[0]["gc"]["iam"], [1, 30])
        for samples in ([sample], [sample, dict(after, start=12)]):
            with self.assertRaises(ValueError):
                resources_by_window(rows, samples, ["iam"])
        for role, key in (("db", "Innodb_row_lock_waits"), ("rd", "rejected_connections"), ("iam", "rx")):
            changed = deepcopy(after)
            changed[role][key] = 0
            with self.assertRaises(ValueError):
                resources_by_window(rows, [sample, changed], ["iam"])

    def test_requires_same_background_and_nonoverlapping_loaders(self):
        from affinity import GROUPS
        from direct_affinity import validate_partition

        layout = {k: [i] for i, k in enumerate(GROUPS)}
        row = {
            "profile": {"topology": layout, "fileBackground": False},
            "affinity": {r: layout[r] for r in ("businessLoad", "fileLoad")},
            "window": [101, 136],
            "seconds": 35,
            "background": [point(6), point(45)],
        }
        self.assertEqual(validate_partition(row, layout, point(5)), point(45))
        for changed in (
            {"window": [101, 135]},
            {"profile": {"topology": layout, "fileBackground": True}},
            {"affinity": dict(row["affinity"], fileLoad=layout["businessLoad"])},
            {"background": [point(6), point(40)]},
            {"background": [point(6), dict(point(45), run="b" * 32)]},
            {"background": [point(6), dict(point(45), blocks=512)]},
            {"background": [point(6), dict(point(45), cpuNs=point(6)["cpuNs"])]},
            {"background": [point(6), dict(point(45), cpus=layout["business"])]},
        ):
            with self.subTest(changed=changed), self.assertRaises(ValueError):
                validate_partition(dict(row, **changed), layout)
        for previous in (dict(point(5), run="b" * 32), point(8)):
            with self.assertRaises(ValueError):
                validate_partition(row, layout, previous)

    def test_full_stability_requires_prime_and_all_triples(self):
        from unittest.mock import patch

        from assess_pilot import assess

        rows = [observations(w, i) for i, w in enumerate(stability())]
        with (
            patch("assess_pilot.audit", return_value={}),
            patch("assess_pilot.baselines", side_effect=lambda records: baselines(records, False)),
        ):
            result = assess(rows, "hot", False, baseline=True)
            self.assertEqual(result["scope"], "diagnostic-only")
            self.assertTrue(result["stable"])
            self.assertEqual(len(result["checks"]), 8)
            self.assertNotIn("stable", assess(rows[:-1], "hot", False, baseline=True))
            rows[-1] = observations(stability()[-1], 12, 113)
            self.assertFalse(assess(rows, "hot", False, baseline=True)["stable"])
            with self.assertRaises(ValueError):
                assess(rows, "hot", False, recovery=True, baseline=True)


class MetricSessionTest(unittest.IsolatedAsyncioTestCase):
    async def test_only_partitioned_metrics_serialize_each_listener(self):
        import ssl

        from direct_cold import metric_session

        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        for pinned in (False, True):
            async with metric_session(ctx, partitioned=pinned) as client:
                self.assertEqual(client.connector.limit_per_host, int(pinned))


class ProbeTest(unittest.TestCase):
    def test_rejected_batch_is_separate_from_upstream_failures(self):
        from direct_admission import verify

        rows = []
        for i, count in enumerate((4, 5, 1)):
            accepted = min(count, 4)
            counters = {
                **direct_counts(accepted, 0, 0, 0),
                **dict.fromkeys(
                    ("members", "bootstrap", "businessBff", "businessGateway", "gets", *EMPTY), 0
                ),
                "hits": accepted * 50,
                "authorityTotal": accepted * 3,
            }
            rows.append(
                {
                    "window": [2 * i + 1, 2 * i + 2],
                    "responses": [[200 if j < 4 else 429, True, j, 10 + j] for j in range(count)],
                    "counters": counters,
                }
            )
        line = "3.2 photo 429 0.000 - - - REJECTED"
        verify(rows, [line])
        for wrong in (
            [],
            [line, line],
            [line.replace("3.2", "1.2")],
            [line.replace("- - -", "0.01 - -")],
            [line.replace("REJECTED", "PASSED")],
        ):
            with self.assertRaises(ValueError):
                verify(rows, wrong)
        for key in ("session", "control", "transfer", "batch", "authorityTotal"):
            changed = deepcopy(rows)
            changed[1]["counters"][key] += 1
            with self.assertRaises(ValueError):
                verify(changed, [line])
        rows[-1]["responses"][0][0] = 429
        with self.assertRaises(ValueError):
            verify(rows, [line])

    def test_server_time_requires_matching_counts_without_reset(self):
        from direct_cold import HTTP
        from direct_pilot import server_delta

        before = dict.fromkeys(HTTP, (10, 0.5))
        after = {**before, "members": (12, 0.75)}
        counts = {**dict.fromkeys(HTTP, 0), "members": 2}
        self.assertEqual(server_delta(before, after, counts)["members"], [2, 250.0])
        for wrong in ((11, 0.75), (12, 0.25), (12, 0.5), (12, float("nan"))):
            with self.assertRaises(ValueError):
                server_delta(before, dict(after, members=wrong), counts)
        after.pop("members")
        with self.assertRaises(ValueError):
            server_delta(before, after, counts)

    def test_recovery_requires_each_adjacent_baseline(self):
        from assess_pilot import assess, recovery_checks

        plan = Window("base", 35, 25)
        rows = [observations(plan, i) for i in range(3)]
        self.assertTrue(recovery_checks(rows, False)["stable"])
        for index in range(3):
            changed = rows.copy()
            changed[index] = observations(plan, index, 89)
            self.assertFalse(recovery_checks(changed, False)["stable"])
        with self.assertRaises(ValueError):
            recovery_checks(rows[1:], False)
        with self.assertRaises(ValueError):
            assess(rows, "hot", False, components=True, recovery=True)

    def test_components_cannot_be_substituted_for_mixed_windows(self):
        for linked in (False, True):
            isolated = diagnostic(linked, True)
            self.assertEqual(
                [w.mode for w in isolated], ["base", "photos", "large", "directory", "public", "base"]
            )
            self.assertTrue(all((w.rate, w.seconds, w.linked) == (25, 35, linked) for w in isolated))
            mixed = diagnostic(linked)
            self.assertEqual([w.mode for w in mixed], ["warm", "base", "mix", "base", "mix", "base"])
            self.assertEqual(mixed[0].seconds, 60)

    def test_schedule_rejects_late_repeated_or_missing_list(self):
        from assess_pilot import verify_schedule

        counts = {"linked": 1, "photos": 1, "directory": 0, "public": 0}
        first = ["linked", 0, 20, 95_000]
        second = ["photos", 0, 1200, 5000]
        verify_schedule([first, second], counts)
        for events in (
            [first],
            [second, second],
            [first, second, first],
            [["linked", 0, 10, 95_001], second],
            [first, ["photos", 0, 100, 50]],
        ):
            with self.assertRaises(ValueError):
                verify_schedule(events, counts)

    def test_pilot_counts_only_are_insufficient(self):
        from assess_pilot import audit
        from direct_cold import HTTP

        spec = Window("base", 5, 2)
        data = observations(spec, 0)
        data.update(
            scenario="base",
            linked=False,
            errors={},
            verifiedBySlot=[],
            streamSamples={"0": 5},
            timingUs=[],
            downloadMiBps=0,
            results={k: {} for k in ("photos", "public", "download", "directory", "linked")},
        )
        data["counters"] = {
            **direct_counts(0, 0, 0, 0),
            "members": 10,
            "bootstrap": 10,
            "businessBff": 20,
            "businessGateway": 20,
            "authorityTotal": 20,
            "gets": 0,
            "hits": 0,
            "directory": 0,
            "original": 0,
            **dict.fromkeys(EMPTY, 0),
        }
        self.assertEqual(audit(0, spec, data, "hot")["bootstrap"]["n"], 10)
        data["serverMs"] = {k: [data["counters"][k], data["counters"][k] * 0.5] for k in HTTP}
        audit(0, spec, data, "hot")
        for bad in ([9, 2.0], [10, float("nan")], [10, -1], [10, 0]):
            with self.assertRaises(ValueError):
                audit(0, spec, dict(data, serverMs=dict(data["serverMs"], members=bad)), "hot")
        for key in ("gateway", "businessGateway", "businessBff", "authorityTotal", "transfer", "original"):
            wrong = deepcopy(data)
            wrong["counters"][key] += 1
            with self.assertRaises(ValueError):
                audit(0, spec, wrong, "hot")
        data["observations"][0][3] = 0
        with self.assertRaises(ValueError):
            audit(0, spec, data, "hot")
