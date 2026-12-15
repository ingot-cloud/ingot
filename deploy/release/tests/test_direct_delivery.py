"""独立入口与包内工具共用的交付约束，全部使用临时合成材料。"""
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import test_field_delivery as fixture
import direct_delivery as direct
import direct_material
import materials


class DirectDeployment(unittest.TestCase):
    def test_secret_needs_registered_id_and_content_and_uses_stdin(self):
        owner, raw = "a" * 64, "private-fixture"
        digest = direct.sha(raw.encode())
        name = direct.secret_name(owner, "iam", digest)
        row = dict(secret=name, inputs={"field-keys/iam.json": digest})
        created = {}

        def query(*args, source=None):
            self.assertNotIn(raw, " ".join(args))
            if args[1] == "ls":
                return name if created else ""
            if args[1] == "create":
                self.assertEqual((args[-2:], source), ((name, "-"), raw))
                labels = dict(item.split("=", 1) for item in args if "=" in item)
                created.update(ID="original", Spec=dict(Labels=labels))
                return created["ID"]
            self.assertEqual(args[1], "inspect")
            return json.dumps(created)

        with patch.object(direct.swarm, "query", query):
            direct.ensure_secret(owner, "iam", row, raw, False)
            self.assertFalse(created)
            direct.ensure_secret(owner, "iam", row, raw, True)
            direct.ensure_secret(owner, "iam", row, raw, True)
            self.assertEqual(row["secretId"], "original")
            for secret in (dict(created, ID="other"), dict(created, Spec=dict(Labels={})), {}):
                created = secret
                with self.assertRaises(direct.Problem):
                    direct.ensure_secret(owner, "iam", row, raw, True)

    def test_image_identity(self):
        image = dict(imageId="sha256:" + "a"*64, reference="registry/project:v1",
                     repoDigest="registry/project@sha256:" + "b"*64)
        self.assertEqual(direct.image_ref(image, "offline"), image["imageId"])
        self.assertEqual(direct.image_ref(image, "online"), image["repoDigest"])
        with self.assertRaises(direct.Problem):
            direct.image_ref(dict(image, repoDigest=image["reference"]), "online")

    def test_private_files_refuse_replacement_and_link(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            path = root / "field-keys" / ("a" * 64) / "iam.json"
            direct.immutable(root, path, b"test")
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            self.assertEqual(path.parent.stat().st_mode & 0o777, 0o700)
            with self.assertRaises(direct.Problem):
                direct.immutable(root, path, b"change")
            path.with_suffix(".link").symlink_to(path)
            with self.assertRaises(direct.Problem):
                direct.immutable(root, path.with_suffix(".link"), b"test")

    def test_swarm_rollback_preserves_current_secret_and_updates_stack_image(self):
        row = dict(image="test:2", previous="test:1", revision="r", secretId="current")
        state = dict(engine="local", stack=True, services={"iam": row}, owner="fixture")
        args = SimpleNamespace(engine="local", stack=True, service="iam", command="rollback")
        with patch.object(direct, "live_swarm"), patch.object(direct, "save"), \
                patch.object(direct.swarm, "network"), patch.object(direct.swarm, "check_capacity"), \
                patch.object(direct.swarm, "wait_ready"), patch.object(direct.swarm, "current_demand"), \
                patch.object(direct.swarm, "query", return_value="{}") as query:
            direct.maintain(args, state, None)
        self.assertEqual(state["services"]["iam"]["secretId"], "current")
        self.assertIn("com.docker.stack.image=test:1", query.call_args.args)
        self.assertNotIn("pending", state)


@unittest.skipUnless(fixture.AGE and fixture.LIB.is_dir() and fixture.x25519, "需要 ingot-age、pyrage 和环境 CLI")
class ProtectedDirect(unittest.TestCase):
    def setUp(self):
        self.fx = fixture.FieldDelivery()
        self.addCleanup(self.fx.doCleanups)
        self.fx.setUp()

    def read(self, manifest, old, stack=True):
        materials.write(self.fx.pkg / "manifest.json", dict(manifest, kind="delivery"))
        template = "docker-compose.yml" if stack else "docker-compose.standalone.yml"
        return direct_material.collect_release(self.fx.pkg, old, template)

    def test_prod_passphrase_scoped_mounts_and_public_state(self):
        self.fx.prepare("prod")
        manifest = self.fx.export(mode="PASSPHRASE")
        for stack in (False, True):
            args = SimpleNamespace(stack=stack, internal_gateway=stack, root=self.fx.work,
                                   data_dir="/srv/data", virtual_host="")
            data = self.read(manifest, {}, stack)
            rows = data["rows"]
            for row in rows.values():
                row["image"] = "test:1"
            model = direct.model_for(args, data, "a"*64, rows)
            self.assertEqual(len(model.get("secrets", {})), 2 if stack else 0)
            for name, row in rows.items():
                svc = model["services"]["ingot-" + name]
                if name not in direct.DOMAINS:
                    self.assertNotIn("secrets", svc)
                    self.assertNotIn(direct.MOUNT, json.dumps(svc))
                    continue
                ring = json.loads(data["fields"][name])
                self.assertNotIn(ring["indexKey"], json.dumps([model, rows]))
                self.assertNotIn(ring["keys"]["d1"]["key"], json.dumps([model, rows]))
                if stack:
                    self.assertEqual(len(svc["volumes"]), 1)
                    self.assertEqual(svc["secrets"], [dict(source=row["secret"], target=direct.MOUNT, mode=0o400)])
                else:
                    mount = svc["volumes"][-1]
                    self.assertTrue(mount["read_only"])
                    self.assertEqual(mount["target"], direct.MOUNT)
                    self.assertTrue(mount["source"].endswith("/" + name + ".json"))

    def test_partial_rotation_requires_staging_and_history(self):
        self.fx.prepare()
        old = self.read(self.fx.export(), {})["rows"]
        m = self.fx.export(["iam"], version="2")
        payload = self.fx.payload(m)
        key = "field-keys/iam.json"
        ring = json.loads(payload[key])
        ring["keys"]["d2"] = dict(suite="AES256GCM", key=fixture.encoded(32))

        def apply(active, baseline):
            payload[key] = json.dumps(dict(ring, active=active)).encode()
            self.fx.seal(m, payload)
            return self.read(m, baseline)

        with self.assertRaisesRegex(materials.Invalid, "预装"):
            apply("d2", old)
        staged = apply("d1", old)
        self.assertEqual(set(staged["fields"]), {"iam"})
        current = {**old, **staged["rows"]}
        active = apply("d2", current)
        self.assertEqual(active["rows"]["iam"]["active"], "d2")
        del ring["keys"]["d1"]
        with self.assertRaises(materials.Invalid):
            apply("d2", {**old, **active["rows"]})


if __name__ == "__main__":
    unittest.main()
