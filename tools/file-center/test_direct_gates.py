"""接收端专口按实例和时间边界复核，不使用共享业务端口抵销。"""

import unittest
from copy import deepcopy

from assess_pilot import assess
from direct_gates import METRICS, PORTS, verify_gates


def boundary():
    return {k: dict.fromkeys(METRICS, 0) for k in PORTS}


class GateTest(unittest.TestCase):
    def setUp(self):
        self.start = boundary()
        self.end = boundary()
        for name, calls in (("auth", 4), ("iam", 2)):
            self.end[name].update(accepted=calls, peak=1)
        self.counts = {"session": 1, "authorityTotal": 7, "businessBff": 4, "batch": 1}

    def test_one_batch_and_no_file(self):
        self.assertEqual(
            verify_gates([self.start, self.end], self.counts),
            {"auth": 4, "iam": 2, "member": 0},
        )
        base = dict(self.counts, session=0, batch=0, authorityTotal=4)
        self.assertEqual(verify_gates([self.end, self.end], base), dict.fromkeys(PORTS, 0))
        with self.assertRaises(ValueError):
            verify_gates([self.start, dict(self.end, auth=self.start["auth"])], base)

    def test_reject_reset_failure_or_missing(self):
        for key in METRICS:
            changed = deepcopy(self.end)
            changed["auth"][key] = 0 if key == "peak" else 1
            with self.subTest(key), self.assertRaises(ValueError):
                verify_gates([self.start, changed], self.counts)
        for pair in ([self.end, self.start], [self.start], [self.start, {}]):
            with self.assertRaises(ValueError):
                verify_gates(pair, self.counts)
        for role in PORTS:
            changed = deepcopy(self.end)
            changed[role]["aborted"] = False
            with self.assertRaises(ValueError):
                verify_gates([self.start, changed], self.counts)

    def test_iam_fixture_counts_include_nested_access(self):
        from direct_gates import verify_iam_fixture

        counts = {"photos": 350, "directory": 70, "download": 26}
        correct = {"auth": 2394, "iam": 1380, "member": 122}
        verify_iam_fixture(correct, counts)
        for role, count in correct.items():
            with self.assertRaises(ValueError):
                verify_iam_fixture(correct | {role: count + 1}, counts)

    def test_no_gaps_or_mixed_versions(self):
        row = {"receiverGates": [self.start, self.end]}
        for rows in [[{}, row], [row, row], [{}], [dict(row, receiverGates=[]), row]]:
            with self.assertRaisesRegex(ValueError, "准入采样|窗间"):
                assess(rows, "hot", False, gates=True)

    def test_dedicated_requires_immutable_evidence(self):
        row = {"iamFile": True}
        with self.assertRaisesRegex(ValueError, "放置"):
            assess([row], "hot", False, gates=True)
        with self.assertRaisesRegex(ValueError, "专池"):
            assess([row], "hot", False, gates=True, iam_file=True)
        for second in (None, "1" * 64, "a"):
            resources = {"samples": [{}], "jars": {"iam": "a" * 64, "iam-file": second}}
            with self.assertRaisesRegex(ValueError, "制品"):
                assess([row], "hot", False, gates=True, iam_file=True, resources=resources)

    def test_sql_snapshot_excludes_addresses_and_rejects_idle_connection(self):
        from direct_telemetry import SQL_ROLES, mysql_snapshot

        addresses = {name: "test-" + name for name in SQL_ROLES}
        rows = [
            [addresses[name], 5, 10, 1, 4, 9, 1, 1] for name in SQL_ROLES if name not in ("gateway", "bff")
        ]
        actual = mysql_snapshot(addresses, lambda sql: rows)
        self.assertEqual(actual["auth"]["selects"], 4)
        self.assertNotIn("test-", str(actual))
        with self.assertRaises(ValueError):
            mysql_snapshot(dict(addresses, auth=addresses["iam"]), lambda sql: rows)
        for invalid in (rows[:-1], rows + rows, rows + [[addresses["gateway"], 0, 0, 0, 0, 0, 0, 1]]):
            with self.assertRaises(ValueError):
                mysql_snapshot(addresses, lambda sql, records=invalid: records)

    def test_main_database_origins_and_drift(self):
        from direct_telemetry import SQL_COUNTERS, SQL_ROLES, mysql_by_role

        before = {name: dict.fromkeys([*SQL_COUNTERS, "connections"], 0) for name in SQL_ROLES}
        after = deepcopy(before)
        for k in ("auth", "iam"):
            before[k].update(connections=5)
            after[k].update(connections=3, count=5, ns=500, selects=3, selectNs=300)
        self.assertEqual(mysql_by_role(before, after)["auth"]["connections"], [5, 3])
        for role, key, value in (
            ("bff", "connections", 1),
            ("auth", "count", 2),
            ("iam", "selectNs", 0),
            ("auth-file", "rows", True),
        ):
            invalid = deepcopy(after)
            invalid[role][key] = value
            with self.assertRaises(ValueError):
                mysql_by_role(before, invalid)
        del after["gateway"]
        with self.assertRaises(ValueError):
            mysql_by_role(before, after)

    def test_auth_counters_require_separate_origins(self):
        from direct_gates import check_auth_split

        valid = {
            "businessAccess": 8,
            "fileAccess": 3,
            "businessSession": 0,
            "fileBff": 0,
            "businessBff": 8,
            "authorityTotal": 11,
        }
        check_auth_split(valid)
        for key, value in valid.items():
            with self.subTest(key=key):
                for wrong in (value + 1, None, False, -1):
                    with self.assertRaises(ValueError):
                        check_auth_split(dict(valid, **{key: wrong}))
        resources = {
            "samples": [{}],
            "jars": {
                "iam": "a" * 64,
                "iam-file": "a" * 64,
                "auth": "b" * 64,
                "auth-file": "c" * 64,
            },
        }
        with self.assertRaisesRegex(ValueError, "Auth 双实例"):
            assess(
                [{"authFile": True, "iamFile": True}],
                "hot",
                False,
                gates=True,
                iam_file=True,
                auth_file=True,
                resources=resources,
            )

    def test_cross_pool_counters_are_mandatory(self):
        from unittest.mock import patch

        from assess_pilot import audit
        from direct_campaign import diagnostic
        from direct_cold import CROSS_IAM
        from direct_pack import validate_window

        spec = diagnostic(False, False, True)[0]
        row = {
            "scenario": spec.mode,
            "linked": False,
            "iamFile": True,
            "receiverGates": [],
            "serverMs": {},
        }
        with self.assertRaisesRegex(ValueError, "专池"):
            validate_window(spec, row, "hot", [])
        for key in CROSS_IAM:
            for value in (None, False, 1, -1):
                row["counters"] = dict.fromkeys(CROSS_IAM, 0)
                row["counters"][key] = value
                with (
                    patch("assess_pilot.ordered"),
                    self.assertRaisesRegex(ValueError, "跨池"),
                ):
                    audit(0, spec, row, "hot")


