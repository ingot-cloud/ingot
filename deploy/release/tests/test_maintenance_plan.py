"""覆盖外部平台执行、待办续办及禁止回执覆盖已知冲突。"""
import json
import os
from pathlib import Path
import sys
import tempfile
import time
from types import SimpleNamespace
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tool"))
import change_plan
from materials import Invalid, read


class Paused(Exception):
    pass


class MaintenancePlanTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.folder = Path(temp.name)
        self.ctx = SimpleNamespace(op="install", plan="")
        self.row = dict(bundle="application", config="revision")
        self.attempt = dict(selected=["auth"], candidate="immutable-inputs", kind="install")
        self.record = dict(id="record", owner="instance", services={"auth": self.row})
        self.target = ["mysql-db", 3306, "ingot_auth"]
        self.expected = {"initial-v1": "a" * 64, "migration.sql": "b" * 64}
        self.reply = dict(unavailable=True, error="需要 DBA 核验")
        self.approval = dict(reference="DBA change record", backup="snapshot before deployment")
        req = dict(
            kind="db", imports=["in-database.yml"], identity=self.target, expected=self.expected, apply=False
        )

        def requests(kind, *args):
            return [("auth", self.row, dict(req), "-")] if kind == "db" else []

        scoped = patch.object(change_plan, "requests", requests)
        scoped.start()
        self.addCleanup(scoped.stop)

    def execute(self):
        def host(verb, *args):
            self.assertEqual(verb, "maintenance")
            return json.dumps(self.reply)

        def pending(attempt, kind, plan):
            self.assertEqual(kind, "db")
            raise Paused(plan["id"])

        return change_plan.process(
            self.ctx,
            self.attempt,
            self.record,
            None,
            self.folder,
            self.folder,
            host,
            lambda plan, op: self.approval,
            pending,
        )

    def preview(self):
        with self.assertRaises(Paused) as pending:
            self.execute()
        self.ctx.op = "db-apply"
        self.ctx.plan = pending.exception.args[0]

    def test_external_receipt_and_recovery(self):
        self.preview()
        proof = dict(
            target=self.target,
            verified=self.expected,
            executor="DBA",
            readback="signed external report",
            backup="backup reference",
            serverUuid="ef954054-e01a-4129-a26a-a9f868005ec6",
            schemaHistory="per-schema verified rows",
            expiresUnix=int(time.time()) + 3600,
        )
        self.approval["external"] = {"auth": dict(proof, target=["different-schema"])}
        with self.assertRaises(Invalid):
            self.execute()
        self.approval["external"]["auth"] = proof
        self.assertEqual(self.execute()["result"], "verified")
        self.assertEqual(read(self.folder / "db-auth-external.json")["plan"], self.ctx.plan)
        self.ctx.op = "install"
        self.assertIsNone(self.execute())
        with patch("change_plan.time.time", return_value=proof["expiresUnix"] + 1):
            with self.assertRaises(Paused):
                self.execute()
        self.reply = {"error": "库内成功记录与实际结构冲突", "unavailable": False}
        with self.assertRaisesRegex(Invalid, "实际结构冲突"):
            self.execute()

    def test_no_writes_after_live_target_replacement(self):
        self.reply = {
            "result": {"target": [*self.target, "original"], "steps": [["baseline", "register", "a" * 64]]}
        }
        self.preview()
        self.reply = {"result": {"target": [*self.target, "replacement"], "steps": []}}
        with self.assertRaisesRegex(Invalid, "目标已变化"):
            self.execute()
        self.assertFalse((self.folder / "db-auth-verified.json").exists())

    def test_bootstrap_applies_fresh_database_without_approval_file(self):
        os.environ["INGOT_BOOTSTRAP"] = "1"
        self.addCleanup(os.environ.pop, "INGOT_BOOTSTRAP", None)
        fresh = {"result": {"target": self.target, "steps": [["initial-v1", "initialize", "a" * 64]], "exists": False}}
        seen = []

        def host(verb, *args):
            self.assertEqual(verb, "maintenance")
            request = json.loads(args[-1])
            seen.append(request.get("apply"))
            if request.get("apply"):
                self.assertEqual(request.get("authorization"), "bootstrap")
                return json.dumps({"result": {"target": self.target, "steps": []}})
            return json.dumps(fresh)

        def pending(*_):
            raise AssertionError("fresh bootstrap should continue")

        result = change_plan.process(
            self.ctx, self.attempt, self.record, None, self.folder, self.folder, host,
            lambda *_: (_ for _ in ()).throw(AssertionError("authorize")), pending,
        )
        self.assertIsNone(result)
        self.assertIn(True, seen)
        self.assertEqual(read(self.folder / "db-bootstrap.json")["backup"], "fresh-instance")
        self.assertTrue((self.folder / "db-auth-verified.json").exists())

    def test_bootstrap_stops_when_database_is_not_a_fresh_install(self):
        os.environ["INGOT_BOOTSTRAP"] = "1"
        self.addCleanup(os.environ.pop, "INGOT_BOOTSTRAP", None)
        self.reply = {"result": {"target": self.target, "steps": [["baseline", "register", "a" * 64]]}}
        with self.assertRaises(Paused):
            self.execute()
        self.assertFalse((self.folder / "db-bootstrap.json").exists())


if __name__ == "__main__":
    unittest.main()
