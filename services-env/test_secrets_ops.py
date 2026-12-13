"""通过临时站点和独立签名身份验证受管向导，无真实业务流量。"""
from contextlib import redirect_stdout
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

from cryptography.hazmat.primitives.asymmetric import ec, rsa
from cryptography.hazmat.primitives.serialization import Encoding, PrivateFormat, NoEncryption

import lifecycle as control
from lifecycle_delivery import renew_manifest, sign_manifest, trusted
import secrets_ops as ops
from test_lifecycle import IMAGE, site_fixture


class StationTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        self.site, self.keys, self.home, self.pin = site_fixture(self.root)
        self.exchange, self.node = self.root / "exchange", self.root / "gateway"
        self.exchange.mkdir()
        self.node.mkdir()
        self.env = dict(INGOT_SECRETS_HOME=str(self.home), INGOT_SECRETS_CHECKPOINT=str(self.pin),
                        INGOT_SIGNING_KEY=str(self.root / "operator.key"))
        for actor, key in self.keys.items():
            path = self.root / (actor + ".key")
            path.write_bytes(key.private_bytes(Encoding.Raw, PrivateFormat.Raw, NoEncryption()))
            path.chmod(0o600)
        context = patch.dict(os.environ, self.env)
        context.start()
        self.addCleanup(context.stop)
        output = redirect_stdout(io.StringIO())
        output.__enter__()
        self.addCleanup(output.__exit__, None, None, None)

    def setup_site(self, second=False):
        inputs = [str(self.exchange), str(self.node), IMAGE]
        if second:
            self.site["deploy"]["worker"] = dict(name="worker", images={
                IMAGE: ["policy-v1", "jwt/RS256", "ledger/AES256GCM-1"]})
            control.atomic(self.home / "site.json", self.site)
            self.other = self.root / "worker"
            self.other.mkdir()
            inputs.extend([str(self.other), IMAGE])
        control.execute(self.home, self.pin, "test", "bootstrap", {})
        self.station = ops.Station("test")
        with patch("builtins.input", side_effect=inputs + ["configure test"]):
            self.station.configure()

    def start(self, action="rotate", answer="rotate test"):
        values = ["hmac-bff", "work-1", "v2", ""] if action == "rotate" else ["jwt", "first", "work-2"]
        with patch("builtins.input", side_effect=values + [answer]):
            self.station.start(action)

    def ack(self, node, signer=None, answer="ack test"):
        with patch.dict(os.environ, dict(INGOT_TRUST_ANCHOR=self.site["anchor"], INGOT_TRUST_SCOPE="test:sim",
                                         INGOT_SECRETS_NODE=node, INGOT_SECRETS_EXCHANGE=str(self.exchange),
                                         INGOT_SIGNING_KEY=str(self.root / ((signer or node) + ".key")))), \
                patch("builtins.input", side_effect=["ref-1", answer]):
            ops.acknowledge("test")

    def state(self):
        return self.station.state()[1]

    def record(self):
        record, = self.state()["operations"].values()
        return record

    def test_confirm_and_independent_receipts(self):
        self.setup_site()
        before = (self.pin / "latest.json").read_bytes()
        self.start(answer="cancel")
        self.station.summary()
        self.assertEqual(before, (self.pin / "latest.json").read_bytes())
        self.start()
        self.assertEqual("prepare", self.record()["phase"])
        self.assertEqual("v1", self.state()["rules"]["hmac-bff"]["active"])
        with self.assertRaises(SystemExit):
            self.ack("auth1", signer="operator")
        self.ack("auth1", answer="cancel")
        self.assertFalse(list(self.exchange.glob("*.receipt.json")))
        self.ack("auth1")
        self.station.sync()
        self.station.sync()
        self.assertEqual(["resource"], control.required(self.site, self.record()))
        self.ack("resource")
        with patch("builtins.input", side_effect=[self.record()["plan"]["id"], "sync test"]):
            self.station.history()
        self.assertEqual("confirm", self.record()["phase"])
        self.assertEqual("v2", self.state()["rules"]["hmac-bff"]["active"])
        self.ack("resource")
        self.ack("auth1")
        self.station.sync()
        self.station.sync()
        self.assertEqual("complete", self.record()["phase"])
        self.assertEqual(1, self.state()["revision"])
        self.assertFalse(list(self.exchange.glob("*.order.json")))

    def test_stale_and_invalid_receipts(self):
        self.setup_site()
        self.start()
        self.ack("auth1")
        receipt, = self.exchange.glob("*.receipt.json")
        original = json.loads(receipt.read_bytes())
        body = control.verify(self.site["keys"]["auth1"], original["signed"])
        expired = dict(body, time=body["time"] - control.LEASE)
        for key, proof in [("operator", body), ("auth1", expired), ("auth1", dict(body, revision=10)),
                           ("auth1", dict(body, checks=["business"]))]:
            control.atomic(receipt, dict(actor="auth1", signed=control.signed(self.keys[key], proof)))
            with self.assertRaises(ValueError):
                self.station.sync()
            self.assertIn("auth1", control.required(self.site, self.record()))
        self.ack("auth1")
        self.station.sync()
        self.assertNotIn("auth1", control.required(self.site, self.record()))

    def test_partial_delivery_and_incompatible_image(self):
        self.setup_site(second=True)
        self.node.rmdir()
        with self.assertRaises(ValueError):
            self.start("revoke", "revoke test")
        self.assertEqual("confirm", self.record()["phase"])
        def delivered(target):
            payload = json.loads((target / "policy.json").read_bytes())
            return control.verify(self.site["anchor"], payload)["rules"]["jwt"]["blocked"]
        self.assertEqual(["first"], delivered(self.other))
        self.node.mkdir()
        config = ops.read(self.station.settings)
        config["targets"]["gateway"]["image"] = IMAGE.replace("a" * 64, "b" * 64)
        control.atomic(self.station.settings, config)
        with self.assertRaises(ValueError):
            self.station.sync()
        self.assertEqual(["first"], delivered(self.node))
        self.assertFalse((self.home / "overlay-gateway.json").exists())
        self.assertTrue((self.home / "overlay-worker.json").exists())

    def test_incompatible_image_blocks_activation(self):
        self.site["deploy"]["auth1"] = dict(name="auth", images={IMAGE: ["policy-v1", "jwt/RS256",
            "index/HMAC-SHA256", "ledger/AES256GCM-1", "external-db/issuer",
            *[name + "/HS256-v1" for name in self.site["rules"] if name.startswith("hmac-")]]})
        auth = self.root / "auth1"
        auth.mkdir()
        control.atomic(self.home / "site.json", self.site)
        control.execute(self.home, self.pin, "test", "bootstrap", {})
        self.station = ops.Station("test")
        inputs = [str(self.exchange), str(auth), IMAGE, str(self.node), IMAGE, "configure test"]
        with patch("builtins.input", side_effect=inputs):
            self.station.configure()
        with self.assertRaises(ValueError):
            self.start()
        self.ack("auth1")
        self.ack("resource")
        with self.assertRaises(ValueError):
            self.station.sync()
        self.assertEqual("prepare", self.record()["phase"])
        self.assertEqual(0, self.state()["revision"])

    def test_scope_checkpoint_acl_and_planned(self):
        self.setup_site()
        with self.assertRaises(ValueError):
            ops.Station("prod")
        with patch.dict(os.environ, {"INGOT_EXPECTED_INSTANCE": "different"}):
            with self.assertRaises(ValueError):
                ops.Station("test")
        with patch.dict(os.environ, {"INGOT_SIGNING_KEY": str(self.root / "auth1.key")}):
            with self.assertRaises(ValueError):
                self.start()
        plan = dict(scope=self.site["scope"], actor="operator", id="op", action="revoke", purpose="jwt",
                    revision=0, suite="RS256", old="first", evidence="work", expires=ops.now() + 600)
        self.station.execute("plan", actor="operator", signed=control.signed(self.keys["operator"], plan))
        self.station.sync()
        self.assertEqual("planned", self.record()["phase"])
        with patch("builtins.input", side_effect=["op", "revoke test"]):
            self.station.history()
        self.assertEqual("confirm", self.record()["phase"])
        control.atomic(self.pin / "latest.json", {})
        with self.assertRaises(KeyError):
            self.station.sync()

    def test_offline_renewal_only(self):
        self.setup_site()
        root = ec.generate_private_key(ec.SECP256R1())
        encoded = control.b64(root.private_bytes(Encoding.DER, PrivateFormat.PKCS8, NoEncryption()))
        pairs = {"k1": {"suite": "RSA_AES256GCM", "public-key": control.public(
            rsa.generate_private_key(public_exponent=65537, key_size=2048))}}
        start = int(time.time())
        policy = self.home / "policy.json"
        checkpoint = self.pin / "latest.json"
        previous = dict(scope=self.site["scope"], generation=1, issued=start, expires=start+14*control.DAY,
                        active="k1", roots=[control.public(root)])
        valid = trusted(self.site, ops.read(policy), ops.read(checkpoint), start)
        wire, state = sign_manifest(valid, pairs, [encoded], previous, start, {})
        record, roots = self.root / "record", self.root / "roots"
        control.atomic(record, dict(state, manifest=wire))
        control.atomic(roots, [encoded])
        config = dict(site=self.home / "site.json", operation="manifest", record=record, roots=roots,
                      policy=policy, checkpoint=checkpoint, clients={}, pairs=pairs)
        with self.assertRaises(ValueError):
            renew_manifest(config, "test", True)
        config["autoRenew"] = True
        self.assertIsNone(renew_manifest(config, "test", True))
        with patch("time.time", return_value=start + 14*control.DAY):
            with self.assertRaises(ValueError):
                renew_manifest(config, "test", True)
            self.station.execute("publish")
            with self.assertRaises(ValueError):
                renew_manifest(dict(config, pairs={"k2": pairs["k1"]}), "test", True)
            with self.assertRaises(ValueError):
                renew_manifest(config, "prod", True)
            renewed = renew_manifest(config, "test", True)
            self.assertEqual(3, renewed["generation"])
            self.assertEqual(previous["roots"], renewed["roots"])
            self.assertIsNone(renew_manifest(config, "test", True))

    def test_cli_no_credentials_on_output(self):
        self.setup_site()
        args = [sys.executable, "-B", ops.__file__, "summary", "--env", "test"]
        result = subprocess.run(args, text=True, capture_output=True, timeout=10)
        self.assertEqual(0, result.returncode)
        self.assertIn("test:sim", result.stdout)
        self.assertNotIn(str(self.home), result.stdout)
        self.assertNotIn(self.site["anchor"], result.stdout)
        result = subprocess.run(args, env={}, text=True, capture_output=True, timeout=10)
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn("Traceback", result.stderr)


if __name__ == "__main__":
    unittest.main()