class EndpointTest(unittest.IsolatedAsyncioTestCase):
    async def test_split_http_and_receiver_ports(self):
        from unittest.mock import patch

        import direct_gates
        from direct_cold import HTTP, IAM_FILE_PORT, http_routes, snapshot

        self.assertEqual(http_routes(False), HTTP)
        counts = []

        async def record(client, port, *labels):
            counts.append(port)
            return port

        with patch("direct_gates.metric", side_effect=record):
            await direct_gates.snapshot(None, iam_file=True)
        self.assertNotIn(HTTP["batch"][0], counts)
        self.assertEqual(counts.count(IAM_FILE_PORT), len(METRICS))
        with patch("direct_cold.metric", side_effect=record):
            values = await snapshot(None, iam_file=True)
        for key in ("members", "bootstrap", "businessBatch"):
            self.assertEqual(values[key], HTTP["batch"][0])
        for key in ("batch", "fileMembers", "fileBootstrap"):
            self.assertEqual(values[key], IAM_FILE_PORT)

    async def test_dual_ports(self):
        from unittest.mock import patch

        import direct_gates
        from direct_cold import AUTH_FILE_PORT, HTTP, snapshot

        calls = []

        async def record(client, port, *labels):
            calls.append(port)
            return port

        with patch("direct_gates.metric", side_effect=record):
            await direct_gates.snapshot(None, iam_file=True, auth_file=True)
        auth = HTTP["session"][0]
        self.assertNotIn(auth, calls)
        self.assertEqual(calls.count(AUTH_FILE_PORT), len(METRICS))
        with patch("direct_cold.metric", side_effect=record):
            values = await snapshot(None, iam_file=True, auth_file=True)
        for key in ("fileAccess", "fileBff", "session"):
            self.assertEqual(values[key], AUTH_FILE_PORT)
        for key in ("businessAccess", "businessBff", "businessSession"):
            self.assertEqual(values[key], auth)
        self.assertEqual(values["authorityTotal"], auth + AUTH_FILE_PORT)


