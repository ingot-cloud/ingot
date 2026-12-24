"""合成环境验证 Setup → ProtectedExport → age → 目标机配置和部署记录。"""
import base64
import io
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import tarfile
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[3]
sys.path[:0] = [str(ROOT / p) for p in ("deploy/release/tool", "deploy/services", "services-env")]
import direct_delivery
import direct_material
import instance
import materials
import preflight
import test_setup as fixture

AGE = shutil.which("ingot-age")
LIB = ROOT / fixture.PLUGIN / "cli/build/install/cli/lib"
try:
    from pyrage import x25519
except ImportError:
    x25519 = None


def encoded(size):
    return base64.b64encode(secrets.token_bytes(size)).decode()


class FieldValidation(unittest.TestCase):
    def test_schema_and_permissions(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            path = root / materials.field_name("iam")
            path.parent.mkdir(mode=0o700)
            env = dict(INGOT_FIELD_SCOPE="test:site", INGOT_IAM_FIELD_KEYS=materials.FIELD_MOUNT)
            ring = dict(domain="iam", scope="test:site", active="d1", indexId="i1", indexKey=encoded(32),
                        keys=dict(d1=dict(suite="SM4GCM", key=encoded(16))))
            def validate():
                return materials.field_history(root, "iam", "test", env)
            path.write_text(json.dumps(ring))
            path.chmod(0o600)
            self.assertIn("field/data/d1", validate())
            path.chmod(0o644)
            with self.assertRaises(materials.Invalid):
                validate()
            path.chmod(0o600)
            for override in (dict(domain="member"), dict(scope="prod:site"), dict(active="missing"),
                             dict(indexKey=encoded(16)), dict(extra=""), dict(indexId=""),
                             dict(keys=dict(d1=dict(suite="unknown", key=encoded(32))))):
                path.write_text(json.dumps(dict(ring, **override)))
                with self.assertRaises(materials.Invalid):
                    validate()
            path.write_text('{"active":"d1",' + json.dumps(ring)[1:])
            with self.assertRaises(materials.Invalid):
                validate()
            path.unlink()
            path.symlink_to(root / "other")
            with self.assertRaises(materials.Invalid):
                validate()


@unittest.skipUnless(AGE and LIB.is_dir() and x25519, "需要 ingot-age、pyrage 和环境 CLI installDist")
class FieldDelivery(unittest.TestCase):
    def setUp(self):
        self.fx = fixture.SetupTest()
        self.addCleanup(self.fx.doCleanups)
        self.fx.setUp()
        self.work = self.fx.root.parent
        self.pkg = self.work / "package"
        self.repo = self.work / "instance"
        self.revisions = self.repo / "config/revisions"
        for path in (self.pkg / "nacos", self.pkg / "protected", self.revisions, self.repo / "releases"):
            path.mkdir(parents=True, mode=0o700)
        shutil.copytree(self.fx.deploy, self.pkg / "services")
        self.source = self.pkg / "protected/environment.tar.age"
        self.credential = self.work / "identity"
        self.recipient = self.work / "recipient"
        identity = x25519.Identity.generate()
        self.credential.write_text(str(identity))
        self.credential.chmod(0o600)
        self.recipient.write_text(str(identity.to_public()))
        self.ctx = SimpleNamespace(platform="linux/arm64", env="test", root=str(self.repo), owner="fixture",
                                   instance="instance", input=True, bundle="a"*64, tool="sha256:"+"b"*64,
                                   service="", target="", plan="")
        self.enterContext(patch.multiple(instance, PKG=self.pkg, REVISIONS=self.revisions, STATE=self.repo / "state",
                                         RELEASES=self.repo / "releases", PENDING=self.repo / "state/pending.json"))
        self.enterContext(patch.object(instance, "ctx", self.ctx, create=True))
        self.enterContext(patch.object(materials, "CREDENTIAL", self.credential))

    def prepare(self, env="test", suite="SM4GCM", audit_mode="LOCAL"):
        self.ctx.env = env
        self.base = self.work / "environment" / env
        self.base.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.audit_mode = audit_mode
        self.fx.configure(f"mode = 'NEW'; fieldCrypto {{ suite = '{suite}' }}",
                          dict(fixture.INPUT, NACOS_SERVER_ADDR="fixture:8848", AUDIT_MODE=audit_mode), path=self.base / "env.gradle")
        self.fx.cmd("setup", "--env", env, "--env-root", self.base.parent)

    def export(self, services=instance.SERVICES, mode="PUBLIC_KEY", version="1"):
        selected = sorted(services)
        env = self.ctx.env
        requirements = self.pkg / "nacos/requirements.json"
        spec = dict(group=env.upper()+"_GROUP", auditMode=self.audit_mode,
                    imports={s: preflight.profile(s, env)[0] for s in selected})
        enabled = instance.SERVICES | ({"audit"} if self.audit_mode == "CENTRAL" else set())
        if "audit" in selected:
            app = ROOT / preflight.module("audit") / "src/main/resources/application.yml"
            spec["auditDatasource"] = preflight.load_yaml(app.read_text(), "audit")["spring"]["datasource"]
        materials.write(requirements, spec)
        if mode == "PASSPHRASE":
            self.credential.write_text(secrets.token_urlsafe(36))
        credential = self.credential if mode == "PASSPHRASE" else self.recipient
        args = ["java", "-cp", str(LIB / "*"), "com.ingot.env.ProtectedExport", self.fx.root, env,
                self.base.parent, ",".join(selected), AGE, mode, credential, self.source, "fixture", "batch",
                requirements, self.pkg, version, "build"]
        result = subprocess.run(args, capture_output=True, input=b"a"*64 + b"\n", timeout=60, env=self.fx.env)
        self.assertEqual(result.returncode, 0, result.stderr[:250])
        fields = result.stdout.decode().split()
        self.assertEqual(fields[0], "READY")
        info = dict(state="included", mode=mode, configVersion=fields[-1],
                    fieldKeys=sorted(set(selected) & materials.FIELD_SERVICES),
                    sha256=materials.filehash(self.source), file="protected/environment.tar.age")
        return dict(schema=1, phase="P5", environment=env, profile=env, transport="offline",
                    auditMode=self.audit_mode, scope="full" if set(selected) == enabled else "update-" + "-".join(selected),
                    services=[dict(service=s, imageId="sha256:"+materials.key([s, version]),
                                   platform=self.ctx.platform, version=version) for s in selected],
                    components={}, tools=[dict(platform=self.ctx.platform, imageId=self.ctx.tool)],
                    compatibility={s: dict(sourceVersions=["1"]) for s in selected},
                    applicationSha256="a"*64, version=version, buildId="build", customer="fixture", batch="batch",
                    environmentMaterial=info)

    def payload(self, manifest):
        result = subprocess.run([AGE, "decrypt", manifest["environmentMaterial"]["mode"], self.credential],
                                input=self.source.read_bytes(), capture_output=True, check=True)
        with tarfile.open(fileobj=io.BytesIO(result.stdout)) as archive:
            self.assertEqual(len(archive.getnames()), len(set(archive.getnames())))
            return {name: archive.extractfile(name).read() for name in archive.getnames()}

    def seal(self, manifest, payload):
        """模拟解密成功但来源材料有误的包，重算各层摘要，检查更深层约束。"""
        info = manifest["environmentMaterial"]
        record = json.loads(payload["manifest.json"])
        record["files"] = {n: materials.digest(v) for n, v in payload.items() if n != "manifest.json"}
        encoded_files = json.dumps(record["files"], sort_keys=True, indent=2) + "\n"
        record["configVersion"] = info["configVersion"] = materials.digest(encoded_files.encode())
        stream = io.BytesIO()
        with tarfile.open(fileobj=stream, mode="w") as archive:
            for name, data in dict(payload, **{"manifest.json": json.dumps(record).encode()}).items():
                entry = tarfile.TarInfo(name)
                entry.size, entry.mode = len(data), 0o600
                archive.addfile(entry, io.BytesIO(data))
        result = subprocess.run([AGE, "encrypt", "PUBLIC_KEY", self.recipient],
                                input=stream.getvalue(), capture_output=True, check=True)
        self.source.write_bytes(result.stdout)
        info["sha256"] = materials.filehash(self.source)

    def test_audit_full_upgrade_and_partial_scope(self):
        resources = preflight.module("audit") / "src/main/resources"
        shutil.copytree(ROOT / resources, self.fx.root / resources)
        for name in ("docker-compose.yml", "docker-compose.standalone.yml"):
            target = self.pkg / "services" / name
            doc = preflight.load_yaml(target.read_text(), name)
            optional = preflight.load_yaml((fixture.DEPLOY / "audit" / name).read_text(), name)
            doc["services"].update(optional["services"])
            target.write_text(json.dumps(doc))
        self.prepare()
        original = self.export()
        local = instance.candidate(original, None, True)
        materials.write(self.pkg / "manifest.json", dict(original, kind="delivery"))
        direct_baseline = direct_material.collect_release(self.pkg, {}, "docker-compose.yml")["rows"]
        self.prepare(audit_mode="CENTRAL")
        with self.assertRaisesRegex(materials.Invalid, "全量包"):
            instance.candidate(self.export(["iam"]), local, True)
        central = self.export(instance.ORDER)
        self.assertEqual(central["scope"], "full")
        upgraded = instance.candidate(central, local, True)
        self.assertEqual(upgraded["auditMode"], "CENTRAL")
        audit = upgraded["services"]["audit"]
        self.assertEqual(audit["targets"]["audit/mysql"], ["mysql-db", 3306, "ingot_audit"])
        self.assertTrue((self.revisions / audit["config"] / "managed-audit-user").is_file())
        self.assertNotIn("ports", audit["model"])
        materials.write(self.pkg / "manifest.json", dict(central, kind="delivery"))
        for stack in (False, True):
            template = "docker-compose.yml" if stack else "docker-compose.standalone.yml"
            data = direct_material.collect_release(self.pkg, direct_baseline, template)
            args = SimpleNamespace(stack=stack, internal_gateway=stack, root=self.work,
                                   data_dir="/srv/data", virtual_host="")
            for row in data["rows"].values():
                row["image"] = "fixture:1"
            direct = direct_delivery.model_for(args, data, self.ctx.owner, data["rows"])
            self.assertEqual(len(direct["services"]), 8)
            self.assertNotIn("ports", direct["services"]["ingot-audit"])
            self.assertNotIn("AUDIT_DATABASE_PASSWORD", data["values"]["iam"])
            self.assertNotIn("AUDIT_IAM_KEY", data["values"]["file"])
        for service in ("iam", "audit"):
            partial = self.export([service], version="2")
            self.assertEqual(partial["scope"], "update-" + service)
            result = instance.candidate(partial, upgraded, True)
            for other in set(instance.ORDER) - {service}:
                self.assertEqual(result["services"][other], upgraded["services"][other])
        self.prepare(audit_mode="OFF")
        with self.assertRaisesRegex(materials.Invalid, "全量包"):
            instance.candidate(self.export(["iam"]), upgraded, True)
        off = instance.candidate(self.export(), upgraded, True)
        self.assertEqual(off["auditMode"], "OFF")
        self.assertEqual(set(off["services"]), instance.SERVICES)
        self.prepare(audit_mode="CENTRAL")
        again = instance.candidate(self.export(instance.ORDER), off, True)
        self.assertEqual(again["services"]["audit"]["inputs"], audit["inputs"])

    def test_full_and_update(self):
        self.prepare()
        m = self.export()
        with patch.object(instance, "CHECK_DATA", self.work / "check"):
            preview = instance.candidate(m, None, False)
            self.assertFalse(list(self.revisions.iterdir()))
            self.assertFalse(list(instance.CHECK_DATA.rglob("field-keys")))
        initial = instance.candidate(m, None, True)
        self.assertEqual(initial, preview)
        self.assertEqual(initial, instance.candidate(m, None, True))
        self.assertEqual(len(list(self.revisions.iterdir())), 1)
        for s, row in initial["services"].items():
            if s not in materials.FIELD_SERVICES:
                self.assertFalse(instance.field_mounts(row))
                continue
            name = materials.field_name(s)
            source = self.revisions / row["fieldRevision"] / name
            self.assertTrue(source.read_bytes() == (self.base / name).read_bytes())
            self.assertEqual(source.stat().st_mode & 0o777, 0o600)
            self.assertEqual(instance.field_mounts(row)[0]["source"], str(source))
            self.assertTrue(instance.field_mounts(row)[0]["read_only"])
            ring = materials.read(source)
            for secret in (ring["indexKey"], ring["keys"]["d1"]["key"]):
                self.assertFalse(secret in json.dumps([m, initial]) or secret.encode() in self.source.read_bytes())
        for s in ("iam", "member", "gateway"):
            update = self.export([s], version="2")
            self.assertEqual({n for n in self.payload(update) if n.startswith("field-keys/")},
                             {materials.field_name(s)} if s in materials.FIELD_SERVICES else set())
            changed = instance.candidate(update, initial, True)
            for other in instance.SERVICES - {s}:
                self.assertEqual(changed["services"][other], initial["services"][other])

    def test_prod_passphrase(self):
        self.prepare("prod", "AES256GCM")
        m = self.export(mode="PASSPHRASE")
        installed = instance.candidate(m, None, True)
        ring = self.revisions / installed["services"]["iam"]["fieldRevision"] / "field-keys/iam.json"
        self.assertEqual(materials.read(ring)["keys"]["d1"]["suite"], "AES256GCM")
        self.credential.write_text("wrong")
        with self.assertRaisesRegex(materials.Invalid, "认证失败"):
            instance.candidate(m, None, True)

    def test_invalid_materials_fail_before_install(self):
        self.prepare()
        initial = instance.candidate(self.export(), None, True)
        before = instance.cfg_files(self.revisions)
        m = self.export(["iam"])
        data = self.payload(m)
        name = materials.field_name("iam")
        ring = json.loads(data[name])
        other = materials.read(self.base / materials.field_name("member"))
        def reject(payload):
            self.seal(m, payload)
            with self.assertRaises(materials.Invalid):
                instance.candidate(m, initial, True)
            self.assertTrue(before == instance.cfg_files(self.revisions))
        reject({k: v for k, v in data.items() if k != name})
        reject({**data, "field-keys/member.json": json.dumps(other).encode()})
        reject({**data, "manifest.json": json.dumps(dict(json.loads(data["manifest.json"]), instance="wrong")).encode()})
        for change in (dict(domain="member"), dict(scope="test:other"), dict(indexId="i2"),
                       dict(indexKey=encoded(32)), dict(keys={"d1": dict(suite="SM4GCM", key=encoded(16))}),
                       dict(keys=dict(ring["keys"], d2=other["keys"]["d1"])),
                       dict(keys=dict(ring["keys"], d2=dict(suite="AES256GCM", key=ring["indexKey"])))):
            reject({**data, name: json.dumps(dict(ring, **change)).encode()})
        self.seal(m, data)
        with self.assertRaises(materials.Invalid):
            instance.candidate(dict(m, batch="another"), initial, True)
        self.source.write_bytes(self.source.read_bytes()[:-16])
        m["environmentMaterial"]["sha256"] = materials.filehash(self.source)
        with self.assertRaisesRegex(materials.Invalid, "认证失败"):
            instance.candidate(m, initial, True)
        self.assertTrue(before == instance.cfg_files(self.revisions))

    def test_upgrade_reuse_and_rollback(self):
        self.prepare()
        initial = instance.candidate(self.export(), None, True)
        initial.update(id="deploy-"+"1"*24, external={})
        m = self.export(["iam"], version="2")
        payload = self.payload(m)
        name = materials.field_name("iam")
        ring = json.loads(payload[name])
        ring["keys"]["d2"] = dict(suite="AES256GCM", key=encoded(32))
        ring["active"] = "d2"
        self.seal(m, {**payload, name: json.dumps(ring).encode()})
        # 同一镜像仅换钥也必须触发容器替换。
        keys_only = dict(m, services=[initial["services"]["iam"]["image"]])
        rekeyed = instance.candidate(keys_only, initial, True)
        self.assertNotEqual(initial["services"]["iam"]["signature"], rekeyed["services"]["iam"]["signature"])
        upgraded = instance.candidate(m, initial, True)
        active = instance.begin(upgraded, initial, ["iam"], {}, "upgrade", "plan", self.ctx.bundle)
        upgraded["external"] = {}
        changed = upgraded["services"]["iam"]
        self.assertIn("field/data/d2", changed["historical"])
        self.assertNotEqual(initial["services"]["iam"]["signature"], changed["signature"])
        self.seal(m, payload)
        with self.assertRaisesRegex(materials.Invalid, "历史密钥"):
            instance.candidate(m, upgraded, True)
        self.ctx.input = False
        ordinary = dict(m, environmentMaterial=dict(state="external"))
        reused = instance.candidate(ordinary, upgraded, True)["services"]["iam"]
        self.assertEqual(reused["fieldRevision"], changed["fieldRevision"])
        self.assertEqual(reused["signature"], changed["signature"])
        # 跑计划预览和应用分支，仅替换 Docker 主机、独立制品与审批接口。
        self.ctx.service = "iam"
        active["changed"] = ["iam"]
        with patch.object(instance, "observe", return_value={}), patch.object(instance, "drift"), \
             patch.object(instance, "verify"), patch.object(instance, "authorize"), \
             patch.object(instance, "history", return_value=[initial]), patch.object(instance, "record", return_value=initial), \
             patch.object(instance, "proceed", side_effect=lambda a: materials.read(instance.RELEASES / a["id"] / "record.json")):
            for baseline, pending in ((upgraded, None), (initial, active)):
                self.ctx.plan, self.ctx.service = "", "iam"
                plan = instance.rollback(baseline, pending)
                self.ctx.plan, self.ctx.service = plan["plan"], ""
                restored = instance.rollback(baseline, pending)["services"]["iam"]
                self.assertEqual(restored["image"]["version"], "1")
                self.assertEqual(restored["fieldRevision"], changed["fieldRevision"])
                self.assertEqual(instance.field_mounts(restored), instance.field_mounts(changed))
                self.assertIn("field/data/d2", restored["historical"])
        self.assertNotIn("field/data/d2", initial["services"]["iam"]["historical"])
        path = self.revisions / changed["fieldRevision"] / name
        path.chmod(0o644)
        with self.assertRaises(materials.Invalid):
            instance.candidate(ordinary, upgraded, True)
        path.chmod(0o600)
        path.unlink()
        with self.assertRaises(materials.Invalid):
            instance.candidate(ordinary, upgraded, True)

    def test_external_takeover_requires_matching_live_mount(self):
        self.prepare()
        protected = self.export()
        ordinary = dict(protected, environmentMaterial=dict(state="external"))
        with patch.object(materials, "EXTERNAL", self.base):
            external = instance.candidate(ordinary, None, True)
            self.assertFalse(list(self.revisions.rglob("field-keys")))
            with patch.object(instance, "host", return_value="different"), self.assertRaises(materials.Invalid):
                instance.candidate(protected, external, True)
            with patch.object(instance, "host", return_value="matched") as host:
                managed = instance.candidate(protected, external, True)
                self.assertEqual(host.call_count, 2)
            next_install = instance.candidate(ordinary, managed, True)
            for service in materials.FIELD_SERVICES:
                self.assertEqual(instance.field_mounts(next_install["services"][service]),
                                 instance.field_mounts(managed["services"][service]))
