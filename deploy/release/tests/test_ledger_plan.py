"""账本动作只由空库、PREPARE 和 REQUIRED 决定，不连接数据库。"""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tool"))
import ledger
from materials import Invalid


class LedgerPlanTest(unittest.TestCase):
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
