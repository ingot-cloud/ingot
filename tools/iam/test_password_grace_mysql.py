"""P2 在无网络 MySQL 中验证游标、并发和回退。"""
import json
import unittest
from datetime import datetime
from database_sources import ROOT
from isolated_mysql import IsolatedMysql
from password_grace import scan, plan, used


class PasswordGraceMysqlTest(unittest.TestCase):
    policy = (72, 30, 7, 3)
    now = datetime(2026, 1, 31, 0, 0)
    proof = {'version': 0, 'sameChange': '2026-01-01 00:00:00', 'limit': 3}

    @classmethod
    def setUpClass(cls):
        cls.mysql = IsolatedMysql().__enter__()
        cls.addClassCleanup(lambda: cls.mysql.__exit__(None, None, None))
        cls.mysql.sql('CREATE DATABASE p2')
        cls.mysql.sql("SET @ingot_platform_hash='fixture';\n" + (ROOT/'databases/init/iam.sql').read_text(), 'p2')
        legacy = ROOT/'ingot-framework/ingot-security/ingot-security-credential-data/src/main/resources/sql/ingot-security-credential-data/legacy-expiration.sql'
        cls.mysql.sql(legacy.read_text(), 'p2')

    def sql(self, statement):
        return self.mysql.sql(statement, 'p2').strip()

    def row(self):
        return json.loads(self.sql(scan(0, 1)))

    def setUp(self):
        self.sql("""DELETE FROM fw_security_password_expiration;
        UPDATE iam_account SET version=0,must_change_password=0,password_changed_at='2026-01-01 00:00:00.123456',
        password_grace_state=NULL;
        INSERT INTO fw_security_password_expiration(user_id,last_changed_at,grace_login_remaining)
        VALUES(900001,'2026-01-01',1);""")

    def test_backfill_exhausted_preview_matches_persisted_decision(self):
        self.sql("UPDATE fw_security_password_expiration SET grace_login_remaining=0")
        now = datetime(2026, 2, 1)
        action, sql, preview = plan(self.row(), self.proof, self.policy, now, 'backfill')
        self.assertEqual('backfill', action)
        self.assertEqual((0, False), preview[-2:])
        self.sql(sql)
        self.assertEqual(('equal', '', preview), plan(self.row(), self.proof, self.policy, now, 'compare'))
        self.assertEqual('policy_change', plan(self.row(), self.proof, (72, 30, 7, 2), now, 'compare')[0])
        with self.assertRaisesRegex(ValueError, 'legacy_cannot_represent'):
            plan(self.row(), None, (72, 30, 7, 2), now, 'rebuild')

    def test_expansion_replay_preserves_history_and_columns(self):
        self.sql("""ALTER TABLE iam_account DROP COLUMN password_grace_state;
        ALTER TABLE fw_security_password_history MODIFY password_hash VARCHAR(255) NOT NULL;
        INSERT INTO fw_security_password_history(user_id,password_hash,sequence_number) VALUES(900001,REPEAT('x',255),1);""")
        ddl = (ROOT/'databases/iam/migrations/046_account_grace.sql').read_text()
        self.sql(ddl)
        self.sql(ddl)
        self.assertEqual('255', self.sql('SELECT LENGTH(password_hash) FROM fw_security_password_history'))
        self.sql("UPDATE fw_security_password_history SET password_hash=REPEAT('y',300)")
        self.assertEqual('300', self.sql('SELECT LENGTH(password_hash) FROM fw_security_password_history'))
        self.assertIsNone(self.row()['state'])

    def test_resume_replay_compare_and_rebuild_without_credentials(self):
        row = self.row()
        self.assertTrue(row['admin'] and row['enabled'])
        self.assertEqual('', self.sql(scan(row['id'], 1)))
        _, sql, _ = plan(row, self.proof, self.policy, self.now, 'backfill')
        self.assertEqual('900001\t1', self.sql(sql))
        self.assertEqual('900001\t0', self.sql(sql))
        new = self.row()
        self.assertEqual(2, used(new['state']))
        self.assertEqual(row['version'], new['version'])
        self.assertEqual(row['changed'], new['changed'])
        self.assertEqual('unchanged', plan(new, self.proof, self.policy, self.now, 'backfill')[0])
        self.assertEqual('equal', plan(new, self.proof, self.policy, self.now, 'compare')[0])
        self.assertEqual('policy_change', plan(new, self.proof, (72, 90, 7, 1), self.now, 'compare')[0])
        self.sql('DELETE FROM fw_security_password_expiration')
        _, sql, _ = plan(new, None, self.policy, self.now, 'rebuild')
        self.sql(sql)
        self.sql(sql)
        self.assertEqual(1, self.row()['remaining'])
        self.assertEqual('equal', plan(self.row(), self.proof, self.policy, self.now, 'compare')[0])

    def test_concurrent_changes_are_skipped_and_ambiguous_rows_quarantined(self):
        row = self.row()
        _, sql, _ = plan(row, self.proof, self.policy, self.now, 'backfill')
        self.sql("UPDATE iam_account SET version=1,password_changed_at=UTC_TIMESTAMP(6)")
        self.assertEqual('900001\t0', self.sql(sql))
        self.assertIsNone(self.row()['state'])
        for values in ({'oldForce': 1}, {'old': '2026-01-02'}, {'remaining': -1}, {'remaining': 4}):
            with self.assertRaises(ValueError):
                plan({**row, **values}, self.proof, self.policy, self.now, 'backfill')
        with self.assertRaises(ValueError):
            plan(row, {}, self.policy, self.now, 'backfill')
        with self.assertRaises(ValueError):
            plan(row, {'version': 0, 'sameChange': row['old']}, self.policy, self.now, 'backfill')
        pending = dict(row, state={'v': 1, 'priorUsed': 0, 'uses': [{'state': 'RESERVED'}]})
        with self.assertRaisesRegex(ValueError, 'pending'):
            plan(pending, None, self.policy, self.now, 'rebuild')

    def test_only_proven_missing_time_is_repaired_and_never_enabled_needs_no_row(self):
        self.sql('UPDATE iam_account SET password_changed_at=NULL')
        _, sql, _ = plan(self.row(), self.proof, self.policy, self.now, 'backfill')
        self.sql(sql)
        self.assertEqual('2026-01-01 00:00:00.000000', self.row()['changed'])
        self.sql('DELETE FROM fw_security_password_expiration; UPDATE iam_account SET password_grace_state=NULL')
        self.assertEqual('unchanged', plan(self.row(), {'version':0,'neverEnabled':True},
                                            self.policy, self.now, 'backfill')[0])
        self.assertEqual('newly_enabled', plan(self.row(), {'version':0,'neverEnabled':True},
                                                self.policy, self.now, 'compare')[0])


if __name__ == '__main__':
    unittest.main()
