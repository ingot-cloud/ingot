"""Offline acceptance fixtures. No live environment directory, IDE workspace or database is used."""
import base64
import fcntl
import hashlib
import importlib.util
import json
import os
import re
from pathlib import Path
import shlex
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest
import xml.etree.ElementTree as ET
import zipfile

from contract import Contract, DEPLOY, GROUPS, ROOT, module, yaml
from runtime_env import ALL_SERVICES, SERVICES, Problem, encode_env, memory_bytes, parse_env, read_env

PLUGIN = Path("ingot-plugin/ingot-environment-plugin")
INTEGRATION_TESTS = ROOT / PLUGIN / "integration-tests"
SPECIAL = "fixture ' $dollar # path\\dir & <xml> \"ok\""
INPUT = dict(NACOS_USERNAME="fixture", NACOS_PASSWORD=SPECIAL, REDIS_PASSWORD="only-in-fixture",
             MYSQL_USERNAME="db", MYSQL_PASSWORD="sample", IAM_DATABASE="fixture_iam",
             MINIO_ACCESS_KEY="fixture", MINIO_SECRET_KEY="sample", IAM__MYSQL_USERNAME="iam",
             MINIO_URL="https://minio:9000", FC1_ENABLED="false", FC1_BUSINESS_ENABLED="false",
             FC1_MANAGEMENT_ENABLED="false")


def fixture_compose(path, env, database="fixture_iam"):
    content = path.read_text().replace("\nIAM_DATABASE=\n", f"\nIAM_DATABASE={database}\n")
    return re.sub(r"(?m)^([A-Z]+_VERSION)=$", rf"\1=2.0.0-{env}-amd64-fixture", content)


def groovy_literal(value):
    return "'" + str(value).replace("\\", "\\\\").replace("'", "\\'") + "'"


class ProdImageMemoryTest(unittest.TestCase):
    def test_default_heap_fits_each_deployment_template(self):
        def bytes_for(value):
            size = memory_bytes(value)
            self.assertIsNotNone(size, value)
            return size

        def sizes(args, prefix):
            return [bytes_for(arg[len(prefix):]) for arg in args if arg.startswith(prefix)]

        templates = {path.name: read_env(path) for path in sorted((DEPLOY / "env-templates").glob("env.*.template"))}
        self.assertTrue(templates)
        for service in SERVICES:
            dockerfile = ROOT / module(service) / "src/main/docker/prod/Dockerfile"
            options = re.search(r'^ENV JAVA_OPTS="([^"]+)"', dockerfile.read_text(), re.MULTILINE)
            self.assertIsNotNone(options, dockerfile)
            args = shlex.split(options[1].replace("\\\n", " "))
            initial_heap = sizes(args, "-Xms")
            fixed_heap = sizes(args, "-Xmx")
            metaspace = sizes(args, "-XX:MaxMetaspaceSize=")
            direct_memory = sizes(args, "-XX:MaxDirectMemorySize=")
            with self.subTest(service=service):
                self.assertEqual(initial_heap, [bytes_for("128m")])
                self.assertEqual(len(metaspace), 1)
                self.assertLessEqual(len(direct_memory), 1)
                if service in ("bff", "security"):
                    self.assertEqual(fixed_heap, [bytes_for("512m")])
                else:
                    self.assertFalse(fixed_heap)
                    self.assertIn("-XX:+UseContainerSupport", args)
                    self.assertNotIn("-XX:-UseContainerSupport", args)
                    self.assertEqual([arg for arg in args if arg.startswith("-XX:MaxRAMPercentage=")],
                                     ["-XX:MaxRAMPercentage=50"])
            for template, inputs in templates.items():
                with self.subTest(service=service, template=template):
                    limit = bytes_for(inputs[f"{service.upper()}_MEMORY"])
                    maximum_heap = fixed_heap[0] if fixed_heap else limit // 2
                    self.assertLessEqual(max(initial_heap, default=0), maximum_heap)
                    budget = maximum_heap + sum(metaspace) + sum(direct_memory)
                    self.assertLess(budget, limit, "No room for JVM overhead outside the configured memory pools")


class SetupTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(prefix="ingot env ")
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve() / "checkout"
        self.tool = self.root / "services-env"
        self.tool.mkdir(parents=True)
        for name in ["setup.sh", "env.gradle.example"]:
            shutil.copy2(ROOT / "services-env" / name, self.tool)
        # Reuse the compiled CLI across the many isolated checkouts. The separate
        # Gradle integration suite runs the real wrapper and included build.
        libs = PLUGIN / "cli/build/install/cli/lib"
        self.assertTrue((ROOT / libs).is_dir(), f"Run ./gradlew -p {PLUGIN} :cli:installDist first")
        # A fresh Git checkout omits build outputs, so link the CLI on first use in each checkout.
        wrapper = self.root / "gradlew"
        wrapper.write_text(
            '#!/bin/sh\nset -eu\n'
            f'd="$(dirname "$0")/{libs.parent}"\n'
            'mkdir -p "$d"\n'
            f'[ -d "$d/lib" ] || ln -s {shlex.quote(str(ROOT / libs))} "$d/lib"\n'
        )
        wrapper.chmod(0o755)
        for group in GROUPS.values():
            target = self.root / "nacos" / group
            target.mkdir(parents=True)
            for path in (ROOT / "nacos" / group).glob("in-*.yml"):
                shutil.copy2(path, target)
        self.deploy = self.root / "deploy/services"
        self.deploy.mkdir(parents=True)
        for name in ["preflight.py", "runtime_env.py", "direct_delivery.py", "direct_material.py", "swarm_deploy.py", "swarm_capacity.py", "docker-compose.yml", "docker-compose.standalone.yml",
                     "run-iam.sh", "standalone-deploy.sh", "swarm-deploy.sh"]:
            shutil.copy2(DEPLOY / name, self.deploy)
        shutil.copytree(DEPLOY / "env-templates", self.deploy / "env-templates")
        for s in ALL_SERVICES:
            src = module(s) / "src/main"
            for path in [*(ROOT / src / "resources").glob("application*.yml"), *(ROOT / src / "docker").glob("*/Dockerfile")]:
                target = self.root / path.relative_to(ROOT)
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(path, target)
        self.config = self.tool / "env.gradle"
        self.dev = self.tool / "dev"
        self.idea = self.root / ".idea/runConfigurations"
        self.env = {k: os.environ[k] for k in ("PATH", "HOME", "TMPDIR", "VIRTUAL_ENV") if k in os.environ}
        self.env["PYTHONDONTWRITEBYTECODE"] = "1"

    def cmd(self, *args, ok=True, cwd=None, env=None, program=None):
        result = subprocess.run([*(program or [self.tool / "setup.sh"]), *args], cwd=cwd or self.root,
                                env=env or self.env, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=45)
        message = result.stdout + result.stderr
        if not program:
            self.assertNotIn("only-in-fixture", message)
            self.assertNotIn(SPECIAL, message)
        if (result.returncode == 0) != ok:
            self.fail(message[-900:] if not program else "deployment command failed: " + result.stderr[:350])
        return result.stdout if program else message

    def configure(self, settings, values=None, path=None):
        path = path or self.config
        fields = "\n".join(f"{name} = {groovy_literal(value)}" for name, value in (values or {}).items())
        path.write_text(f"ingotEnvironment {{ {settings}\n overrides {{\n{fields}\n}} }}")
        path.chmod(0o600)

    def fresh(self, values=None):
        self.configure("mode = 'NEW'", INPUT if values is None else values)
        self.cmd("setup", "--env", "dev")
        return self.dev / "nacos/DEV_GROUP"

    def provision(self, base, material):
        """Place prepared instance material in an empty private directory, as an environment owner would."""
        data = {key: value for key, value in material.items() if key not in ("config_dir", "digest")}
        data["provision"] = True
        base.mkdir(parents=True, mode=0o700, exist_ok=True)
        saved = base / "secrets.json"
        saved.write_text(json.dumps(data))
        saved.chmod(0o600)
        return saved

    def wizard(self, answers, env=None, target="dev"):
        result = subprocess.run([self.tool / "setup.sh", "secrets", "--env", target, "--interactive"],
                                input=answers, env=env or self.env, text=True, capture_output=True, timeout=45)
        log = result.stdout + result.stderr
        self.assertNotIn("only-in-fixture", log)
        self.assertNotIn(SPECIAL, log)
        return log

    def test_field_keys_setup_check_init_and_inventory(self):
        snapshot = self.fresh()
        instance = json.loads((self.dev / "secrets.json").read_bytes())["incarnation"]
        def state():
            return {p: p.read_bytes() for p in (self.dev / "field-keys").glob("*.json")}
        first = state()
        self.assertEqual({"iam.json", "member.json"}, {path.name for path in first})
        self.assertEqual(0o700, (self.dev / "field-keys").stat().st_mode & 0o777)
        self.cmd("setup", "--env", "dev")
        self.assertTrue(first == state())
        output = self.cmd("inventory", "--env", "dev")
        health = self.cmd("secrets", "--env", "dev", "--report")
        public = output + health + "".join(p.read_text() for base in (snapshot, self.dev / "runtime", self.idea)
                                           for p in base.glob("*"))
        report = json.loads(output)["fieldCrypto"]
        seen = set()
        for service in SERVICES:
            row = read_env(self.dev / f"runtime/{service}.env")
            paths = {key: value for key, value in row.items() if key.endswith("_FIELD_KEYS")}
            if service not in ("iam", "member"):
                self.assertFalse(paths)
                self.assertNotIn("INGOT_FIELD_SCOPE", row)
                continue
            file = self.dev / f"field-keys/{service}.json"
            self.assertEqual(0o600, file.stat().st_mode & 0o777)
            self.assertEqual({f"INGOT_{service.upper()}_FIELD_KEYS": str(file)}, paths)
            self.assertIn(str(file), (self.idea / f"Ingot_DEV_{service}.xml").read_text())
            ring = json.loads(first[file])
            self.assertEqual(service, ring["domain"])
            self.assertEqual("dev:" + instance, ring["scope"])
            self.assertEqual(ring["scope"], row["INGOT_FIELD_SCOPE"])
            self.assertEqual(dict(scope=ring["scope"], active="d1", versions={"d1": "SM4GCM"},
                                  indexId="i1", indexSuite="HMAC-SHA256"), report[service])
            self.assertIn("数据库字段 " + service, health)
            for key, length in [(ring["indexKey"], 32), (ring["keys"]["d1"]["key"], 16)]:
                self.assertEqual(length, len(base64.b64decode(key, validate=True)))
                self.assertFalse(key in public or hashlib.sha256(key.encode()).hexdigest() in public)
                seen.add(key)
        self.assertEqual(4, len(seen))
        iam = self.dev / "field-keys/iam.json"
        iam.chmod(0o644)
        self.assertIn("权限", self.cmd("check", "--env", "dev", ok=False))
        iam.chmod(0o600)
        iam.write_bytes(first[iam] + b" ")
        self.assertIn("手改", self.cmd("setup", "--env", "dev", ok=False))
        iam.unlink()
        for action in ("check", "setup", "init", "inventory"):
            error = self.cmd(action, "--env", "dev", ok=False)
            self.assertIn("盘点未通过" if action == "inventory" else "字段密钥缺失", error)
            self.assertFalse(iam.exists())

    def test_field_keys_legacy_adoption_and_rotation(self):
        from field_keys import prepare
        self.fresh()
        original = self.root.parent / "private"
        prepare(original, "dev:local", "AES256GCM")
        manifest = self.dev / ".manifest.json"
        old = json.loads(manifest.read_bytes())
        old.pop("fieldBinding")
        for service in ("iam", "member"):
            del old["files"][f"field-keys/{service}.json"]
        manifest.write_text(json.dumps(old))
        shutil.rmtree(self.dev / "field-keys")
        self.assertIn("sourceDir", self.cmd(ok=False))
        self.assertFalse((self.dev / "field-keys").exists())

        def settings(extra):
            self.configure("mode = 'NEW'; fieldCrypto { scope = 'dev:local'; " + extra + " }", INPUT)
        settings("sourceDir = " + groovy_literal(original))
        iam = original / "iam.json"
        member = original / "member.json"
        plain = iam.read_bytes()
        for update in (dict(domain="member"), dict(scope="prod:local"), dict(active="notfound"),
                       dict(indexKey=json.loads(member.read_bytes())["indexKey"]), dict(indexKey="bad")):
            iam.write_text(json.dumps({**json.loads(plain), **update}))
            self.cmd(ok=False)
            self.assertFalse((self.dev / "field-keys").exists())
        iam.write_bytes(plain)
        self.cmd()
        managed = self.dev / "field-keys/iam.json"
        self.assertTrue(managed.read_bytes() == plain)
        settings("suite = 'SM4GCM'")
        self.assertIn("套件不符", self.cmd(ok=False))
        stage = "stageVersion = 'd2'; suite = 'SM4GCM'"
        settings(stage + "; activeVersion = 'd2'")
        self.assertIn("先预装", self.cmd(ok=False))
        settings(stage)
        self.cmd("check", "--env", "dev", ok=False)
        self.cmd()
        first = managed.read_bytes()
        self.cmd()
        self.assertTrue(first == managed.read_bytes())
        staged = json.loads(first)
        self.assertEqual("d1", staged["active"])
        self.assertEqual("SM4GCM", staged["keys"]["d2"]["suite"])
        self.assertTrue(staged["keys"]["d1"] == json.loads(plain)["keys"]["d1"])
        settings("activeVersion = 'd2'")
        self.assertIn("签名策略", self.cmd(env=dict(self.env, INGOT_TRUST_SCOPE="dev:local"), ok=False))
        self.cmd()
        for original_file in (iam, member):
            previous = json.loads(original_file.read_bytes())
            next_ring = json.loads((managed.parent / original_file.name).read_bytes())
            self.assertTrue(previous["indexKey"] == next_ring["indexKey"])
            self.assertTrue(previous["keys"]["d1"] == next_ring["keys"]["d1"])
            self.assertEqual("d2", next_ring["active"])
        self.assertTrue(plain == iam.read_bytes())

    def test_field_keys_import_preserves_history_and_index(self):
        self.configure("mode = 'NEW'; fieldCrypto { suite = 'AES256GCM' }", INPUT)
        self.cmd()
        self.idea.rename(self.root / "first-idea")
        team = self.dev.rename(self.root.parent / "team")
        source = team / "field-keys/member.json"
        original = source.read_bytes()
        ring = json.loads(original)
        self.assertEqual(32, len(base64.b64decode(ring["keys"]["d1"]["key"])))
        self.configure(f"mode = 'IMPORT'; importDir = {groovy_literal(team)}")
        source.unlink()
        self.assertIn("field-keys", self.cmd(ok=False))
        self.assertFalse((self.dev / "secrets.json").exists())
        source.write_bytes(original)
        source.chmod(0o600)
        self.cmd()
        target = self.dev / "field-keys/member.json"
        for update in (dict(indexKey=base64.b64encode(os.urandom(32)).decode()),
                       dict(indexId="i2"), dict(keys={"d2": ring["keys"]["d1"]}, active="d2")):
            source.write_text(json.dumps({**ring, **update}))
            self.assertIn("禁止替换", self.cmd(ok=False))
            self.assertTrue(original == target.read_bytes())
        source.write_bytes(original)
        row = {**self.env, **read_env(self.dev / "runtime/common.env"), **read_env(self.dev / "runtime/member.env")}
        check = ["check", "--env", "dev", "--process-env", "--service", "member",
                 "--config-dir", self.dev / "nacos/DEV_GROUP"]
        self.cmd(*check, env=row)
        self.cmd(*check, env=dict(row, INGOT_FIELD_SCOPE="dev:other"), ok=False)
        self.cmd(*check, env=dict(row, INGOT_IAM_FIELD_KEYS=str(target)), ok=False)

    def test_secrets_report_and_renewal(self):
        self.fresh()
        settings = self.dev / ".secrets-automation.json"
        saved = self.dev / "secrets.json"
        material = json.loads(saved.read_bytes())
        before = {path: path.stat().st_mtime_ns for path in self.dev.rglob("*")}
        for flags in [[], ["--report"]]:
            report = self.cmd("secrets", "--env", "dev", *flags)
            self.assertIn("密钥健康", report)
            self.assertNotIn("选择操作", report)
            self.assertNotIn(material["h2_wire"], report)
        self.cmd("secrets", "--env", "dev", "--report", "--interactive", ok=False)
        self.wizard("4\ncancel\n8\ny\nn\n")
        self.assertEqual(before, {path: path.stat().st_mtime_ns for path in self.dev.rglob("*")})
        self.assertFalse(settings.exists())
        self.assertIn("已保存", self.wizard("8\ny\nn\nsave dev\n0\n"))
        self.assertTrue(json.loads(settings.read_bytes())["autoRenew"])
        self.assertIn("已续签", self.wizard("4\nrenew dev\n0\n"))
        self.cmd("setup", "--env", "dev")
        after = json.loads(saved.read_bytes())
        for name in ("incarnation", "keys", "h2_roots", "h2_public", "h2_root_public"):
            self.assertTrue(material[name] == after[name])
        self.assertEqual(2, json.loads(self.cmd("inventory", "--env", "dev"))["h2"]["generation"])

    @unittest.skipUnless(importlib.util.find_spec("cryptography"), "requires cryptography")
    def test_secrets_expired(self):
        from cryptography.hazmat.primitives.serialization import load_der_private_key
        from preflight import _sign_jws
        snapshot = self.fresh() / "in-security-crypto.yml"
        self.assertIn("已保存", self.wizard("8\ny\nn\nsave dev\n0\n"))
        saved, manifest = self.dev / "secrets.json", self.dev / ".manifest.json"
        material, state = json.loads(saved.read_bytes()), json.loads(manifest.read_bytes())
        old = material["h2_wire"].splitlines()
        doc = json.loads(base64.urlsafe_b64decode(old[0].split(".")[1] + "=="))
        doc.update(issuedAt=1700000000, notBefore=1700000000, expiresAt=1700003600)
        signed = [_sign_jws(load_der_private_key(base64.b64decode(root), None), json.dumps(doc).encode())
                  for root in material["h2_roots"]]
        original = snapshot.read_text()
        for bad in (True, False):
            lines = [signed[0], signed[0] if bad else signed[1]]
            text = original
            for prior, current in zip(old, lines):
                text = text.replace(prior, current, 1)
            snapshot.write_text(text)
            material["h2_wire"] = "\n".join(lines)
            saved.write_text(json.dumps(material))
            state["files"]["nacos/DEV_GROUP/" + snapshot.name] = hashlib.sha256(snapshot.read_bytes()).hexdigest()
            manifest.write_text(json.dumps(state))
            self.cmd("check", "--env", "dev", ok=False)
            self.cmd("setup", "--env", "dev", env=dict(self.env, INGOT_TRUST_SCOPE="shared"), ok=False)
            if bad:
                self.cmd("setup", "--env", "dev", ok=False)
        self.assertIn("已续签", self.cmd("setup", "--env", "dev"))
        self.assertEqual(2, json.loads(self.cmd("inventory", "--env", "dev"))["h2"]["generation"])

    @unittest.skipUnless(shutil.which("ingot-age") and importlib.util.find_spec("pyrage"), "requires age tools")
    def test_field_backup_rejects_partial_and_warns_on_legacy(self):
        import io
        import pyrage
        from pyrage.x25519 import Identity

        self.fresh()
        root = self.root.parent
        secret = Identity.generate()
        identity = root / "identity"
        identity.write_text(str(secret))
        identity.chmod(0o600)
        archive = root / "example.tar.age"
        destination = root / "recovery"
        base = {str(p.relative_to(self.dev)): p.read_bytes() for p in self.dev.rglob("*")
                if p.is_file() and p.name != ".previous.json"}
        base["env.gradle"] = self.config.read_bytes()

        def restore(files):
            buf = io.BytesIO()
            with tarfile.open(fileobj=buf, mode="w") as tar:
                for name, content in files.items():
                    item = tarfile.TarInfo(name)
                    item.mode = 0o600
                    item.size = len(content)
                    tar.addfile(item, io.BytesIO(content))
            cipher = pyrage.encrypt(buf.getvalue(), [secret.to_public()])
            archive.write_bytes(cipher)
            digest = hashlib.sha256(cipher).hexdigest()
            return self.wizard(f"3\n{archive}\n{digest}\n{identity}\n{destination}\nrestore dev\n0\n")

        del base["field-keys/member.json"]
        self.assertIn("未完成", restore(base))
        self.assertFalse(destination.exists())
        del base["field-keys/iam.json"]
        self.assertIn("未完成", restore(base))
        self.assertFalse(destination.exists())
        manifest = json.loads(base[".manifest.json"])
        del manifest["fieldBinding"]
        for service in ("iam", "member"):
            del manifest["files"][f"field-keys/{service}.json"]
        base[".manifest.json"] = json.dumps(manifest).encode()
        self.assertIn("旧版备份", restore(base))
        self.assertTrue((destination / "secrets.json").is_file())
        self.assertFalse((destination / "field-keys").exists())

    @unittest.skipUnless(shutil.which("ingot-age") and importlib.util.find_spec("pyrage"), "requires age tools")
    def test_secrets_backup(self):
        from pyrage.x25519 import Identity
        self.fresh()
        root = self.root.parent
        directory, key, public = root / "backups", root / "identity", root / "recipient"
        identity = Identity.generate()
        public.write_text(str(identity.to_public()))
        key.write_text(str(identity))
        key.chmod(0o600)
        self.assertIn("已保存", self.wizard(f"8\nn\ny\n{directory}\n{public}\ny\nsave dev\n0\n"))
        self.assertIn("已加密", self.cmd("setup", "--env", "dev"))
        self.cmd("setup", "--env", "dev")
        archive, = directory.glob("*.age")
        digest = hashlib.sha256(archive.read_bytes()).hexdigest()
        self.assertTrue(archive.read_bytes().startswith(b"age-encryption.org/v1"))
        restored = root / "restored"
        def restore(checksum=digest, target="dev"):
            return self.wizard(f"3\n{archive}\n{checksum}\n{key}\n{restored}\nrestore {target}\n0\n", target=target)
        self.assertIn("未完成", restore("0"*64))
        restored.symlink_to(self.dev, target_is_directory=True)
        self.assertIn("未完成", restore())
        restored.unlink()
        self.assertIn("未完成", restore(target="test"))
        key.write_text(str(Identity.generate()))
        self.assertIn("未完成", restore())
        self.assertFalse(restored.exists())
        key.write_text(str(identity))
        self.assertIn("已隔离还原", restore())
        self.assertTrue((restored / "secrets.json").read_bytes() == (self.dev / "secrets.json").read_bytes())
        for domain in ("iam", "member"):
            file = f"field-keys/{domain}.json"
            self.assertTrue((restored / file).read_bytes() == (self.dev / file).read_bytes())
            self.assertEqual(0o600, (restored / file).stat().st_mode & 0o777)
        self.assertIn("未完成", restore())
        public.write_text(str(Identity.generate().to_public()))
        self.assertIn("自动备份失败", self.cmd("setup", "--env", "dev", ok=False))
        self.assertEqual([archive], list(directory.iterdir()))
        public.write_text(str(identity.to_public()))
        self.assertIn("已保存", self.wizard(f"8\nn\ny\n{directory}\n{public}\nn\nsave dev\n0\n"))
        self.configure("mode = 'NEW'; fieldCrypto { suite = 'AES256GCM'; stageVersion = 'd2' }", INPUT)
        self.assertIn("请重新备份", self.cmd())
        self.assertIn("已加密", self.wizard("2\nbackup dev\n0\n"))
        self.assertEqual(2, len(list(directory.glob("*.age"))))
        self.assertIn("当前材料与密文摘要已核对", self.cmd("secrets", "--env", "dev", "--report"))

    @unittest.skipUnless(shutil.which("ingot-age") and importlib.util.find_spec("pyrage"), "requires age tools")
    def test_secrets_shared_backup(self):
        from pyrage.x25519 import Identity
        root = self.root.parent
        external = root / "external"
        base = external / "test"
        base.mkdir(mode=0o700, parents=True)
        self.configure("mode = 'NEW'", dict(INPUT, NACOS_SERVER_ADDR="fixture:8848"), path=base / "env.gradle")
        env = dict(self.env, INGOT_ENV_ROOT=str(external))
        self.cmd("setup", "--env", "test", env=env)
        directory, public = root / "backups", root / "recipient"
        public.write_text(str(Identity.generate().to_public()))
        log = self.wizard(f"8\ny\n{directory}\n{public}\ny\nsave test\n0\n", env, "test")
        self.assertIn("已保存", log)
        self.assertNotIn("授权 Setup 使用原根自动续签", log)
        self.assertIn("已加密", self.cmd("setup", "--env", "test", env=env))
        self.assertEqual(1, len(list(directory.glob("*.age"))))
        self.assertFalse(json.loads((base / ".secrets-automation.json").read_bytes())["autoRenew"])

    @unittest.skipUnless(importlib.util.find_spec("cryptography"), "requires cryptography")
    def test_secrets_managed_wizard(self):
        from test_lifecycle import site_fixture, IMAGE
        for name in ("lifecycle", "lifecycle_delivery", "secrets_ops"):
            shutil.copy2(ROOT / "services-env" / (name + ".py"), self.tool)
        import lifecycle
        self.fresh()
        root = self.root.parent
        site, keys, home, pin = site_fixture(root)
        site["instance"] = json.loads((self.dev / "secrets.json").read_bytes())["incarnation"]
        site["scope"] = "dev:" + site["instance"]
        lifecycle.atomic(home / "site.json", site)
        lifecycle.execute(home, pin, "dev", "bootstrap", {})
        env = dict(self.env, INGOT_SECRETS_HOME=str(home), INGOT_SECRETS_CHECKPOINT=str(pin))
        exchange, gateway = root / "exchange", root / "gateway"
        exchange.mkdir()
        gateway.mkdir()
        log = self.wizard(f"8\n2\n{exchange}\n{gateway}\n{IMAGE}\nconfigure dev\n7\n0\n", env)
        self.assertIn("已保存", log)
        self.assertIn(site["scope"], log)
        self.assertNotIn("Traceback", log)
        self.assertNotIn("授权 Setup 使用原根自动续签", log)
        self.assertTrue((home / "automation.json").is_file())

    def test_shell_and_literal(self):
        self.assertTrue(os.access(self.tool / "setup.sh", os.X_OK))
        self.assertIn("README.md", self.cmd("--help"))
        for action in ("import", "prepare"):
            self.assertIn("env.gradle", self.cmd(action, "--env", "dev", ok=False))
        # init 是正式命令，尚未 Setup 时只提示先准备环境，不创建任何文件。
        self.assertIn("请先运行 Setup", self.cmd("init", "--env", "dev", ok=False))
        self.assertFalse(self.dev.exists())
        self.assertEqual(INPUT, parse_env(encode_env(INPUT), "test"))
        with self.assertRaises(Problem):
            parse_env("A=x\nA=y", "test")
        with self.assertRaises(Problem):
            encode_env({"A": "tail\\"})
        self.assertEqual("$(echo literal)", parse_env("A=$(echo literal)", "test")["A"])
        self.assertIn("待填写", self.cmd(cwd=self.tool, ok=False))
        self.assertFalse((self.dev / "inputs.env").exists())
        self.configure("mode = 'NEW'", dict(INPUT, GATEWAY__MYSQL_PASSWORD="only-in-fixture"))
        self.assertIn("GATEWAY__MYSQL_PASSWORD", self.cmd(ok=False))
        self.assertFalse((self.dev / "secrets.json").exists())

    def test_missing_dependency_and_fixed_policy(self):
        tools = self.root / "minimal"
        tools.mkdir()
        for name in ("bash", "dirname", "uname", "python3"):
            (tools / name).symlink_to(shutil.which(name))
        env = dict(self.env, PATH=str(tools))
        self.assertIn("README.md", self.cmd("--help", env=env))
        self.assertIn("JDK 21", self.cmd("setup", "--env", "dev", env=env, ok=False))
        self.assertFalse(self.dev.exists())
        policy = self.root / "nacos/DEV_GROUP/in-security-policy.yml"
        policy.write_text(policy.read_text().replace("generation: RANDOM", "generation: FIXED"))
        self.configure("mode = 'NEW'", INPUT)
        self.assertIn("INITIAL_PASSWORD_FIXED_VALUE", self.cmd(ok=False))
        self.assertFalse((self.dev / "secrets.json").exists())

    def dual_template(self):
        source = self.root / "nacos/DEV_GROUP"
        crypto = source / "in-security-crypto.yml"
        text = crypto.read_text().replace("active-kid: k-h2-dev", "active-kid: k-h2-dev-sm2")
        crypto.write_text(text.rstrip() + """
          k-h2-dev-sm2:
            suite: SM2_SM4GCM
            public-key: REPLACE_WITH_PUBLIC_KEY
            private-key: ${CRYPTO_HYBRID_PRIVATE_KEY_H2_SM2}
""")
        return source

    def test_java_dual_suite_and_preflight(self):
        import preflight as pf
        self.dual_template()
        snapshot = self.fresh()
        c = Contract("dev", snapshot)
        name = c.pairs["k-h2-dev-sm2"]
        saved = self.dev / "secrets.json"
        before = saved.read_bytes()
        material = json.loads(before)
        self.assertEqual(32, len(base64.b64decode(material["keys"][name])))
        self.assertEqual(65, len(base64.b64decode(c.hybrid["key-pairs"]["k-h2-dev-sm2"]["public-key"])))
        self.assertEqual([], pf.manifest_issues("bff", c.hybrid))
        for service in SERVICES:
            row = read_env(self.dev / f"runtime/{service}.env")
            self.assertEqual(service in ("bff", "iam", "member"), name in row)
            self.assertNotIn("h2_roots", row)
        if subprocess.run(["openssl", "ecparam", "-name", "SM2", "-noout"], capture_output=True).returncode == 0:
            compose = self.root / "fixture.env"
            compose.write_text("IAM_DATABASE=fixture_iam\n")
            self.assertEqual([], pf.check(snapshot, self.dev / "runtime", compose, list(SERVICES)))
            self.assertEqual(c.text, c.render(material))
            material["keys"][name] = base64.b64encode((1).to_bytes(32, "big")).decode()
            with self.assertRaisesRegex(Problem, "公钥"):
                c.render(material)
        self.cmd("setup", "--env", "dev")
        self.assertTrue(saved.read_bytes() == before)
        self.cmd("check", "--env", "dev")
        env = {**self.env, **read_env(self.dev / "runtime/common.env"), **read_env(self.dev / "runtime/bff.env")}
        args = ["check", "--env", "dev", "--service", "bff", "--process-env", "--config-dir", snapshot]
        self.cmd(*args, env=env)
        for scalar in (0, 1, 2**256 - 1):
            private = base64.b64encode(scalar.to_bytes(32, "big")).decode()
            failure = self.cmd(*args, env=dict(env, **{name: private}), ok=False)
            self.assertNotIn(private, failure)
        crypto = snapshot / "in-security-crypto.yml"
        source = crypto.read_text()
        for change in (source.replace("active-kid: k-h2-dev-sm2", "active-kid: k-h2-dev"),
                       source.replace("key-set: \"ey", "key-set: \"xy")):
            self.assertNotEqual(source, change)
            crypto.write_text(change)
            self.assertIn("清单", self.cmd(*args, env=env, ok=False))

    def test_python_dual_suite_and_wrong_suite(self):
        import preflight as pf
        source = self.dual_template()
        c = Contract("dev", source)
        material = c.generate()
        if subprocess.run(["openssl", "ecparam", "-name", "SM2", "-noout"], capture_output=True).returncode == 0:
            from unittest.mock import patch
            with patch("contract.ROOT", self.root):
                rendered = c.render(material)
                self.assertEqual(rendered, c.render(material))
            hybrid = yaml.safe_load(rendered["in-security-crypto.yml"])["ingot"]["security"]["crypto"]["hybrid"]
            self.assertEqual([], pf.manifest_issues("bff", hybrid))
            self.assertEqual("k-h2-dev-sm2", hybrid["active-kid"])
            hybrid["key-pairs"]["k-h2-dev-sm2"]["suite"] = "RSA_AES256GCM"
            self.assertTrue(pf.manifest_issues("bff", hybrid))
        crypto = source / "in-security-crypto.yml"
        crypto.write_text(crypto.read_text().replace("SM2_SM4GCM", "unknown"))
        with self.assertRaisesRegex(Problem, "suite"):
            Contract("dev", source)
        self.configure("mode = 'NEW'", INPUT)
        self.assertIn("suite", self.cmd("setup", "--env", "dev", ok=False))
        self.assertFalse((self.dev / "secrets.json").exists())

    def test_inventory_is_redacted_readonly_and_complete(self):
        self.dual_template()
        auth = self.root / "nacos/DEV_GROUP/in-service-auth.yml"
        auth.write_text(auth.read_text().replace("encryption-keys:", "encryption-keys:\n        old: ${AUTH_LEDGER_ENCRYPTION_KEY_OLD}"))
        self.configure("mode = 'NEW'; initialize { adminPassword = 'private-admin'; platformPassword = 'private-platform' }",
                       dict(INPUT, IAM__DRUID_STAT_VIEW_ENABLED="true", DRUID_USERNAME="console",
                            DRUID_PASSWORD="private-console"))
        self.cmd("setup", "--env", "dev")
        saved = json.loads((self.dev / "secrets.json").read_text())
        before = {p: p.stat().st_mtime_ns for p in self.dev.rglob("*")}
        output = self.cmd("inventory", "--env", "dev")
        self.assertEqual(before, {p: p.stat().st_mtime_ns for p in self.dev.rglob("*")})
        report = json.loads(output)
        self.assertEqual(saved["incarnation"], report["incarnation"])
        self.assertEqual({"platformPassword": True, "nacosAdmin": True}, report["initializationInputs"])
        self.assertEqual(saved["ledger_versions"], report["ledger"]["encryption-keys"])
        self.assertEqual("local-verified", report["h2"]["signingRoots"])
        self.assertEqual("k-h2-dev-sm2", report["h2"]["active-kid"])
        self.assertEqual(1, report["h2"]["generation"])
        self.assertEqual([hashlib.sha256(base64.b64decode(key)).hexdigest() for key in saved["h2_root_public"]],
                         report["h2"]["rootSpkiSha256"])
        self.assertEqual(8, len(report["hmacFromTo"]))
        declared = set().union(*Contract("dev", self.dev / "nacos/DEV_GROUP").allowed.values())
        # INGOT_PASSWORD_STORAGE names a rollout mode, never a credential holder.
        self.assertIn("INGOT_PASSWORD_STORAGE", declared)
        protected = {key for key in declared - {"INGOT_PASSWORD_STORAGE"}
                     if re.search("PASSWORD|USERNAME|SECRET|_KEY($|_)", key)}
        self.assertEqual(protected, set(report["holders"]))
        for service in set(SERVICES) - {"auth"}:
            self.assertEqual([service, "auth"], report["hmacFromTo"][service.upper() + "_AUTHORITY_HMAC_KEY"])
        self.assertEqual(["iam", "auth"], report["hmacFromTo"]["IAM_MUTATION_HMAC_KEY"])
        self.assertEqual(["auth", "iam"], report["hmacFromTo"]["AUTH_MUTATION_HMAC_KEY"])
        self.assertEqual(["iam"], report["holders"]["DRUID_PASSWORD"])
        self.assertEqual([], report["holders"]["INITIAL_PASSWORD_FIXED_VALUE"])
        self.assertEqual(["auth"], report["holders"]["AUTH_LEDGER_INDEX_KEY"])
        for name in saved["hybrid_versions"].values():
            self.assertEqual(["bff", "iam", "member"], report["holders"][name])
        for service in SERVICES:
            values = {**read_env(self.dev / "runtime/common.env"), **read_env(self.dev / f"runtime/{service}.env")}
            for name in report["holders"]:
                self.assertEqual(name in values, service in report["holders"][name], name)
        for value in [*saved["keys"].values(), *saved["h2_roots"], saved["h2_wire"], str(self.root),
                      "private-admin", "private-platform", "private-console", "only-in-fixture"]:
            self.assertFalse(value in output or hashlib.sha256(value.encode()).hexdigest() in output)

    def test_inventory_rejects_invalid_or_incomplete_state_without_partial_output(self):
        args = ["inventory", "--env", "dev"]
        self.cmd(*args, ok=False)
        self.assertFalse(self.dev.exists())
        self.fresh()
        path = self.dev / "secrets.json"
        original = path.read_bytes()
        data = json.loads(original)
        data["h2_roots"].reverse()
        path.write_text(json.dumps(data))
        failure = self.cmd(*args, ok=False)
        self.assertIn("未生成清单", failure)
        self.assertNotIn(data["incarnation"], failure)
        self.assertNotIn(str(self.root), failure)
        path.write_bytes(original)
        path.chmod(0o644)
        self.assertEqual(failure, self.cmd(*args, ok=False))
        path.chmod(0o600)
        journal = self.dev / ".pending.json"
        journal.write_text("private-content")
        journal.chmod(0o600)
        self.assertEqual(failure, self.cmd(*args, ok=False))
        self.assertTrue(journal.is_file())
        journal.unlink()
        (self.dev / "runtime/bff.env").unlink()
        self.assertEqual(failure, self.cmd(*args, ok=False))
        self.assertFalse((self.dev / "runtime/bff.env").exists())

    def assert_ledger_binding(self, snapshot, expected):
        def security(service):
            config = yaml.safe_load((snapshot / f"in-service-{service}.yml").read_text())
            return config["ingot"]["security"]
        auth, iam = security("auth"), security("iam")
        self.assertTrue(expected == auth["ledger"]["incarnation"])
        self.assertTrue(expected == iam["retention"]["auth-incarnation"])
        self.assertEqual(auth["ledger"]["projection-writes-enabled"], "${INGOT_LEDGER_PROJECTION_WRITES_ENABLED:false}")
        for config in auth, iam:
            retention = config["retention"]
            self.assertIs(retention["proof-writes-enabled"], True)
            self.assertIs(retention["confirmation-enabled"], True)
            self.assertEqual(retention["mode"], "legacy")
            self.assertEqual(retention["enabled"], [])
        self.assertIs(auth["retention"]["backfill-enabled"], False)
        self.assertEqual(1, auth["retention"]["outbox-batches"])
        self.assertNotIn("outbox-batches", iam["retention"])

    def test_password_storage_modes_are_checked_before_initialization(self):
        for values in ({"IAM__INGOT_PASSWORD_STORAGE": "SHADOW"}, {"INGOT_PASSWORD_STORAGE": "MIRROR"},
                       {"INGOT_PASSWORD_STORAGE": "unknown"}):
            with self.subTest(keys=list(values)):
                self.configure("mode = 'NEW'", {**INPUT, **values})
                self.assertIn("password-storage", self.cmd("setup", "--env", "dev", ok=False))
                self.assertFalse((self.dev / "secrets.json").exists())
        self.configure("mode = 'NEW'", {**INPUT, "INGOT_LEDGER_PROJECTION_WRITES_ENABLED": "true"})
        self.assertIn("projection-writes-enabled", self.cmd("setup", "--env", "dev", ok=False))
        self.assertFalse((self.dev / "secrets.json").exists())
        self.fresh({**INPUT, "INGOT_PASSWORD_STORAGE": "TARGET"})

    def test_retention_uses_initialized_ledger_and_rejects_other_instances(self):
        source = self.root / "nacos/DEV_GROUP/in-service-iam.yml"
        original = source.read_text()
        snapshot = self.fresh()
        instance = json.loads((self.dev / "secrets.json").read_bytes())["incarnation"]
        self.assert_ledger_binding(snapshot, instance)
        self.assertTrue(source.read_text() == original)
        iam = snapshot / source.name
        before = iam.read_bytes()
        self.cmd("setup", "--env", "dev")
        self.assertTrue(before == iam.read_bytes())
        args = ["check", "--env", "dev", "--service", "iam", "--process-env", "--config-dir", snapshot]
        env = {**self.env, **read_env(self.dev / "runtime/common.env"), **read_env(self.dev / "runtime/iam.env")}
        self.cmd(*args, env=env)
        iam.write_bytes(before.replace(instance.encode(), b"other-test-instance-0001"))
        failure = self.cmd(*args, env=env, ok=False)
        self.assertIn("auth-incarnation", failure)
        self.assertNotIn(instance, failure)
        self.assertNotIn("other-test-instance-0001", failure)

    def test_retention_rollout_keeps_old_placeholders_only_when_disabled(self):
        folder = self.root / "nacos/DEV_GROUP"
        auth, iam = (folder / f"in-service-{name}.yml" for name in ("auth", "iam"))
        self.configure("mode = 'NEW'", INPUT)
        iam.write_text(iam.read_text().replace("confirmation-enabled: true", "confirmation-enabled: false"))
        self.assertIn("IAM 接收", self.cmd("setup", "--env", "dev", ok=False))
        auth.write_text(auth.read_text().replace("confirmation-enabled: true", "confirmation-enabled: false"))
        self.cmd("setup", "--env", "dev")
        snapshot = self.dev / "nacos/DEV_GROUP"
        path = snapshot / iam.name
        instance = json.loads((self.dev / "secrets.json").read_bytes())["incarnation"]
        path.write_text(path.read_text().replace(instance, "REPLACE_WITH_INITIALIZED_LEDGER_INCARNATION"))
        args = ["check", "--env", "dev", "--service", "iam", "--process-env", "--config-dir", snapshot]
        env = {**self.env, **read_env(self.dev / "runtime/common.env"), **read_env(self.dev / "runtime/iam.env")}
        self.cmd(*args, env=env)
        path.write_text(path.read_text().replace("confirmation-enabled: false", "confirmation-enabled: true"))
        self.assertIn("auth-incarnation", self.cmd(*args, env=env, ok=False))

    def test_auth_outbox_batch_limit_and_legacy_snapshot(self):
        source = self.root / "nacos/DEV_GROUP/in-service-auth.yml"
        original = source.read_text()
        self.configure("mode = 'NEW'", INPUT)
        for value in ("0", "11", "true", "1.5"):
            source.write_text(original.replace("outbox-batches: 1", f"outbox-batches: {value}"))
            self.assertIn("outbox-batches", self.cmd("setup", "--env", "dev", ok=False))
            self.assertFalse((self.dev / "secrets.json").exists())
        source.write_text(original.replace("      outbox-batches: 1", ""))
        self.cmd("setup", "--env", "dev")
        self.assertNotIn("outbox-batches:", (self.dev / "nacos/DEV_GROUP/in-service-auth.yml").read_text())

    def test_invalid_proof_flag_fails_even_before_confirmation(self):
        self.configure("mode = 'NEW'", INPUT)
        for service in ("auth", "iam"):
            source = self.root / f"nacos/DEV_GROUP/in-service-{service}.yml"
            source.write_text(source.read_text().replace("confirmation-enabled: true", "confirmation-enabled: false"))
        for service in ("auth", "iam"):
            source = self.root / f"nacos/DEV_GROUP/in-service-{service}.yml"
            original = source.read_text()
            source.write_text(original.replace("proof-writes-enabled: true", "proof-writes-enabled: mistyped"))
            self.assertIn("proof-writes-enabled", self.cmd("setup", "--env", "dev", ok=False))
            source.write_text(original)

    def test_setup_refuses_to_rebind_an_explicit_iam_instance(self):
        source = self.root / "nacos/DEV_GROUP/in-service-iam.yml"
        source.write_text(source.read_text().replace("REPLACE_WITH_INITIALIZED_LEDGER_INCARNATION", "other-test-instance-0001"))
        self.configure("mode = 'NEW'", INPUT)
        failure = self.cmd("setup", "--env", "dev", ok=False)
        self.assertIn("auth-incarnation", failure)
        self.assertNotIn("other-test-instance-0001", failure)
        self.assertFalse((self.dev / "nacos/DEV_GROUP/in-service-iam.yml").exists())

    def test_dev_distribution_idea_and_readonly(self):
        self.idea.mkdir(parents=True, mode=0o700)
        custom = self.idea / "custom.xml"
        custom.write_text('<configuration name="My debug"/>')
        snapshot = self.fresh()
        self.assertEqual(14, len(list(snapshot.glob("*.yml"))))
        for path in snapshot.glob("*.yml"):
            self.assertEqual([l.split("#", 1)[1] for l in path.read_text().splitlines() if "#" in l],
                             [l.split("#", 1)[1] for l in (ROOT / "nacos/DEV_GROUP" / path.name).read_text().splitlines() if "#" in l])
        common = read_env(self.dev / "runtime/common.env")
        self.assertNotIn("MYSQL_PASSWORD", common)
        self.assertEqual(SPECIAL, common["NACOS_PASSWORD"])
        for s in SERVICES:
            row = {**common, **read_env(self.dev / f"runtime/{s}.env")}
            xml = ET.parse(self.idea / f"Ingot_DEV_{s}.xml")
            self.assertEqual(row, {n.get("name"): n.get("value") for n in xml.iter("env")})
            self.assertEqual("ingot." + ".".join(module(s).parts) + ".main", xml.find(".//module").get("name"))
            opts = {n.get("name"): n.get("value") for n in xml.iter("option")}
            self.assertEqual("false", opts["PASS_PARENT_ENVS"])
            self.assertEqual("dev", opts["ACTIVE_PROFILES"])
            main = opts["SPRING_BOOT_MAIN_CLASS"].replace(".", "/") + ".java"
            self.assertTrue((ROOT / module(s) / "src/main/java" / main).exists())
            self.assertEqual(s in ("auth", "iam", "member", "security", "file"), "MYSQL_PASSWORD" in row)
            self.assertEqual(s == "file", "MINIO_SECRET_KEY" in row)
            self.assertEqual(s == "auth", "AUTH_LEDGER_INDEX_KEY" in row)
            self.assertEqual(s in ("bff", "iam", "member"),
                    any(name.startswith("CRYPTO_HYBRID_PRIVATE_KEY_") for name in row))
        files = [p for tree in (self.dev, self.idea) for p in tree.rglob("*") if p.is_file() and p != custom]
        before = {p: p.stat().st_mtime_ns for p in files}
        self.assertTrue(all(p.stat().st_mode & 0o077 == 0 for p in files))
        self.cmd("check", "--env", "dev")
        self.cmd("setup", "--env", "dev")
        self.assertEqual(before, {p: p.stat().st_mtime_ns for p in files})
        self.assertEqual('<configuration name="My debug"/>', custom.read_text())
        path = self.idea / "Ingot_DEV_auth.xml"
        path.write_text("hand-edited")
        self.assertIn("手改", self.cmd("setup", "--env", "dev", ok=False))
        self.assertEqual("hand-edited", path.read_text())

    def test_import_conflict_missing_and_stale(self):
        snapshot = self.fresh()
        # A second checkout would have its own IDEA directory.
        self.idea.rename(self.root / "first-idea")
        exported = self.dev.rename(self.root.parent / "team")
        snapshot = exported / snapshot.relative_to(self.dev)
        self.configure(f"mode = 'IMPORT'; importDir = {groovy_literal(exported)}")
        args = ["setup", "--env", "dev"]
        security = exported / "runtime/security.env"
        original = security.read_text()
        security.unlink()
        self.assertIn("缺少 security.env", self.cmd(*args, ok=False))
        saved = self.dev / "secrets.json"
        self.assertFalse(saved.exists())
        security.write_text(original)
        iam = exported / "runtime/iam.env"
        original_iam = iam.read_bytes()
        iam_values = read_env(iam)
        iam_values.pop("IAM_DATABASE")
        iam.write_text(encode_env(iam_values))
        self.assertIn("IAM_DATABASE", self.cmd(*args, ok=False))
        self.assertFalse(saved.exists())
        iam.write_bytes(original_iam)
        self.cmd("check", "--env", "dev", ok=False)
        self.cmd(*args)
        self.cmd(*args)
        self.cmd("check", "--env", "dev")
        self.assertEqual(json.loads(saved.read_text())["keys"], json.loads((exported / "secrets.json").read_text())["keys"])
        security.write_text("SECURITY_AUTHORITY_HMAC_KEY=only-in-fixture\n")
        self.assertIn("冲突", self.cmd(*args, ok=False))
        security.write_text(original)
        source = snapshot / "in-common.yml"
        source.write_text(source.read_text() + "\n# update\n")
        self.assertIn("confirmSource", self.cmd(*args, ok=False))
        saved.unlink()
        self.assertIn("恢复", self.cmd(*args, ok=False))

    def test_dev_web_trust_exports_only_public_roots_from_checked_snapshot(self):
        snapshot = self.fresh() / "in-security-crypto.yml"
        home = self.root.parent / "home"
        web = home / ".ingot/file-dev/web"
        web.mkdir(parents=True)
        script = shutil.copy2(ROOT / "services-env/dev_file.py", self.tool)

        def export(ok=True):
            self.cmd(script, "trust", program=[sys.executable, "-B"], env=dict(self.env, HOME=str(home)), ok=ok)

        export()
        marker = web / "h2-public.txt"
        material = json.loads((self.dev / "secrets.json").read_text())
        payload = material["h2_wire"].splitlines()[0].split(".")[1]
        generation = json.loads(base64.urlsafe_b64decode(payload + "==="))["generation"]
        roots = [root.rstrip("=").replace("+", "-").replace("/", "_") for root in material["h2_root_public"]]
        expected = ":".join(["ingot-h2-v1", "dev", str(generation), *roots]) + "\n"
        self.assertEqual(marker.stat().st_mode & 0o777, 0o600)
        self.assertTrue(marker.read_text() == expected)
        snapshot.write_bytes(snapshot.read_bytes() + b"# unexpected change\n")
        export(ok=False)
        self.assertTrue(marker.read_text() == expected)

    def test_dev_six_service_upgrade_preserves_identity_and_rejects_partial_manifest(self):
        self.fresh()
        manifest, saved = self.dev / ".manifest.json", self.dev / "secrets.json"
        state, material = json.loads(manifest.read_text()), json.loads(saved.read_text())
        del material["keys"]["FILE_AUTHORITY_HMAC_KEY"]
        identity = {name: material[name] for name in ("env", "incarnation", "keys", "ledger_versions", "hybrid_versions")}
        state["identity"] = hashlib.sha256((json.dumps(identity, sort_keys=True, indent=2) + "\n").encode()).hexdigest()
        saved.write_text(json.dumps(material))
        for output in ("runtime/file.env", "idea/Ingot_DEV_file.xml", "nacos/DEV_GROUP/in-service-file.yml"):
            del state["files"][output]
            (self.idea / "Ingot_DEV_file.xml" if output.startswith("idea/") else self.dev / output).unlink()
            manifest.write_text(json.dumps(state))
            if output == "runtime/file.env":
                self.assertIn("托管清单不完整", self.cmd("setup", "--env", "dev", ok=False))
        self.cmd("check", "--env", "dev", ok=False)
        self.cmd("setup", "--env", "dev")
        upgraded = json.loads(saved.read_text())
        self.assertEqual(material["incarnation"], upgraded["incarnation"])
        self.assertEqual(state["fieldBinding"], json.loads(manifest.read_text())["fieldBinding"])
        self.assertEqual(32, len(base64.b64decode(upgraded["keys"].pop("FILE_AUTHORITY_HMAC_KEY"))))
        self.assertTrue(material["keys"] == upgraded["keys"])
        self.cmd("check", "--env", "dev")

    def test_repeat_keeps_keys_and_emptied_directory_starts_new_instance(self):
        self.fresh()
        saved = self.dev / "secrets.json"
        material = saved.read_bytes()
        # Changing connection values keeps the mode and the instance keys.
        self.configure("mode = 'NEW'", dict(INPUT, IAM__LOG_PATH="/tmp/fixture logs"))
        self.cmd("setup", "--env", "dev")
        self.cmd("check", "--env", "dev")
        self.assertEqual(material, saved.read_bytes())
        self.assertEqual("/tmp/fixture logs", read_env(self.dev / "runtime/iam.env")["LOG_PATH"])
        # Material without its manifest is never adopted or replaced.
        manifest = self.dev / ".manifest.json"
        record = manifest.read_bytes()
        manifest.unlink()
        self.assertIn("拒绝覆盖", self.cmd("setup", "--env", "dev", ok=False))
        self.assertEqual(material, saved.read_bytes())
        manifest.write_bytes(record)
        manifest.chmod(0o600)
        self.cmd("check", "--env", "dev")
        # Everything under dev was deleted by mistake. The marked run configurations are replaced with new keys.
        stale = (self.idea / "Ingot_DEV_auth.xml").read_text()
        shutil.rmtree(self.dev)
        self.dev.mkdir(mode=0o700)
        self.assertIn("新的实例密钥", self.cmd("setup", "--env", "dev"))
        self.cmd("check", "--env", "dev")
        self.assertNotEqual(json.loads(material)["keys"], json.loads(saved.read_text())["keys"])
        self.assertNotEqual(stale, (self.idea / "Ingot_DEV_auth.xml").read_text())
        # A lone secrets.json is not a managed environment either.
        shutil.rmtree(self.dev)
        shutil.rmtree(self.idea)
        self.dev.mkdir(mode=0o700)
        saved.write_bytes(material)
        saved.chmod(0o600)
        self.assertIn("没有托管清单", self.cmd("setup", "--env", "dev", ok=False))
        self.assertEqual(material, saved.read_bytes())

    def test_java_rejects_mismatch_missing_history_and_unknown_override(self):
        source = self.root / "nacos/DEV_GROUP"
        auth = source / "in-service-auth.yml"
        auth.write_text(auth.read_text().replace("      encryption-keys:\n",
                        "      encryption-keys:\n        old: ${AUTH_LEDGER_ENCRYPTION_KEY_OLD}\n"))
        self.fresh()
        saved = self.dev / "secrets.json"
        material = json.loads(saved.read_text())
        self.assertIn("old", material["ledger_versions"])
        crypto = source / "in-security-crypto.yml"
        original = crypto.read_text()
        crypto.write_text(re.sub(r"public-key: \S+", "public-key: unrelated", original, count=1))
        token = re.search(r"confirmSource = '[a-f0-9]{64}'", self.cmd("setup", "--env", "dev", ok=False))[0]
        self.configure("mode = 'NEW'; " + token, INPUT)
        self.assertIn("公钥", self.cmd("setup", "--env", "dev", ok=False))
        crypto.write_text(original)
        self.configure("mode = 'NEW'", dict(INPUT, GATEWAY__MYSQL_PASSWORD="only-in-fixture"))
        self.assertIn("GATEWAY__MYSQL_PASSWORD", self.cmd("check", "--env", "dev", ok=False))
        self.configure("mode = 'NEW'", INPUT)
        self.cmd("check", "--env", "dev")
        self.assertTrue(material == json.loads(saved.read_text()))
        del material["keys"]["AUTH_LEDGER_ENCRYPTION_KEY_OLD"]
        saved.write_text(json.dumps(material))
        self.cmd("setup", "--env", "dev", ok=False)

    def test_file_driven_split_source_and_mode_guard(self):
        snapshot = self.fresh()
        self.idea.rename(self.root / "first-idea")
        original = self.root.parent / "team source"
        self.dev.rename(original)
        self.config.unlink()
        self.assertIn("待填写", self.cmd(ok=False))
        source = original / snapshot.relative_to(self.dev)
        body = (f"mode = 'IMPORT'; runtimeDir = '{original / 'runtime'}'; configDir = '{source}'")
        self.config.write_text("ingotEnvironment { " + body + " }")
        self.assertIn("已完成", self.cmd())
        self.cmd("check", "--env", "dev")
        before = (self.dev / "secrets.json").read_bytes()
        self.config.write_text("ingotEnvironment { mode = 'NEW' }")
        self.assertIn("拒绝切换", self.cmd(ok=False))
        common = original / "runtime/common.env"
        self.config.write_text("ingotEnvironment { " + body + " }")
        with common.open("a") as stream:
            stream.write("# updated\n")
        prompt = self.cmd(ok=False)
        token = re.search(r"confirmSource = '[a-f0-9]{64}'", prompt)[0]
        self.config.write_text("ingotEnvironment { " + body + "; " + token + " }")
        self.cmd()
        with common.open("a") as stream:
            stream.write("# changed again\n")
        self.assertIn("待确认", self.cmd(ok=False))
        self.assertTrue(before == (self.dev / "secrets.json").read_bytes())
        moved = original.rename(self.root.parent / "relocated source")
        body = body.replace(str(original), str(moved))
        self.config.write_text("ingotEnvironment { " + body + " }")
        token = re.search(r"confirmSource = '[a-f0-9]{64}'", self.cmd(ok=False))[0]
        self.config.write_text("ingotEnvironment { " + body + "; " + token + " }")
        self.cmd()
        self.assertEqual(json.loads(before)["keys"], json.loads((self.dev / "secrets.json").read_bytes())["keys"])

    def test_lock_and_unreadable_journal(self):
        self.configure("mode = 'NEW'", INPUT)
        self.dev.mkdir(mode=0o700)
        fd = os.open(self.root, os.O_RDONLY)
        try:
            fcntl.flock(fd, fcntl.LOCK_EX)
            self.assertIn("进行中", self.cmd("setup", "--env", "dev", ok=False))
        finally:
            os.close(fd)
        # A journal this tool did not write is left untouched for a matched restore.
        pending = self.dev / ".pending.json"
        pending.write_text('{"transaction": "0", "changes": {}}')
        pending.chmod(0o600)
        self.cmd("check", "--env", "dev", ok=False)
        self.assertIn("无法识别", self.cmd("setup", "--env", "dev", ok=False))
        self.assertTrue(pending.exists())
        self.assertFalse((self.dev / "secrets.json").exists())
        pending.unlink()
        self.assertIn("已完成", self.cmd("setup", "--env", "dev"))

    def test_conditional_credentials_and_import_overrides(self):
        self.fresh(dict(INPUT, DRUID_USERNAME="console", DRUID_PASSWORD="fixture",
                        IAM__DRUID_STAT_VIEW_ENABLED="true", INITIAL_PASSWORD_FIXED_VALUE="unused"))
        runtime = self.dev / "runtime"
        for s in SERVICES:
            row = {**read_env(runtime / "common.env"), **read_env(runtime / f"{s}.env")}
            self.assertEqual(s == "iam", "DRUID_PASSWORD" in row)
            self.assertNotIn("INITIAL_PASSWORD_FIXED_VALUE", row)
        self.idea.rename(self.root / "original-idea")
        exported = self.dev.rename(self.root.parent / "imported")
        self.configure(f"mode = 'IMPORT'; importDir = {groovy_literal(exported)}")
        self.cmd("setup", "--env", "dev")
        self.assertEqual("iam", read_env(self.dev / "runtime/iam.env")["MYSQL_USERNAME"])
        report = json.loads(self.cmd("inventory", "--env", "dev"))
        self.assertEqual("external-unverified", report["h2"]["signingRoots"])
        self.assertEqual(["iam"], report["holders"]["DRUID_PASSWORD"])

    @unittest.skipUnless(os.environ.get("IDEA_HOME"), "Set IDEA_HOME to verify with IntelliJ serializers")
    def test_intellij_reads_all_configurations_twice(self):
        home = Path(os.environ["IDEA_HOME"])
        java = next(p for p in (home / "jbr/Contents/Home/bin/java", home / "jbr/bin/java") if p.exists())
        cp = os.pathsep.join(str(home / d / "*") for d in ("lib", "plugins/java/lib", "plugins/java/lib/modules",
                                                            "plugins/spring-boot-plugin/lib/modules"))
        command = [java, "-Djava.awt.headless=true", f"-Didea.home.path={home}",
                   f"-Didea.system.path={self.root}/system", f"-Didea.config.path={self.root}/config",
                   "-cp", cp, INTEGRATION_TESTS / "IdeaConfigCheck.java", self.idea]
        self.fresh()
        self.cmd(program=command)
        self.cmd()
        self.assertIn("SpringBootApplicationConfigurationType", (self.idea / "Ingot_DEV_auth.xml").read_text())
        self.cmd(program=command)

    def test_invalid_group_limits_stop_before_initialization(self):
        for total, search in (("4", "6"), ("13", "6"), ("8", "0"), ("1", "1.5")):
            with self.subTest(total=total, search=search):
                self.configure("mode = 'NEW'", {**INPUT, "IAM__INGOT_IAM_GROUP_FILTER_CONCURRENCY": total,
                                                 "IAM__INGOT_IAM_GROUP_SEARCH_CONCURRENCY": search})
                self.assertIn("concurrency", self.cmd("setup", "--env", "dev", ok=False))
                self.assertFalse((self.dev / "secrets.json").exists())

    def test_iam_group_concurrency_defaults_and_scoped_overrides(self):
        for group in GROUPS.values():
            with self.subTest(group=group):
                config = yaml.safe_load((self.root / "nacos" / group / "in-service-iam.yml").read_text())
                iam = config["ingot"]["iam"]
                self.assertEqual(iam["group-filter-concurrency"], "${INGOT_IAM_GROUP_FILTER_CONCURRENCY:12}")
                self.assertEqual(iam["group-search-concurrency"], "${INGOT_IAM_GROUP_SEARCH_CONCURRENCY:6}")

        limits = {"INGOT_IAM_GROUP_FILTER_CONCURRENCY": "4", "INGOT_IAM_GROUP_SEARCH_CONCURRENCY": "4"}
        self.fresh({**INPUT, **{f"IAM__{key}": value for key, value in limits.items()}})
        runtime = self.dev / "runtime"
        self.assertTrue(limits.keys().isdisjoint(read_env(runtime / "common.env")))
        for service in SERVICES:
            env = read_env(runtime / f"{service}.env")
            self.assertEqual({k: env[k] for k in limits if k in env}, limits if service == "iam" else {})

    def test_catalog_matches_documentation(self):
        catalog = self.cmd("--catalog", program=["python3", ROOT / "deploy/services/preflight.py"])
        doc = (ROOT / "nacos/README.md").read_text()
        self.assertEqual(catalog.strip(), doc.split("<!-- VARIABLE_CATALOG_START -->")[1].split(
            "<!-- VARIABLE_CATALOG_END -->")[0].strip())

    @unittest.skipUnless(os.environ.get("INGOT_TEST_BOOT_JARS") == "1", "Build all bootJar artifacts to test Spring binding")
    def test_packaged_spring_binding(self):
        classes = self.root / "probe"
        classes.mkdir()
        cases = {}
        for env, group in GROUPS.items():
            inputs = dict(INPUT, NACOS_SERVER_ADDR="fixture:8848", AUDIT_MODE="CENTRAL")
            if env == "dev":
                self.fresh(dict(inputs, AUDIT_DATABASE="fixture_audit"))
                base = self.dev
            else:
                base = self.root.parent / "environment" / env
                base.mkdir(mode=0o700, parents=True)
                self.configure("mode = 'NEW'", inputs, path=base / "env.gradle")
                self.cmd("setup", "--env", env, "--env-root", base.parent)
            runtime = base / "runtime"
            common = read_env(runtime / "common.env")
            rows = {s: {**common, **read_env(runtime / f"{s}.env")} for s in ALL_SERVICES}
            cases[env] = base / "nacos" / group, rows
        probe = self.root / "boot-archives.gradle"
        probe.write_text("""gradle.projectsEvaluated {
            gradle.rootProject.tasks.register('listFixtureBootArchives') {
                // Check all assembled services, including the optional audit service.
                dependsOn gradle.rootProject.allprojects.findAll { p ->
                    p.extensions.findByName('ingotAssemble')?.serviceName
                }.collect { p -> p.tasks.named('bootJar') }
                doLast {
                    gradle.rootProject.allprojects.each { p ->
                        def service = p.extensions.findByName('ingotAssemble')?.serviceName
                        if (service) println("INGOT_BOOT_JAR " + service + " " + p.tasks.named('bootJar').get().archiveFile.get().asFile)
                    }
                }
            }
        }""")
        report = subprocess.check_output([str(ROOT / "gradlew"), "--offline", "-q", "--console=plain", "-I",
                                          str(probe), "listFixtureBootArchives"], cwd=ROOT, text=True)
        archives = dict(line.removeprefix("INGOT_BOOT_JAR ").split(" ", 1) for line in report.splitlines()
                        if line.startswith("INGOT_BOOT_JAR "))
        self.assertEqual(set(ALL_SERVICES), set(archives))
        packages = ["python3", ROOT / "tools/iam/password_grace.py", "packages", "--jars"]
        self.cmd(archives["auth"], archives["iam"], program=packages)
        partial = self.root / "partial-auth.jar"
        with zipfile.ZipFile(archives["auth"]) as source, zipfile.ZipFile(partial, "w") as target:
            for entry in source.namelist():
                if entry.startswith("BOOT-INF/classes/") and not entry.endswith("/LedgerRetentionGroup.class"):
                    target.writestr(entry, source.read(entry))
        for auth, iam, reason in ((partial, archives["iam"], "LedgerRetentionGroup"),
                                  (archives["auth"], partial, "iam missing")):
            failure = subprocess.run([*packages, auth, iam], cwd=self.root, capture_output=True, text=True, timeout=15)
            self.assertNotEqual(0, failure.returncode)
            self.assertIn(reason, failure.stderr)
        for s in ALL_SERVICES:
            resources = classes / s
            resources.mkdir()
            with zipfile.ZipFile(archives[s]) as jar:
                if s in {"iam", "member", "file"}:
                    self.assertEqual(s == "file", any(name.startswith("BOOT-INF/lib/ingot-oss-minio-")
                                                     for name in jar.namelist()), s)
                    self.assertTrue(any(name.startswith("BOOT-INF/lib/ingot-file-client-")
                                        for name in jar.namelist()), s)
                for entry in jar.namelist():
                    if re.fullmatch(r"BOOT-INF/classes/application(?:-dev|-test|-prod)?\.yml", entry):
                        name = Path(entry).name
                        data = jar.read(entry)
                        self.assertEqual(data, (ROOT / module(s) / "src/main/resources" / name).read_bytes(), name)
                        (resources / name).write_bytes(data)
                    if re.fullmatch(r"BOOT-INF/lib/(?:spring-(?:boot|core|beans|context|jcl|expression)|snakeyaml)-[0-9.]+\.jar", entry):
                        (resources / Path(entry).name).write_bytes(jar.read(entry))
            cp = os.pathsep.join((str(classes), str(resources / "*")))
            self.cmd("-proc:none", "-cp", cp, "-d", classes, INTEGRATION_TESTS / "SpringConfigCheck.java",
                     program=["javac"])
            for env, (snapshot, rows) in cases.items():
                modes = ("standalone", "group-replication") if s in ("auth", "iam") else (None,)
                for mode in modes:
                    process = {**self.env, **rows[s]}
                    if mode:
                        process["INGOT_SECURITY_LEDGER_STORAGE_MODE"] = mode
                    with self.subTest(service=s, profile=env, mode=mode):
                        self.cmd("-cp", cp, "SpringConfigCheck", resources, snapshot, s, env,
                                 env=process, program=["java"])

    def test_process_and_snapshot_guards(self):
        snapshot = self.fresh()
        args = ["check", "--env", "dev", "--service", "gateway", "--process-env", "--config-dir", snapshot]
        env = {**self.env, **read_env(self.dev / "runtime/common.env"), **read_env(self.dev / "runtime/gateway.env")}
        self.cmd(*args, env=env)
        self.cmd(*args, env=dict(env, JAVA_OPTS="-Dspring.profiles.active=prod"), ok=False)
        self.cmd(*args, env=dict(env, NACOS_GROUP="TEST_GROUP"), ok=False)
        path = snapshot / "in-service-auth.yml"
        path.write_text(path.read_text() + "\ningot: {}\n")
        self.assertIn("重复", self.cmd(*args, env=env, ok=False))

    def test_all_profiles_modes_and_history(self):
        fixture = Contract("dev", ROOT / "nacos/DEV_GROUP")
        material = fixture.generate()
        for env, group in GROUPS.items():
            source = self.root / "nacos" / group
            c = Contract(env, source)
            managed = c.material(material["incarnation"], dict(material["keys"]))
            managed["provision"] = True
            crypto = source / "in-security-crypto.yml"
            crypto.write_text(re.sub(r"public-key: \S+", "public-key: REPLACE_WITH_PUBLIC_KEY", crypto.read_text()))
            auth = source / "in-service-auth.yml"
            auth.write_text(auth.read_text().replace("      encryption-keys:\n", "      encryption-keys:\n        old: $" + "{AUTH_LEDGER_ENCRYPTION_KEY_OLD}\n"))
            c = Contract(env, source)
            managed["ledger_versions"] = c.ring
            managed["keys"]["AUTH_LEDGER_ENCRYPTION_KEY_OLD"] = base64.b64encode(os.urandom(32)).decode()
            text = c.render(managed)
            iam = yaml.safe_load(text["in-service-iam.yml"])
            self.assertTrue(iam["ingot"]["security"]["retention"]["auth-incarnation"] == material["incarnation"])
            rows = c.expand(dict(INPUT, NACOS_SERVER_ADDR="fixture:8848"))
            for s, row in rows.items():
                row.update({k: v for k, v in managed["keys"].items() if k in c.allowed[s]})
            for mode in ("standalone", "group-replication"):
                for s in ("auth", "iam"):
                    rows[s]["INGOT_SECURITY_LEDGER_STORAGE_MODE"] = mode
                c.validate(text, rows)
            rows["iam"]["DRUID_STAT_VIEW_ENABLED"] = "true"
            with self.assertRaisesRegex(Problem, "DRUID_USERNAME"):
                c.validate(text, rows)
            del managed["keys"]["AUTH_LEDGER_ENCRYPTION_KEY_OLD"]
            with self.assertRaisesRegex(Problem, "OLD"):
                c.render(managed)

    def test_test_and_prod_file_delivery(self):
        external = self.root.parent / "external"
        fixture = Contract("dev", ROOT / "nacos/DEV_GROUP").generate()
        for env in ("test", "prod"):
            options = ["--env", env, "--env-root", external]
            base = external / env
            source = self.root / "nacos" / GROUPS[env]
            crypto = source / "in-security-crypto.yml"
            crypto.write_text(re.sub(r"public-key: \S+", "public-key: REPLACE_WITH_PUBLIC_KEY", crypto.read_text()))
            saved = self.provision(base, Contract(env, source).material(fixture["incarnation"], fixture["keys"]))
            self.configure(f"mode = 'NEW'; configDir = {groovy_literal(source)}",
                           dict(INPUT, NACOS_SERVER_ADDR="fixture:8848"), path=base / "env.gradle")
            # Without a prior Setup the read-only check has nothing to compare and writes nothing.
            self.cmd("check", *options, ok=False)
            self.assertFalse((base / "runtime").exists())
            self.cmd("setup", *options)
            self.assertFalse(self.idea.exists())
            self.assertEqual(fixture["keys"], json.loads(saved.read_text())["keys"])
            self.assert_ledger_binding(base / "nacos" / GROUPS[env], fixture["incarnation"])
            report = json.loads(self.cmd("inventory", *options))
            self.assertEqual(env, report["environment"])
            self.assertEqual("local-verified", report["h2"]["signingRoots"])
            generated = read_env(base / "compose.env")
            self.assertEqual("fixture_iam", generated["IAM_DATABASE"])
            self.assertEqual("/etc/ingot/field-keys", generated["INGOT_FIELD_KEY_DIR"])
            for name in ("iam", "member"):
                self.assertEqual("/run/ingot/field-keys.json",
                                 read_env(base / f"runtime/{name}.env")[f"INGOT_{name.upper()}_FIELD_KEYS"])
            for service in SERVICES:
                self.assertEqual("0.5", generated[f"{service.upper()}_CPU_RESERVATION"])
                self.assertEqual("1g", generated[f"{service.upper()}_MEMORY_RESERVATION"])
            self.cmd("check", *options)
            compose = external / "compose.env"
            template = fixture_compose(DEPLOY / "env-templates/env.4c8g.template", env)
            compose.write_text(template + "\nINGOT_SERVICE_ENV_DIR=" + str(base / "runtime") + "\n")
            args = ["check", *options, "--compose-env", compose]
            self.cmd(*args)
            self.cmd(*args, env=dict(self.env, IAM_DATABASE="other"), ok=False)
            self.cmd(*args, env=dict(self.env, INGOT_FIELD_KEY_DIR="/other"), ok=False)
            model = self.deploy / "docker-compose.standalone.yml"
            model_text = model.read_text()
            model.write_text(model_text.replace("/iam.json:/run/ingot/", "/member.json:/run/ingot/"))
            self.assertIn("只读挂载", self.cmd(*args, ok=False))
            model.write_text(model_text)
            self.cmd(*args, env=dict(self.env, INGOT_SERVICE_ENV_DIR="/other"), ok=False)
            self.cmd("--group", GROUPS[env], "--config-dir", base / "nacos" / GROUPS[env],
                     "--env-dir", base / "runtime", "--compose-env", compose,
                     program=["python3", self.deploy / "preflight.py"])

    def test_external_provision_and_recovery(self):
        # Use an existing matched identity and independently supplied initial snapshot.
        fixture = Contract("dev", ROOT / "nacos/DEV_GROUP").generate()
        group = GROUPS["test"]
        source = self.root.parent / "source" / group
        shutil.copytree(self.root / "nacos" / group, source)
        crypto = source / "in-security-crypto.yml"
        crypto.write_text(re.sub(r"public-key: \S+", "public-key: REPLACE_WITH_PUBLIC_KEY", crypto.read_text()))
        data = Contract("test", source).material(fixture["incarnation"], fixture["keys"])
        base = self.root.parent / "private" / "test"
        options = ["--env", "test", "--env-root", base.parent]
        self.cmd("setup", *options, ok=False)
        config = base / "env.gradle"
        config.write_text("""ingotEnvironment {
            mode = 'NEW'; configDir = '../../source/TEST_GROUP'
            nacos { serverAddr = 'fixture:8848'; username = 'fixture'; password = 'only-in-fixture' }
            mysql { username = 'db'; password = 'example'; iamDatabase = 'fixture_iam' }
            redis { password = 'example' }
            minio { endpoint = 'https://minio:9000'; accessKey = 'fixture'; secretKey = 'example' }
        }""")
        saved = self.provision(base, data)
        self.cmd("setup", *options)
        self.assertEqual(data["keys"], json.loads(saved.read_text())["keys"])
        compose = base / "compose.env"
        initial = compose.read_bytes()
        cfg = config.read_text()
        for invalid in ["REGISTRY_URL = 'private'", "GATEWAY_PORT = 65536", "IAM_MEMORY = 'invalid'",
                        "IAM_CPU_RESERVATION = '0'", "BFF_MEMORY_RESERVATION = 'invalid'",
                        "INGOT_FIELD_KEY_DIR = '/unsafe/../keys'"]:
            config.write_text(cfg.replace("mode = ", "compose { " + invalid + " }; mode = "))
            self.cmd("setup", *options, ok=False)
            self.assertEqual(initial, compose.read_bytes())
        profile = "compose { resourceProfile = '16c32g'; GATEWAY_CPU_RESERVATION = '0.75'; BFF_MEMORY_RESERVATION = '900m' }"
        config.write_text(cfg.replace("mode = ", profile + "; mode = "))
        self.cmd("setup", *options)
        generated = read_env(compose)
        self.assertEqual("0.75", generated["GATEWAY_CPU_RESERVATION"])
        self.assertEqual("900m", generated["BFF_MEMORY_RESERVATION"])
        self.assertNotIn("AUTH_CPU_RESERVATION", generated)
        self.assertTrue(all(generated[s.upper() + "_REPLICAS"] == "2" for s in SERVICES))
        config.write_text(cfg)
        self.cmd("setup", *options)
        self.assertEqual(initial, compose.read_bytes())
        compose.unlink()
        self.cmd("check", *options, ok=False)
        self.assertFalse(compose.exists())
        self.cmd("setup", *options)
        self.assertEqual(initial, compose.read_bytes())
        backup = saved.read_bytes()
        saved.unlink()
        self.cmd("setup", *options, ok=False)
        self.assertFalse(saved.exists())
        saved.write_bytes(backup)
        saved.chmod(0o600)
        self.cmd("check", *options)
        self.cmd("setup", *options)
        self.assertEqual(backup, saved.read_bytes())

    def test_idea_selection_and_generated_input_guard(self):
        self.idea.mkdir(parents=True, mode=0o700)
        custom = self.idea / "mine.xml"
        custom.write_text("<configuration name='Mine'/>")
        self.configure("mode = 'NEW'; idea { enabled = true; configurationType = 'SPRING_BOOT' }", INPUT)
        self.assertIn("已完成", self.cmd())
        material = (self.dev / "secrets.json").read_bytes()
        self.assertEqual(INPUT, read_env(self.dev / "inputs.env"))
        path = self.idea / "Ingot_DEV_auth.xml"
        self.assertIn("SpringBootApplicationConfigurationType", path.read_text())
        original = self.config.read_text()
        self.config.write_text(original.replace("SPRING_BOOT", "APPLICATION"))
        self.cmd("check", "--env", "dev", ok=False)
        self.assertIn("SpringBootApplicationConfigurationType", path.read_text())
        self.cmd()
        self.assertIn('type="Application"', path.read_text())
        self.config.write_text(original.replace("enabled = true", "enabled = false"))
        self.cmd()
        self.assertFalse(path.exists())
        self.assertTrue(custom.exists())
        self.cmd("check", "--env", "dev")
        self.config.write_text(original)
        self.cmd()
        self.assertTrue(path.exists())
        with (self.dev / "inputs.env").open("a") as stream:
            stream.write("# user edit\n")
        self.assertIn("手改", self.cmd(ok=False))
        self.assertTrue(material == (self.dev / "secrets.json").read_bytes())

    def test_declarative_input_and_readonly(self):
        self.assertIn("待填写", self.cmd(ok=False))
        self.assertFalse((self.dev / "inputs.env").exists())
        for value in ["println 'only-in-fixture'", "mode = 'NEW'; mode = 'IMPORT'", "mode = 'EXISTING'",
                      "mode = 'only-in-fixture", "mode = 'NEW'; idea { enabled = 'maybe' }",
                      "mode = 'NEW'; mysql { password = System.getenv('HOME') }"]:
            self.config.write_text("ingotEnvironment { " + value + " }")
            self.cmd(ok=False)
            self.assertFalse((self.dev / "secrets.json").exists())
        self.config.write_text("""ingotEnvironment {
            mode = 'NEW'
            nacos { username = 'fixture'; password = 'only-in-fixture' }
            redis { password = 'example' }
            mysql { username = 'db'; password = 'example'; iamDatabase = 'fixture_iam' }
            minio { accessKey = 'fixture'; secretKey = 'example' }
            overrides { IAM__SERVER_PORT = 5200 }
        }""")
        self.cmd()
        self.config.write_text(self.config.read_text().replace("5200", "5210"))
        self.cmd("check", "--env", "dev", ok=False)
        self.assertEqual("5200", read_env(self.dev / "inputs.env")["IAM__SERVER_PORT"])
        self.cmd()
        self.assertEqual("5210", read_env(self.dev / "inputs.env")["IAM__SERVER_PORT"])
        self.cmd("check", "--env", "dev")
        self.config.unlink()
        self.assertIn("恢复", self.cmd(ok=False))

    @unittest.skipUnless(shutil.which("git"), "Git needed for checkout assertions")
    def test_git_executable_and_ignore(self):
        shutil.copy2(ROOT / ".gitignore", self.root)
        self.cmd("init", "-q", program=["git"])
        self.cmd("add", ".", program=["git"])
        self.assertTrue(self.cmd("ls-files", "-s", "services-env/setup.sh", program=["git"]).startswith("100755 "))
        checkout = self.root.parent / "clean checkout"
        self.cmd("checkout-index", "-a", "--prefix=" + str(checkout) + "/", program=["git"])
        self.cmd("--help", cwd=checkout, program=[checkout / "services-env/setup.sh"])
        self.fresh()
        self.cmd("init", "-q", cwd=checkout, program=["git"])
        for name in ("README.md", "README.zh-CN.md"):
            guide = (ROOT / name).read_text()
            self.assertGreaterEqual(guide.count("](./services-env/README.md)"), 2)
            self.assertIn("\n./services-env/setup.sh\n", guide)
        script = checkout / "services-env/setup.sh"
        self.cmd(cwd=checkout, program=[script], ok=False)
        config = checkout / "services-env/env.gradle"
        config.write_text("ingotEnvironment { mode = 'IMPORT'; importDir = '" + str(self.dev) + "' }")
        self.cmd(cwd=checkout, program=[script])
        self.cmd(cwd=checkout, program=[script])
        self.cmd("check", "--env", "dev", cwd=checkout, program=[checkout / "services-env/setup.sh"])
        for path in (self.dev / "runtime").glob("*.env"):
            expected = read_env(path)
            if path.stem in ("iam", "member"):
                expected[f"INGOT_{path.stem.upper()}_FIELD_KEYS"] = str(checkout / f"services-env/dev/field-keys/{path.stem}.json")
            self.assertTrue(expected == read_env(checkout / "services-env/dev/runtime" / path.name))
        self.assertEqual("", self.cmd(
            "status", "--short", "-uall", "--", "services-env/dev", "services-env/env.gradle",
            ".idea", program=["git"]))

    def test_standalone_wrapper_from_another_directory(self):
        # A separate delivery contains only deploy files. The stub never starts Docker.
        self.fresh()
        runtime = self.dev / "runtime"
        marker = self.root / "called"
        stub = self.root / "docker"
        stub.write_text('#!/bin/sh\n[ "$1" = compose ] && [ "$4" = up ] && [ "$5" = ingot-iam ] || exit 2\n'
                        'printf "%s" "$INGOT_SERVICE_ENV_DIR" > "$MARKER"\n')
        stub.chmod(0o700)
        env = dict(self.env, PATH=str(self.root) + ":" + self.env["PATH"], MARKER=str(marker))
        (self.deploy / ".env").write_text("IAM_DATABASE=fixture_iam\nINGOT_SERVICE_ENV_DIR=" + str(runtime) + "\n")
        self.cmd(env=env, program=[self.deploy / "run-iam.sh"])
        self.assertEqual(str(runtime), marker.read_text())
        self.cmd(env=dict(env, INGOT_SERVICE_ENV_DIR="/wrong"), program=[self.deploy / "run-iam.sh"], ok=False)
        custom = self.root / "custom compose"
        custom.mkdir()
        shutil.copy2(self.deploy / "docker-compose.standalone.yml", custom / "custom.yml")
        shutil.copytree(runtime, custom / "services-env")
        (custom / ".env").write_text("IAM_DATABASE=fixture_iam\n")
        self.cmd("start", "ingot-iam", "custom compose/custom.yml", env=env,
                 program=[self.deploy / "standalone-deploy.sh"])
        self.assertEqual(str(custom / "services-env"), marker.read_text())

    def test_swarm_wrapper_passes_interpolation_without_deploying(self):
        self.fresh()
        folder = self.root / "stack project"
        folder.mkdir()
        shutil.copy2(self.deploy / "docker-compose.yml", folder / "stack.yml")
        (folder / ".env").write_text("IAM_DATABASE=fixture_iam\nAUTH_VERSION=fixture\nINGOT_SERVICE_ENV_DIR="
                                     + str(self.dev / "runtime") + "\n")
        marker = self.root / "stack-called"
        stub = self.root / "docker"
        stub.write_text("""#!/bin/sh
case "$1 $2" in
    'info --format') echo '{"LocalNodeState":"active","ControlAvailable":true}' ;;
    'node ls') if [ "$3" = --format ]; then echo 'w1 Ready'; else echo w1; fi ;;
    'node inspect') echo 'w1 worker active ready linux 4000000000 8000000000' ;;
    'node ps'|'service ls') exit 0 ;;
    'service inspect') echo 's1 ingot_ingot-auth ingot 1 idle' ;;
    'service ps') echo task1 ;;
    'inspect --type') echo 's1 1 running running w1' ;;
    'network ls') echo 'netid ingot-overlay' ;;
    'network inspect') echo '{"Id":"netid","Name":"ingot-overlay","Driver":"overlay","Scope":"swarm","Options":{"encrypted":""}}' ;;
    'stack config')
        cat >/dev/null
        echo '{"services":{"ingot-auth":{"image":"test:1","deploy":{"resources":{"reservations":{"cpus":"1","memory":"1g"}}},"healthcheck":{"test":["CMD","true"]},"networks":{"extnet":null}}},"networks":{"extnet":{"name":"ingot-overlay","external":true}}}' ;;
    'stack deploy')
        test "$AUTH_VERSION" = shell-override && test "$IAM_DATABASE" = fixture_iam &&
        test "$PWD" = "$EXPECTED_DIR" && test -r "$INGOT_SERVICE_ENV_DIR/iam.env" || exit 2
        printf '%s' "$INGOT_SERVICE_ENV_DIR" > "$MARKER" ;;
    *) exit 3 ;;
esac
""")
        stub.chmod(0o700)
        env = dict(self.env, PATH=str(self.root) + ":" + self.env["PATH"], MARKER=str(marker),
                   EXPECTED_DIR=str(folder), AUTH_VERSION="shell-override")
        self.cmd("deploy", "stack project/stack.yml", env=env, program=[self.deploy / "swarm-deploy.sh"])
        self.assertFalse(Path(marker.read_text()).exists())

    @unittest.skipUnless(shutil.which("docker"), "Docker CLI needed for offline stack rendering")
    def test_swarm_reservations_do_not_exceed_effective_memory_limits(self):
        runtime = self.deploy / "services-env"
        runtime.mkdir()
        for name in ("common", *SERVICES):
            (runtime / f"{name}.env").touch()
        compose = self.deploy / ".env"
        defaults = {s: "2g" for s in SERVICES}
        defaults.update(bff="1g", security="512m", file="512m")
        for template in sorted((self.deploy / "env-templates").glob("env.*.template")):
            compose.write_text(fixture_compose(template, "prod"))
            limits = read_env(compose)
            for overrides in ({}, {"AUTH_MEMORY": "768m", "SECURITY_MEMORY": "384m"},
                              {"AUTH_MEMORY": "0", "GATEWAY_MEMORY": ".5g"}):
                output = self.cmd("stack", "config", "-c", "docker-compose.yml", cwd=self.deploy,
                                  env={**self.env, **overrides}, program=["python3", "runtime_env.py"])
                services = yaml.safe_load(output)["services"]
                for service in SERVICES:
                    with self.subTest(template=template.name, overrides=overrides, service=service):
                        name = f"{service.upper()}_MEMORY"
                        limit = memory_bytes(overrides.get(name, limits[name]))
                        resources = services[f"ingot-{service}"]["deploy"]["resources"]
                        reserved = memory_bytes(limits.get(name + "_RESERVATION", defaults[service]))
                        expected_reservation = min(limit, reserved) if limit else reserved
                        self.assertEqual(limit, memory_bytes(str(resources["limits"].get("memory", 0))))
                        self.assertEqual(expected_reservation,
                                         memory_bytes(str(resources["reservations"]["memory"])))

    def test_reject_conflicts_permissions_and_mismatch(self):
        self.configure("mode = 'NEW'", INPUT)
        self.idea.mkdir(parents=True, mode=0o700)
        other = self.idea / "custom.xml"
        other.write_text('<configuration name="Ingot DEV gateway"/>')
        self.assertIn("同名", self.cmd(ok=False))
        other.unlink()
        workspace = self.idea.parent / "workspace.xml"
        workspace.write_text('<project><configuration name="Ingot DEV auth"/></project>')
        self.assertIn("同名", self.cmd(ok=False))
        workspace.write_text('<project><configuration name="My debugging"/></project>')
        shared = self.root / ".run"
        shared.mkdir()
        (shared / "mine.run.xml").write_text('<configuration name="Ingot DEV iam"/>')
        self.assertIn("同名", self.cmd(ok=False))
        (shared / "mine.run.xml").unlink()
        (self.dev / "runtime").symlink_to(self.root)
        self.cmd(ok=False)
        (self.dev / "runtime").unlink()
        self.cmd()
        (self.dev / "inputs.env").chmod(0o644)
        self.assertIn("权限", self.cmd(ok=False))
        (self.dev / "inputs.env").chmod(0o600)
        self.cmd()
        snapshot = self.dev / "nacos/DEV_GROUP"
        self.assertEqual('<project><configuration name="My debugging"/></project>', workspace.read_text())
        c = Contract("dev", snapshot)
        material = json.loads((self.dev / "secrets.json").read_text())
        import preflight as pf
        name = next(iter(c.pairs.values()))
        keys = material["keys"]
        pem = pf.openssl("genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048")
        raw = pf.openssl("pkcs8", "-topk8", "-nocrypt", "-outform", "DER", data=pem)
        original = keys[name]
        keys[name] = base64.b64encode(raw).decode()
        with self.assertRaisesRegex(Problem, "公钥"):
            c.render(material)
        keys[name] = original
        hmac_names = [key for key in keys if key.endswith("_HMAC_KEY")]
        keys[hmac_names[0]] = keys[hmac_names[1]]
        with self.assertRaisesRegex(Problem, "复用"):
            c.render(material)

    def unpack_delivery(self):
        archive = self.root.parent / "services delivery.tar.gz"
        delivery = self.root.parent / "standalone delivery"
        self.cmd(archive, program=[DEPLOY / "package.sh"])
        self.cmd(archive, program=[DEPLOY / "package.sh"], ok=False)
        with tarfile.open(archive) as package:
            members = package.getmembers()
            for item in members:
                name = Path(item.name)
                self.assertTrue(item.isfile() and not name.is_absolute() and ".." not in name.parts)
                self.assertTrue(name.suffix in (".md", ".py", ".sh", ".yml", ".template")
                                or item.name == "file-topology.example.json", item.name)
                self.assertNotIn(".env", name.parts)
            package.extractall(delivery, members=members, **({"filter": "data"} if hasattr(tarfile, "data_filter") else {}))
        self.assertTrue(os.access(delivery / "run-iam.sh", os.X_OK))
        self.assertFalse((delivery / ".env").exists())
        self.assertFalse(list((delivery / "services-env").glob("*.env")))
        return delivery

    def test_delivery_excludes_local_state(self):
        delivery = self.unpack_delivery()
        self.assertTrue((delivery / "runtime_env.py").is_file())
        self.assertTrue((delivery / "audit/docker-compose.standalone.yml").is_file())
        self.assertTrue((delivery / "swarm_deploy.py").is_file())
        self.assertTrue((delivery / "swarm_capacity.py").is_file())
        self.assertTrue((delivery / "direct_delivery.py").is_file())
        self.assertTrue((delivery / "direct_material.py").is_file())
        self.assertTrue(os.access(delivery / "run-file.sh", os.X_OK))
        self.assertTrue((delivery / "FILE-CENTER.md").is_file())
        example = json.loads((delivery / "file-topology.example.json").read_text())
        self.assertEqual(set(example["images"]), set(SERVICES))
        for script in ("file_pool.py", "file_topology.py"):
            self.assertIn("usage:", self.cmd("--help", program=[sys.executable, delivery / script]))
        for script in ("swarm-deploy.sh", "ingot-overlay.sh"):
            self.assertIn("usage:", self.cmd("--help", program=[delivery / script]))
        self.assertEqual(3, len(list((delivery / "env-templates").glob("*.template"))))

    @unittest.skipUnless(shutil.which("docker"), "Docker CLI needed for isolated deployment migration")
    def test_release_directory_migration_and_rollback(self):
        delivery = self.unpack_delivery()
        self.fresh()
        old = delivery / "services-env"
        compose = delivery / ".env"
        templates = sorted((delivery / "env-templates").glob("*.template"))
        parsers = (["compose", "-f", "docker-compose.standalone.yml", "config", "--format", "json"],
                   ["stack", "config", "-c", "docker-compose.yml"])

        def model(args):
            raw = self.cmd(*args, cwd=delivery, program=["python3", "runtime_env.py"])
            services = yaml.safe_load(raw)["services"]
            self.assertEqual({"ingot-" + s for s in SERVICES}, set(services))
            return {s: (v["image"], v["environment"], v["healthcheck"]) for s, v in services.items()}

        for env in ("test", "prod"):
            group = GROUPS[env]
            external = self.root.parent / "managed"
            options = ["--env", env, "--env-root", external]
            runtime = external / env / "runtime"
            source = self.root.parent / "exports" / group
            source.mkdir(parents=True)
            # Synthetic exports retain the original versions and the selected group's business settings.
            c = Contract(env, ROOT / "nacos" / group)
            material = json.loads((self.dev / "secrets.json").read_text())
            dev = self.dev / "nacos/DEV_GROUP"
            for name, text in c.text.items():
                if name in ("in-service-auth.yml", "in-service-iam.yml"):
                    text = text.replace("REPLACE_WITH_INITIALIZED_LEDGER_INCARNATION", material["incarnation"])
                if name == "in-security-crypto.yml":
                    # 运行材料来自 DEV，清单、根和公钥必须整份换成 DEV，不能只换 public-key。
                    text = (dev / name).read_text()
                (source / name).write_text(text)
            from field_keys import prepare
            keys_dir = old.parent / "field-keys"
            if keys_dir.exists():
                shutil.rmtree(keys_dir)
            prepare(keys_dir, env + ":" + material["incarnation"], "SM4GCM")
            for path in (self.dev / "runtime").glob("*.env"):
                row = read_env(path)
                row.pop("INGOT_" + path.stem.upper() + "_FIELD_KEYS", None)
                if path.stem in ("iam", "member"):
                    row["INGOT_FIELD_SCOPE"] = env + ":" + material["incarnation"]
                if path.name == "common.env":
                    row.update(NACOS_GROUP=group, NACOS_SERVER_ADDR="fixture:8848")
                row.pop("IAM_DATABASE", None)  # Legacy deployments provide it through Compose.
                (old / path.name).write_text(encode_env(row))
            template = fixture_compose(templates[0], env)
            compose.write_text(template)
            original = [model(args) for args in parsers]
            self.cmd("setup", *options, ok=False)
            self.configure(f"mode = 'IMPORT'; runtimeDir = {groovy_literal(old)}; configDir = {groovy_literal(source)}",
                           {"IAM_DATABASE": "fixture_iam"}, path=external / env / "env.gradle")
            self.cmd("setup", *options)
            snapshot = external / env / "nacos" / group
            for path in source.glob("*.yml"):
                self.assertTrue(path.read_bytes() == (snapshot / path.name).read_bytes(), path.name)
            for s in SERVICES:
                row = {**read_env(runtime / "common.env"), **read_env(runtime / f"{s}.env")}
                if s in ("iam", "member"):
                    row[f"INGOT_{s.upper()}_FIELD_KEYS"] = str(runtime.parent / "field-keys" / (s + ".json"))
                self.cmd("check", "--env", env, "--process-env", "--service", s, "--config-dir", snapshot,
                         env={**self.env, **row, "JAVA_OPTS": "-Dspring.profiles.active=" + env})
            for resource in templates:
                selected = fixture_compose(resource, env)
                compose.write_text(selected + "\nINGOT_SERVICE_ENV_DIR=" + str(runtime) + "\n")
                self.cmd("check", *options, "--compose-env", compose)
                self.assertTrue(original == [model(args) for args in parsers], "deployment inputs changed")
            # Run the packaged compatibility CLI outside the repository with only the selected snapshot.
            compose.write_text(fixture_compose(templates[0], env, database=""))
            shell = dict(self.env, INGOT_SERVICE_ENV_DIR=str(runtime),
                         IAM_DATABASE=read_env(runtime / "iam.env")["IAM_DATABASE"])
            self.cmd("check", *options, "--compose-env", compose, env=shell)
            self.cmd("--group", group, "--config-dir", snapshot, "--env-dir", runtime, cwd=delivery,
                     env=shell, program=["python3", delivery / "preflight.py"])
            compose.write_text(template)
            self.assertTrue(original == [model(args) for args in parsers], "rollback differs")

    @unittest.skipUnless(shutil.which("docker"), "Docker CLI needed for offline Compose and stack rendering")
    def test_both_deployment_parsers_and_legacy(self):
        self.fresh()
        runtime = self.dev / "runtime"
        compose = self.deploy / ".env"
        template = fixture_compose(DEPLOY / "env-templates/env.4c8g.template", "dev")
        compose.write_text(template + "\nINGOT_SERVICE_ENV_DIR=" + str(runtime) + "\n")
        for legacy in (False, True):
            if legacy:
                shutil.copytree(runtime, self.deploy / "services-env")
                compose.write_text(template)
            for args in (["compose", "-f", "docker-compose.standalone.yml", "config", "--format", "json"],
                         ["stack", "config", "-c", "docker-compose.yml"]):
                body = self.cmd(*args, cwd=self.deploy, program=["python3", "runtime_env.py"])
                config = yaml.safe_load(body)
                for s in SERVICES:
                    actual = config["services"]["ingot-" + s]["environment"]
                    expected = {**read_env(runtime / "common.env"), **read_env(runtime / f"{s}.env")}
                    if s in ("iam", "member"):
                        expected["INGOT_" + s.upper() + "_FIELD_KEYS"] = "/run/ingot/field-keys.json"
                    for key, value in expected.items():
                        parsed = actual[key].replace("$$", "$") if args[0] == "compose" else actual[key]
                        self.assertTrue(value == parsed, f"{s} {key} changed in {args[0]}")
                self.assertEqual("fixture_iam", config["services"]["ingot-iam"]["environment"]["IAM_DATABASE"])
        compose.write_text(template + "\nINGOT_SERVICE_ENV_DIR=/missing-fixture\n")
        self.cmd("compose", "-f", "docker-compose.standalone.yml", "config", ok=False,
                 cwd=self.deploy, program=["python3", "runtime_env.py"])


if __name__ == "__main__":
    unittest.main()
