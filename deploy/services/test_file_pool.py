"""使用 Compose 实际展开隔离模板，无需连接目标服务。"""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from file_pool import HERE, cpu_plan, generate, validate


class PoolTest(unittest.TestCase):
    def test_cpuset(self):
        for a, b in [("1", "01"), ("1,1", "3"), (None, "3"), ("0-1", "2"), ("1", "")]:
            with self.assertRaises(ValueError):
                cpu_plan(a, b)
        self.assertNotIn("cpuset", generate()["services"]["ingot-gateway"])
        config = generate(cpu_plan("0,1,2", "4,5,6"))["services"]
        self.assertEqual("4,5,6", config["ingot-file"]["cpuset"])
        self.assertEqual("0,1,2", config["ingot-member"]["cpuset"])

    @unittest.skipUnless(shutil.which("docker"), "需要 Compose CLI")
    def test_isolation(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            config = root / "pool.yml"
            subprocess.run(["python3", str(HERE / "file_pool.py"), str(config),
                            "--business-cpus", "0,1,2", "--file-cpus", "4,5,6"], check=True)
            runtime = root / "services-env"
            runtime.mkdir()
            for name in ("auth", "iam", "gateway", "security", "bff", "member", "file"):
                (runtime / (name + ".env")).touch()
            (runtime / "common.env").write_text(
                "FC1_ENABLED=true\nFC1_BUSINESS_ENABLED=true\nMYSQL_HOST=mysql-db\n"
                "FC1_FILE_ORIGIN=https://ingot-file:5500\nFC1_EDGE_SECRET=" + "p"*32 + "\n" +
                "".join(n + "_AUTHORITY_HMAC_KEY=" + n*12 + "\n" for n in ("IAM","MEMBER","GATEWAY","FILE")))
            env = dict(PATH=os.environ["PATH"], HOME=os.environ["HOME"], REGISTRY_URL="registry.local",
                       IAM_DATABASE="ingot_iam", DOCKER_VOLUME="/store/business", FILE_POOL_VOLUME="/store/file",
                       FILE_MYSQL_HOST="mysql-file", FC1_TLS_ROOT="/store/tls",
                       FILE_ENTRY_AUTHORITY_HMAC_KEY="b"*44, FC1_AUTH_PEER_SHA256="1"*64, FC1_FILE_PEER_SHA256="2"*64,
                       FC1_IAM_STORE_PASSWORD="test-iam", FC1_MEMBER_STORE_PASSWORD="test-member",
                       FC1_AUTH_STORE_PASSWORD="test-auth", FC1_FILE_STORE_PASSWORD="test-file", GATEWAY_PORT="7980", VIRTUAL_HOST="example.invalid")
            env.update({k.upper()+"_VERSION": "testing" for k in
                        ("auth", "bff", "file", "gateway", "iam", "member", "security")})
            data = subprocess.check_output(["docker", "compose", "-f", str(config), "config", "--format", "json"],
                                           cwd=root, env=env)
            plan = cpu_plan("0,1,2", "4,5,6")
            self.assertNotIn("ingot-file-gateway", json.loads(data)["services"])
            valid = json.loads(data)
            validate(valid, plan)
            for service in ("ingot-file", "ingot-file-member", "ingot-file-iam", "ingot-file-auth"):
                health = valid["services"][service]["healthcheck"]
                self.assertIn("--cacert", health["test"])
                self.assertIn("--resolve", health["test"])
                self.assertTrue(health["test"][-1].startswith("https://" + service + ":"))
                broken = json.loads(data)
                broken["services"][service]["healthcheck"]["test"] = ["CMD", "curl", "http://localhost"]
                with self.assertRaises(ValueError):
                    validate(broken, plan)
            with self.assertRaises(ValueError):
                validate(json.loads(data))
            wrong = json.loads(data)
            wrong["services"]["ingot-file-auth"]["cpuset"] = "0,1,2"
            with self.assertRaises(ValueError):
                validate(wrong, plan)
            for node, key, value in [("file", "MYSQL_HOST", "mysql-db"),
                                     ("file", "FC1_IAM_ORIGIN", "http://ingot-iam:5200"),
                                     ("file-auth", "MYSQL_HOST", "stale"),
                                     ("file-member", "SERVER_SSL_ENABLED", "false"),
                                     ("file-iam", "MANAGEMENT_PORT", "6100"),
                                     ("file", "MANAGEMENT_SERVER_SSL_ENABLED", "false"),
                                     ("file-iam", "SERVER_SSL_KEY_STORE_PASSWORD", ""),
                                     ("file", "FC1_IAM_ORIGIN", "http://ingot-file-iam:5200"),
                                     ("member", "JAVA_TOOL_OPTIONS", ""),
                                     ("file", "DRUID_WEB_STAT_ENABLED", "true"),
                                     ("file", "SPRING_APPLICATION_JSON", "{}"),
                                     ("file", "FC1_EDGE_SECRET", ""),
                                     ("file-member", "MEMBER_AUTHORITY_HMAC_KEY", "other"),
                                     ("file", "VIRTUAL_HOST", "public"),
                                     ("iam", "FC1_FILE_ORIGIN", "http://wrong:5500"),
                                     ("gateway", "FC1_ENABLED", "true")]:
                changed = json.loads(data)
                changed["services"]["ingot-" + node]["environment"][key] = value
                with self.assertRaises(ValueError):
                    validate(changed, plan)
