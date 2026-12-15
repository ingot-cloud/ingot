"""Opt-in rehearsal. Only synthetic Setup checkouts, disposable MySQL and offline ingot-age."""
import hashlib
import io
import json
import os
import secrets
import shutil
import subprocess
import sys
import tarfile
import time
import unittest
import uuid

import test_setup as fixture

ROOT = fixture.ROOT
sys.path.insert(0, str(ROOT / "deploy/release/tool"))
import ledger

IMAGE = os.environ.get("INGOT_RECOVERY_TOOL_IMAGE")
PROVIDER = ROOT / "ingot-service/ingot-auth/ingot-auth-provider/build/libs"
LAUNCHER = "org.springframework.boot.loader.launch.PropertiesLauncher"
ADMIN = "com.ingot.cloud.auth.ledger.LedgerAdministration"


def docker(*args, data=None, success=True):
    result = subprocess.run(["docker", *args], input=data, capture_output=True, timeout=90)
    if (result.returncode == 0) != success:
        raise AssertionError(f"unexpected docker {args[0]} result, output suppressed")
    return result.stdout


@unittest.skipUnless(IMAGE, "Set INGOT_RECOVERY_TOOL_IMAGE to the locally built release tool")
class RecoveryTest(unittest.TestCase):
    def setUp(self):
        self.fixture = fixture.SetupTest()
        self.addCleanup(self.fixture.doCleanups)
        self.fixture.setUp()
        self.private = self.fixture.root.parent
        self.password = self.credential("db")
        self.identity = self.credential("offline")
        self.wrong = self.credential("wrong")
        self.recipient = self.identity
        self.mode = "PASSPHRASE"
        if shutil.which("age-keygen"):
            self.mode = "PUBLIC_KEY"
            self.recipient = self.credential("public")
            for path in (self.identity, self.wrong):
                pair = subprocess.run(["age-keygen"], check=True, capture_output=True, timeout=30).stdout
                path.write_bytes(pair)
            public, = [line.split(b": ", 1)[1] for line in self.identity.read_bytes().splitlines()
                       if line.startswith(b"# public key: ")]
            self.recipient.write_bytes(public)
        self.jar, = [jar for jar in PROVIDER.glob("*.jar") if not jar.name.endswith("-plain.jar")]
        self.mysql = docker("run", "--rm", "--pull=never", "-d", "-p", "127.0.0.1::3306",
                            "-v", f"{self.password.parent}:/run/test:ro", "--tmpfs", "/var/lib/mysql:rw,size=1024m",
                            "-e", "MYSQL_ROOT_PASSWORD_FILE=/run/test/credential", "mysql:8.4").decode().strip()
        self.addCleanup(docker, "stop", self.mysql)
        self.port = docker("port", self.mysql, "3306").decode().strip().split(":")[-1]
        for _ in range(60):
            try:
                self.sql(b"SELECT 1")
                break
            except AssertionError:
                time.sleep(1)
        else:
            self.fail("isolated MySQL unavailable")
        self.sql(b"CREATE DATABASE original; CREATE DATABASE restored;")
        self.user_password = secrets.token_hex(32)
        self.sql((f"CREATE USER 'fixture'@'%' IDENTIFIED BY '{self.user_password}';"
                  "GRANT SELECT, INSERT, UPDATE, DELETE ON original.* TO 'fixture'@'%';"
                  "GRANT SELECT, INSERT, UPDATE, DELETE ON restored.* TO 'fixture'@'%';").encode())
        for file in sorted((ROOT / "databases/auth/migrations").glob("*.sql")):
            self.sql(file.read_bytes(), "original")

    def credential(self, name):
        directory = self.private / name
        directory.mkdir(mode=0o700)
        path = directory / "credential"
        path.write_text(secrets.token_hex(32))
        path.chmod(0o600)
        return path

    def sql(self, statement, database=""):
        return docker("exec", "-i", self.mysql, "sh", "-c",
                      'MYSQL_PWD=$(cat /run/test/credential) mysql -h127.0.0.1 -uroot -N ' + database, data=statement)

    def age(self, action, data, credential, success=True):
        return docker("run", "--rm", "--pull=never", "--network=none", "-i",
                      "-v", f"{credential.parent}:/run/test:ro", "--entrypoint", "ingot-age", IMAGE,
                      action, self.mode, "/run/test/credential", data=data, success=success)

    def maintain(self, base, action, *, restore_id=None, replacement=None, success=True):
        values = ledger.environment(base)
        self.assertEqual("standalone", values["LEDGER_STORAGE_MODE"])
        prefix = f"jdbc:mysql://127.0.0.1:{self.port}/original?"
        self.assertTrue(values["LEDGER_JDBC_URL"].startswith(prefix))
        if replacement is not None:
            values["LEDGER_JDBC_PASSWORD"] = replacement
        if restore_id:
            values["LEDGER_JDBC_URL"] = values["LEDGER_JDBC_URL"].replace("/original?", "/restored?")
            values["LEDGER_RESTORED_INCARNATION"] = values["LEDGER_INCARNATION"]
            values["LEDGER_INCARNATION"] = restore_id
        result = subprocess.run(["java", "-Dloader.main=" + ADMIN, "-cp", self.jar, LAUNCHER, action],
                                env={**self.fixture.env, **values}, capture_output=True, timeout=60)
        self.assertEqual(success, result.returncode == 0, action)
        self.assertTrue(all(value.encode() not in result.stdout + result.stderr for value in
                            (values["LEDGER_INDEX_KEY"], values["LEDGER_ENCRYPTION_KEYS"], values["LEDGER_JDBC_PASSWORD"])))

    def test_dev(self):
        self.rehearse("dev")

    def test_shared(self):
        self.rehearse("test")

    def rehearse(self, env):
        fx = self.fixture
        args = ["--env", env]
        base, config = fx.dev, fx.config
        if env != "dev":
            base = self.private / "shared" / env
            base.mkdir(mode=0o700, parents=True)
            config = base / "env.gradle"
            args += ["--env-root", base.parent]
            source = fx.root / "nacos" / fixture.GROUPS[env] / "in-database.yml"
            source.write_text(source.read_text().replace("storage-mode: group-replication", "storage-mode: standalone"))
        inputs = dict(fixture.INPUT, NACOS_SERVER_ADDR="fixture:8848", MYSQL_USERNAME="fixture",
                      MYSQL_HOST="127.0.0.1", MYSQL_PORT=self.port, MYSQL_PASSWORD=self.user_password,
                      AUTH__MYSQL_DATABASE="original")
        fx.configure("mode = 'NEW'; idea { enabled = false }", inputs, path=config)
        fx.cmd("setup", *args)
        report = json.loads(fx.cmd("inventory", *args))
        self.maintain(base, "initialize")
        self.maintain(base, "promote")
        dump = docker("exec", self.mysql, "sh", "-c",
                      "MYSQL_PWD=$(cat /run/test/credential) mysqldump -uroot --single-transaction --set-gtid-purged=OFF original")
        self.maintain(base, "allow-switch")  # The backup now predates a committed change.
        archive = io.BytesIO()
        with tarfile.open(fileobj=archive, mode="w") as tar:
            for entry in (config, base / "inputs.env", base / "secrets.json", base / ".manifest.json",
                          base / "runtime", base / "field-keys", base / "nacos", *([base / "compose.env"] if env != "dev" else [])):
                tar.add(entry, arcname=entry.relative_to(config.parent))
        encrypted = self.age("encrypt", archive.getvalue(), self.recipient)
        archive.close()
        # Simulate a separately retained, operator-verified record. No runtime policy service is involved.
        record = self.private / "authority"
        record.mkdir(mode=0o700)
        current = record / "checkpoint.json"
        expected = dict(environment=env, instance=report["incarnation"], generation=report["h2"]["generation"],
                        archive=hashlib.sha256(encrypted).hexdigest(), database=hashlib.sha256(dump).hexdigest())
        current.write_text(json.dumps(expected))
        self.age("decrypt", encrypted, self.wrong, success=False)
        self.age("decrypt", encrypted[:-1], self.identity, success=False)

        # Empty the synthetic preparation slot. Recreate the same absolute paths on fresh storage.
        self.assertTrue(base.is_relative_to(self.private) and not base.is_relative_to(ROOT))
        config.unlink()
        shutil.rmtree(base)
        fx.cmd("inventory", *args, ok=False)
        config.parent.mkdir(mode=0o700, exist_ok=True)
        self.assertEqual(json.loads(current.read_text()), expected)
        plaintext = self.age("decrypt", encrypted, self.identity)
        with tarfile.open(fileobj=io.BytesIO(plaintext)) as tar:
            self.assertTrue(all(m.isfile() or m.isdir() for m in tar))
            tar.extractall(config.parent, filter="data")
        for path in [config, base, *base.rglob("*")]:
            path.chmod(0o700 if path.is_dir() else 0o600)
        recovered = json.loads(fx.cmd("inventory", *args))
        self.assertEqual(report, recovered)
        self.assertEqual(json.loads(current.read_text()), dict(environment=recovered["environment"],
                         instance=recovered["incarnation"], generation=recovered["h2"]["generation"],
                         archive=hashlib.sha256(encrypted).hexdigest(), database=hashlib.sha256(dump).hexdigest()))
        self.maintain(base, "stop-switch")
        self.sql(dump, "restored")
        self.maintain(base, "restore-prepare", restore_id=report["incarnation"], success=False)
        new_id = uuid.uuid4().hex
        self.maintain(base, "restore-prepare", restore_id=new_id)
        self.maintain(base, "promote", restore_id=new_id)
        self.maintain(base, "stop-switch", restore_id=report["incarnation"], success=False)
        self.maintain(base, "stop-switch", restore_id=new_id)
        self.assertEqual(b"REQUIRED\n", self.sql(b"SELECT mode FROM auth_security_control", "restored"))

        # Issuer-side reset must invalidate the old credential, without changing any ledger key.
        replacement = secrets.token_hex(32)
        self.sql(f"ALTER USER 'fixture'@'%' IDENTIFIED BY '{replacement}'".encode())
        self.maintain(base, "stop-switch", restore_id=new_id, success=False)
        self.maintain(base, "stop-switch", restore_id=new_id, replacement=replacement)
        if env == "dev":
            # Simulate complete loss on a different, empty target. Do not reuse the original data source.
            empty = fixture.SetupTest()
            self.addCleanup(empty.doCleanups)
            empty.setUp()
            empty.fresh()
            rebuilt = json.loads(empty.cmd("inventory", "--env", env))
            self.assertNotEqual(report["incarnation"], rebuilt["incarnation"])
            self.assertNotEqual(report["h2"]["rootSpkiSha256"], rebuilt["h2"]["rootSpkiSha256"])


if __name__ == "__main__":
    unittest.main()
