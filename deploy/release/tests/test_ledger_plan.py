"""离线验证账本动作和运行文件解析，不连接数据库。"""
import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tool"))
sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "services"))
import ledger
from materials import Invalid
from runtime_env import Problem, encode_env


class LedgerPlanTest(unittest.TestCase):
    def test_setup_literals_are_preserved_for_offline_ledger(self):
        with tempfile.TemporaryDirectory() as directory:
            cfg = Path(directory)
            runtime = cfg / "runtime"
            runtime.mkdir()
            group = cfg / "nacos/TEST_GROUP"
            group.mkdir(parents=True)
            (group / "in-database.yml").write_text("ingot: {security: {ledger: {storage-mode: standalone}}}")
            settings = dict(incarnation="synthetic-instance", **{
                "current-key-id": "v1", "encryption-keys": {"v1": "${KEY}"}, "index-key": "${INDEX}",
            })
            (group / "in-service-auth.yml").write_text(json.dumps({"ingot": {"security": {"ledger": settings}}}))
            (runtime / "common.env").write_text(encode_env(dict(
                NACOS_GROUP="TEST_GROUP", MYSQL_USERNAME="common", KEY="data", INDEX="index")))
            password = "synthetic! $value#'a=b"
            auth = runtime / "auth.env"
            content = encode_env(dict(MYSQL_USERNAME="app", MYSQL_PASSWORD=password))
            auth.write_text(content)
            values = ledger.environment(cfg)
            self.assertEqual(values["LEDGER_JDBC_USER"], "app")
            self.assertEqual(values["LEDGER_JDBC_PASSWORD"], password)
            for bad in ("MYSQL_PASSWORD=other", "BAD='unfinished"):
                auth.write_text(content + bad)
                with self.assertRaises(Problem):
                    ledger.environment(cfg)

    def test_empty_prepare_and_required(self):
        self.assertEqual(ledger.actions_for(True, {}, ""), ["initialize", "promote"])
        counts = {name: 0 for name in ledger.TABLES}
        counts[ledger.TABLES[0]] = 1
        self.assertEqual(ledger.actions_for(True, counts, "PREPARE"), ["promote"])
        self.assertEqual(ledger.actions_for(True, counts, "REQUIRED"), [])

    def test_existing_rows_are_refused(self):
        counts = {name: 0 for name in ledger.TABLES}
        counts[ledger.TABLES[0]] = 1
        counts[ledger.TABLES[1]] = 2
        with self.assertRaises(Invalid):
            ledger.actions_for(True, counts, "PREPARE")
        with self.assertRaises(Invalid):
            ledger.actions_for(False, {}, "")


if __name__ == "__main__":
    unittest.main()