class FaultTest(unittest.TestCase):
    def test_auth_outage_has_no_cross_pool_fallback(self):
        from direct_cold import CROSS_IAM
        from direct_iam_fault import valid_denial, verify_fault

        body = {"code": "AuthorizationUnavailable", "message": "文件请求未完成"}
        self.assertTrue(valid_denial(body, auth_file=True))
        self.assertFalse(valid_denial(dict(body, data="unexpected"), auth_file=True))
        delta = dict.fromkeys(CROSS_IAM, 0)
        delta.update(
            members=4,
            bootstrap=4,
            control=0,
            businessGateway=8,
            gateway=0,
            session=0,
            transfer=0,
            batch=0,
            businessBff=8,
            authorityTotal=8,
            gets=0,
            hits=0,
        )
        sample = {
            "stage": "offline",
            "authFile": True,
            "statuses": [503, 503],
            "verified": 2,
            "businessOK": 8,
            "delta": delta,
        }
        verify_fault(sample)
        for k in (
            "session",
            "authorityTotal",
            "businessBatch",
            "transfer",
            "hits",
            "control",
        ):
            with self.subTest(k=k), self.assertRaises(ValueError):
                verify_fault(dict(sample, delta=dict(delta, **{k: delta[k] + 1})))
        prime = {
            "stage": "prime",
            "authFile": True,
            "statuses": [200],
            "verified": 1,
            "businessDelta": 0,
            "sessionAfterRestart": 1,
            "accessAfterRestart": 3,
        }
        verify_fault(prime)
        with self.assertRaises(ValueError):
            verify_fault(dict(prime, accessAfterRestart=4))

    def test_cold_start_must_hit_dedicated_instance_once(self):
        from direct_iam_fault import verify_fault

        prime = {
            "stage": "prime",
            "statuses": [200],
            "verified": 1,
            "businessDelta": 0,
            "batchAfterRestart": 1,
        }
        verify_fault(prime)
        for changes in (
            {"statuses": [503]},
            {"batchAfterRestart": 2},
            {"businessDelta": 1},
        ):
            with self.assertRaises(ValueError):
                verify_fault(prime | changes)

    def test_denial_has_no_body_or_success(self):
        from direct_iam_fault import valid_denial

        message = {
            "code": "AuthorizationUnavailable",
            "message": "暂时无法加载有效授权，请稍后重试",
            "data": None,
            "success": False,
        }
        self.assertTrue(valid_denial(message))
        for changes in (
            {"data": {}},
            {"success": True},
            {"code": "FileUnavailable"},
            {"extra": 1},
        ):
            self.assertFalse(valid_denial(message | changes))

    def test_loss_never_serves_cached_bytes_or_reaches_business_iam(self):
        from direct_iam_fault import verify_fault

        delta = {
            "members": 4,
            "bootstrap": 4,
            "control": 2,
            "businessGateway": 8,
            "gateway": 0,
            "session": 2,
            "gets": 0,
            "hits": 0,
            "authorityTotal": 10,
            "businessBff": 8,
            "transfer": 0,
            "batch": 0,
        }
        record = {
            "stage": "offline",
            "businessOK": 8,
            "statuses": [503, 503],
            "verified": 2,
            "delta": delta,
        }
        verify_fault(record)
        for bad in (
            {"verified": 1},
            {"statuses": [503, 200]},
            {"businessOK": 7},
            {"delta": dict(delta, batch=1)},
            {"delta": dict(delta, transfer=1)},
            {"stage": "restored"},
        ):
            with self.assertRaises(ValueError):
                verify_fault(record | bad)


class DualIamOutageTest(unittest.TestCase):
    def test_no_fallback_to_shared_auth_or_iam(self):
        from direct_iam_fault import verify_fault

        delta = {
            "members": 4, "bootstrap": 4, "control": 2, "gateway": 0, "businessGateway": 8,
            "session": 2, "batch": 0, "transfer": 0, "gets": 0, "hits": 0,
            "authorityTotal": 10, "businessBff": 8, "businessAccess": 8, "fileAccess": 2,
            "businessSession": 0, "fileBff": 0,
        }
        sample = {
            "stage": "offline", "statuses": [503, 503], "verified": 2, "businessOK": 8,
            "dualIam": True, "delta": delta,
        }
        verify_fault(sample)
        for k in ("batch", "fileAccess", "businessAccess", "businessSession", "hits", "transfer"):
            with self.subTest(k=k), self.assertRaises(ValueError):
                verify_fault({**sample, "delta": {**delta, k: delta[k] + 1}})
        with self.assertRaises(ValueError):
            verify_fault({**sample, "authFile": True})
