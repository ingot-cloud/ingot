"""仅用本机已缓存镜像和随机回环端口验证双账号、单凭据及历史 age 制品。"""
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
import time
import unittest


def docker(*args, data=None, check=True):
    return subprocess.run(["docker", *args], input=data, capture_output=True, timeout=90, check=check)


@unittest.skipUnless(os.environ.get("INGOT_RECOVERY_TOOL_IMAGE"), "requires isolated Docker rehearsal")
class IssuerTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.folder = Path(temp.name)
        self.folder.chmod(0o700)

    def container(self, port, *args):
        cid = docker("run", "-d", "--pull=never", "--rm", "-p", f"127.0.0.1::{port}", *args).stdout.decode().strip()
        self.addCleanup(docker, "stop", "-t", "3", cid)
        return int(docker("port", cid, str(port)).stdout.split(b":")[1])

    def test_mysql_two_principals(self):
        import pymysql
        secret = secrets.token_hex(24)
        path = self.folder / "password"
        path.write_text(secret)
        path.chmod(0o600)
        port = self.container(3306, "-v", f"{self.folder}:/run/test:ro", "--tmpfs", "/var/lib/mysql",
                              "-e", "MYSQL_ROOT_PASSWORD_FILE=/run/test/password", "mysql:8.4")

        def connect(user, password):
            conn = pymysql.connect(host="127.0.0.1", user=user, port=port, password=password,
                                   read_timeout=4, connect_timeout=3, autocommit=True)
            self.addCleanup(lambda: conn.close() if conn.open else None)
            return conn.cursor()

        for _ in range(60):
            try:
                admin = connect("root", secret)
                break
            except pymysql.Error:
                time.sleep(1)
        else:
            self.fail("temporary database unavailable")
        admin.execute("CREATE DATABASE simulation")
        admin.execute("CREATE TABLE simulation.probe(id INT PRIMARY KEY)")
        admin.execute("INSERT INTO simulation.probe VALUES(1)")
        credentials = [secrets.token_hex(32) for _ in range(2)]
        clients = []
        for user, password in zip(["previous", "replacement"], credentials):
            admin.execute("CREATE USER %s@'%%' IDENTIFIED BY %s", (user, password))
            admin.execute("GRANT SELECT ON simulation.probe TO %s@'%%'", (user,))
            client = connect(user, password)
            client.execute("SELECT id FROM simulation.probe")
            self.assertEqual(client.fetchone(), (1,))
            clients.append(client)
        clients[0].execute("SELECT CONNECTION_ID()")
        thread = clients[0].fetchone()[0]
        admin.execute("ALTER USER 'previous'@'%' ACCOUNT LOCK")
        with self.assertRaises(pymysql.Error):
            connect("previous", credentials[0])
        admin.execute("KILL CONNECTION %s", (thread,))
        with self.assertRaises(pymysql.Error):
            clients[0].execute("SELECT id FROM simulation.probe")
        clients[1].execute("SELECT id FROM simulation.probe")
        self.assertEqual(clients[1].fetchone(), (1,))
        admin.execute("DROP USER 'previous'@'%'")

    def test_redis_single_credential(self):
        import redis
        old, new = secrets.token_hex(32), secrets.token_hex(32)
        conf = self.folder / "redis.conf"
        conf.write_text("requirepass " + old + '\nsave ""\nappendonly no\n')
        conf.chmod(0o600)
        port = self.container(6379, "--tmpfs", "/data", "-v", f"{self.folder}:/run/test:ro",
                              "--user", f"{os.getuid()}:{os.getgid()}", "redis:7-alpine", "redis-server", "/run/test/redis.conf")

        def client(password):
            r = redis.Redis(host="127.0.0.1", port=port, password=password, socket_timeout=2,
                            retry=redis.retry.Retry(redis.backoff.NoBackoff(), 0))
            self.addCleanup(r.close)
            return r
        original = client(old)
        for _ in range(20):
            try:
                original.set("simulated", "active")
                break
            except redis.ConnectionError:
                time.sleep(0.25)
        else:
            self.fail("temporary cache unavailable")
        session = original.client_id()
        original.config_set("requirepass", new)
        fresh = client(new)
        self.assertEqual(fresh.get("simulated"), b"active")
        self.assertEqual(original.get("simulated"), b"active")
        fresh.execute_command("CLIENT", "KILL", "ID", str(session))
        with self.assertRaises(redis.AuthenticationError):
            original.get("simulated")
        with self.assertRaises(redis.AuthenticationError):
            client(old).ping()
        self.assertEqual(fresh.get("simulated"), b"active")

    def test_age_scope(self):
        from pyrage.x25519 import Identity
        identity = [Identity.generate(), Identity.generate()]
        image = os.environ["INGOT_RECOVERY_TOOL_IMAGE"]
        def apply(action, index, content):
            path = self.folder / "credential"
            key = identity[index]
            path.write_text(str(key if action == "decrypt" else key.to_public()))
            path.chmod(0o600)
            return docker("run", "--rm", "--pull=never", "--network=none", "-i",
                          "-v", f"{self.folder}:/run/test:ro", "--entrypoint", "ingot-age", image,
                          action, "PUBLIC_KEY", "/run/test/credential", data=content, check=False)
        for i in range(2):
            data = secrets.token_bytes(64)
            package = apply("encrypt", i, data)
            self.assertEqual(package.returncode, 0)
            self.assertNotEqual(apply("decrypt", 1-i, package.stdout).returncode, 0)
            self.assertTrue(apply("decrypt", i, package.stdout).stdout == data)


if __name__ == "__main__":
    unittest.main()
