"""独立library脚本在无网络临时MySQL的重放和隔离验证。"""
import unittest
from generate_framework_databases import ROOT, CREATE, catalog
from isolated_mysql import IsolatedMysql


class FrameworkSchemasMysqlTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.mysql = IsolatedMysql().__enter__()
        cls.addClassCleanup(lambda: cls.mysql.__exit__(None, None, None))

    def test_each_library_initializes_only_the_selected_database_and_replays(self):
        self.mysql.sql('CREATE DATABASE unrelated;CREATE TABLE unrelated.sentinel(id INT PRIMARY KEY);INSERT INTO unrelated.sentinel VALUES(1);')
        for index, entry in enumerate(catalog()['modules']):
            with self.subTest(module=entry['module']):
                database = 'framework_module_' + str(index)
                self.mysql.sql('CREATE DATABASE ' + database)
                sql = (ROOT / entry['schema']).read_text()
                self.mysql.sql(sql, database)
                first = self.mysql.sql('SHOW TABLES', database).strip().splitlines()
                self.assertEqual(sorted(entry['tables']), first)
                definitions = self.mysql.sql(';'.join('SHOW CREATE TABLE `' + name + '`' for name in first), database)
                self.mysql.sql(sql, database)
                self.assertEqual(definitions, self.mysql.sql(';'.join('SHOW CREATE TABLE `' + name + '`' for name in first), database))
                for table in first:
                    self.assertEqual('0', self.mysql.sql('SELECT COUNT(*) FROM `' + table + '`', database).strip())
                self.assertEqual('1', self.mysql.sql('SELECT COUNT(*) FROM unrelated.sentinel', database).strip())
                self.assertEqual('1', self.mysql.sql('SELECT @@FOREIGN_KEY_CHECKS', database).strip())

    def test_file_audit_upgrade_and_restore_including_extensions(self):
        database = 'file_retention'
        self.mysql.sql('CREATE DATABASE ' + database + ' CHARACTER SET utf8mb4')
        self.mysql.sql((ROOT / 'databases/init/file.sql').read_text(), database)
        self.mysql.sql('DROP TABLE file_audit_archive, file_policy_audit', database)
        migration = ROOT / 'databases/file/migrations/001_audit_retention.sql'
        self.mysql.sql(migration.read_text() * 2, database)
        self.mysql.sql("""
            INSERT INTO file_audit_archive VALUES
            ('a',1,'req','1',NULL,'UPDATE_POLICY','COMMITTED','调整',NULL,NULL,'MEMBER_AVATAR','{}',2),
            ('b',1,'req','1',NULL,'STORAGE_UPDATE','COMMITTED',NULL,'space','42',NULL,NULL,2);
        """, database)
        self.mysql.sql(migration.with_suffix('.rollback.sql').read_text(), database)
        self.assertEqual('2\t1\t1\t0', self.mysql.sql("""
            SELECT (SELECT COUNT(*) FROM file_audit),
                   (SELECT COUNT(*) FROM file_policy_audit WHERE policy_id='MEMBER_AVATAR'),
                   (SELECT COUNT(*) FROM file_storage_audit WHERE tenant_id='42'),
                   (SELECT COUNT(*) FROM file_audit_archive)
        """, database).strip())

    def test_file_seed_preserves_chinese_labels_on_latin1_connection(self):
        database = 'file_seed_labels'
        self.mysql.sql('CREATE DATABASE ' + database + ' CHARACTER SET utf8mb4')
        seed = (ROOT / 'databases/init/file.sql').read_text(encoding='utf-8')
        self.mysql.sql("SET NAMES latin1;\n" + seed, database)
        self.assertEqual('默认私有空间', self.mysql.sql(
            "SELECT display_name FROM file_storage WHERE storage_id='default'", database).strip())
        purposes = ['成员头像', '组织标志', '应用图标', '导出文件', '导入文件', '业务附件', '公开资源']
        self.assertCountEqual(
            [prefix + purpose for prefix in ('默认', '受限') for purpose in purposes],
            self.mysql.sql("SELECT JSON_UNQUOTE(JSON_EXTRACT(settings, '$.name')) FROM file_policy",
                           database).splitlines())

    def test_account_security_upgrades_match_fresh_schema_and_preserve_state(self):
        modules = {entry['module']: (ROOT / entry['schema']).read_text() for entry in catalog()['modules']}
        for service, migration in [('iam', '045_account_security'), ('member', '001_pending_auto_lock')]:
            with self.subTest(service=service):
                database = 'account_upgrade_' + service
                self.mysql.sql('CREATE DATABASE ' + database)
                lock = 'fw_security_account_lock_state'
                expiry = 'fw_security_password_expiration'
                self.mysql.sql(modules['ingot-security-account-adapter'], database)
                if service == 'iam':
                    self.mysql.sql(modules['ingot-security-credential-data'], database)
                    self.mysql.sql(modules['ingot-security-credential-data-legacy'], database)
                self.mysql.sql(f"INSERT INTO {lock}(user_id,locked,failed_login_count) VALUES(1,1,4),(2,0,5)", database)
                show = f'SHOW CREATE TABLE {lock};'
                if service == 'iam':
                    show += f'SHOW CREATE TABLE {expiry};'
                fresh = self.mysql.sql(show, database)
                self.mysql.sql(f'ALTER TABLE {lock} DROP KEY idx_pending_auto_lock, DROP COLUMN pending_auto_lock_id', database)
                if service == 'iam':
                    self.mysql.sql(f'ALTER TABLE {expiry} MODIFY expires_at DATETIME NOT NULL', database)
                path = ROOT / 'databases' / service / 'migrations' / (migration + '.sql')
                self.mysql.sql(path.read_text(), database)
                self.assertEqual(fresh, self.mysql.sql(show, database))
                self.assertEqual(['1\t4\tNULL', '0\t5\tNULL'], self.mysql.sql(
                    f'SELECT locked,failed_login_count,pending_auto_lock_id FROM {lock} ORDER BY user_id', database
                ).splitlines())
                if service == 'iam':
                    self.mysql.sql(f"UPDATE {lock} SET pending_auto_lock_id='fixture' WHERE user_id=2", database)
                    self.mysql.sql(f'INSERT INTO {expiry}(user_id,last_changed_at) VALUES(2,UTC_TIMESTAMP())', database)
                checks = self.mysql.sql(path.with_suffix('.rollback.sql').read_text(), database)
                self.assertEqual(['1', '1'] if service == 'iam' else ['0'], checks.splitlines())
                if service == 'iam':
                    self.assertEqual('fixture', self.mysql.sql(
                        f'SELECT pending_auto_lock_id FROM {lock} WHERE user_id=2', database).strip())

    def test_member_and_security_consume_the_exact_library_table_definitions(self):
        for service, path in catalog()['serviceBundles'].items():
            with self.subTest(service=service):
                database = 'framework_consumer_' + service
                self.mysql.sql('CREATE DATABASE ' + database)
                self.mysql.sql((ROOT / path).read_text(), database)
                required = [entry for entry in catalog()['modules'] if service in entry['services']]
                for entry in required:
                    for table in entry['tables']:
                        self.assertEqual('0', self.mysql.sql('SELECT COUNT(*) FROM `' + table + '`', database).strip())
                        self.assertTrue(self.mysql.sql('SHOW CREATE TABLE `' + table + '`', database))


if __name__ == '__main__':
    unittest.main()
