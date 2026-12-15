"""隔离签发、投递、换根、回退与套件准入。只在临时目录创建测试身份。"""
import concurrent.futures
import json
from pathlib import Path
import secrets
import tempfile
import unittest
from unittest.mock import patch

from cryptography.hazmat.primitives.asymmetric import ec, rsa
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.serialization import Encoding, PrivateFormat, NoEncryption

import lifecycle as control
from lifecycle_delivery import deliver, project, sign_manifest, trusted
from preflight import manifest_issues

DAY = control.DAY
START = 1800000000
NODES = ["auth1", "auth2", "gateway", "resource", "worker"]
CALLERS = ["bff", "gateway", "iam", "member", "security", "auth-mutation", "iam-mutation"]
IMAGE = "local/ingot@sha256:" + "a" * 64


def site_fixture(folder):
    home, checkpoint = folder / "issuer", folder / "checkpoint"
    home.mkdir()
    checkpoint.mkdir()
    persons = ["operator", "review", "iam", "bff", "member", "issuer", *NODES]
    keys = {name: control.Ed25519PrivateKey.generate() for name in persons}
    key = control.Ed25519PrivateKey.generate()
    rules = {"jwt": dict(active="first", suite="RS256", nodes=NODES),
             "ledger": dict(active="legacy", suite="AES256GCM-1", nodes=["auth1", "auth2", "worker"]),
             "field-iam": dict(active="d1", suite="AES256GCM", nodes=["iam"]),
             "fieldindex-iam": dict(active="i1", suite="HMAC-SHA256", nodes=["iam"]),
             "index": dict(active="idx", suite="HMAC-SHA256", nodes=["auth1", "auth2"]),
             "external-db": dict(active="one", suite="issuer", nodes=["issuer", "auth1"]),
             "h2": dict(active="k1", suite="RSA_AES256GCM", nodes=["bff", "iam", "member"], generation=1)}
    for caller in CALLERS:
        rules["hmac-" + caller] = dict(active="v1", suite="HS256-v1", nodes=["auth1", "resource"])
    site = dict(scope="test:sim", instance="sim", operators=["operator"], reviewers=["review"],
                keys={k: control.public(v) for k, v in keys.items()}, anchor=control.public(key),
                batchMax=50, rules=rules, deploy={"gateway": {"name": "ingot-gateway", "images": {
                    IMAGE: ["policy-v1", "jwt/RS256"], IMAGE.replace("a" * 64, "b" * 64): []}}})
    control.atomic(home / "site.json", site)
    path = home / "policy.key"
    path.write_bytes(key.private_bytes(Encoding.Raw, PrivateFormat.Raw, NoEncryption()))
    path.chmod(0o600)
    return site, keys, home, checkpoint


class LifecycleTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.folder = Path(temp.name)
        self.site, self.keys, self.home, self.pin = site_fixture(self.folder)
        self.now = START
        self.run_op("bootstrap")

    def run_op(self, command, **request):
        return control.execute(self.home, self.pin, "test", command, request, self.now)

    def copies(self):
        return json.loads((self.home / "policy.json").read_bytes()), json.loads((self.pin / "latest.json").read_bytes())

    def policy(self):
        return trusted(self.site, *self.copies(), self.now)

    def request(self, action, purpose, old, **fields):
        rule = self.policy()["rules"][purpose]
        plan = dict(scope=self.site["scope"], actor="operator", action=action, id=secrets.token_hex(6),
                    purpose=purpose, old=old, revision=self.policy()["revision"], expires=self.now+90*DAY,
                    evidence="record", suite=rule["used"].get(old, rule["suite"]))
        plan.update(fields)
        request = {"actor": "operator", "signed": control.signed(self.keys["operator"], plan)}
        if action in control.REVIEW:
            request["review"] = {"actor": "review", "signed": control.signed(self.keys["review"], plan)}
        return plan, request

    def start(self, action, purpose, old, **fields):
        body, request = self.request(action, purpose, old, **fields)
        self.run_op("plan", **request)
        self.run_op({"destroy": "retire", "reset": "restore"}.get(action, action), id=body["id"])
        return body

    def proof(self, body, node, checks=None):
        status = self.run_op("status")
        phase = status["operations"][body["id"]]["phase"]
        if checks is None:
            checks = ["preinstalled", "readable", "business", "rejected", "online-zero", "backup-zero",
                      "pending-zero", "audit-clear", "corrupt-zero", "issuer", "old-disabled",
                      "sessions-closed", "impact", "checkpoint", "incarnation"]
        proof = dict(actor=node, plan=control.digest(body), phase=phase, time=self.now, ref="result",
                     revision=status["revision"], checks=checks)
        signed = dict(actor=node, signed=control.signed(self.keys[node], proof))
        if checks == ["isolated"]:
            signed.update(witness="review", signed=control.signed(self.keys["review"], proof))
        return signed

    def advance(self, body, nodes=None):
        nodes = self.site["rules"][body["purpose"]]["nodes"] if nodes is None else nodes
        return self.run_op("resume", id=body["id"], receipts=[self.proof(body, n) for n in nodes])["operations"][body["id"]]

    def test_field_suite_rotation_and_fixed_index(self):
        for purpose, old, suite in (("field-iam", "d1", "ECB"), ("fieldindex-iam", "i1", "HMAC-SHA256")):
            with self.assertRaises(ValueError):
                self.start("rotate", purpose, old, new="d2", suite=suite)
        body = self.start("rotate", "field-iam", "d1", new="d2", suite="SM4GCM")
        self.advance(body)
        self.assertEqual("complete", self.advance(body)["phase"])
        rule = self.policy()["rules"]["field-iam"]
        self.assertEqual("d2", rule["active"])
        self.assertEqual({"d1": "AES256GCM", "d2": "SM4GCM"}, rule["used"])

    def test_platform_jwt_approval_requires_commit(self):
        ticket = "8482f0ae-c58d-442a-9f71-a9a9be5f98d0"
        body = self.start("rotate", "jwt", "first", new="second", evidence=ticket)
        self.assertEqual([], self.policy()["jwtApprovals"])
        self.advance(body)
        self.assertEqual([dict(requestId=ticket, action="rotate", kid="first", targetKid="second",
                               expires=body["expires"], instance="sim")], self.policy()["jwtApprovals"])
        self.advance(body)
        self.assertEqual([], self.policy()["jwtApprovals"])
        self.start("revoke", "jwt", "second", evidence=ticket)
        self.assertIsNone(self.policy()["jwtApprovals"][0]["targetKid"])
        self.assertIn("second", self.policy()["rules"]["jwt"]["blocked"])

    def test_partial_failure_stale_receipts_and_rollback(self):
        before = self.copies()
        body = self.start("rotate", "jwt", "first", new="second")
        self.assertEqual(["worker"], self.advance(body, NODES[:-1])["missing"])
        self.assertEqual("first", self.policy()["rules"]["jwt"]["active"])
        stale = self.proof(body, "worker")
        self.now += 60
        with self.assertRaises(ValueError):
            self.run_op("resume", id=body["id"], receipts=[stale])
        self.run_op("publish")
        self.advance(body, ["worker"])
        self.assertEqual("second", self.policy()["rules"]["jwt"]["active"])
        self.assertEqual("complete", self.advance(body)["phase"])
        bad = self.start("revoke", "jwt", "first")
        self.assertEqual(["worker"], self.advance(bad, NODES[:-1])["missing"])
        isolate = self.proof(bad, "worker", ["isolated"])
        self.run_op("resume", id=bad["id"], receipts=[isolate])
        self.assertEqual("unknown", self.run_op("status")["externalJwks"])
        with self.assertRaises(ValueError):
            trusted(self.site, before[0], self.copies()[1], self.now)
        folder = self.folder / "public"
        folder.mkdir()
        overlay = project(self.site, *self.copies(), "gateway", IMAGE, folder, self.now)
        self.assertTrue(overlay["services"]["ingot-gateway"]["volumes"][0]["read_only"])
        self.assertNotIn("policy.key", json.dumps(overlay))
        with self.assertRaises(ValueError):
            project(self.site, *self.copies(), "gateway", IMAGE.replace("a"*64, "b"*64), folder, self.now)
        with self.assertRaises(ValueError):
            project(self.site, *before, "gateway", IMAGE, folder, START)
        self.assertIn("first", self.policy()["rules"]["jwt"]["blocked"])

    def test_competing_signed_plans_and_emergency(self):
        def submit(ticket):
            try:
                self.run_op("plan", **ticket[1])
                return ticket
            except ValueError:
                return None
        plans = [self.request("rotate", "ledger", "legacy", new=new, limit=10) for new in ["blue", "green"]]
        with concurrent.futures.ThreadPoolExecutor(2) as pool:
            results = list(filter(None, pool.map(submit, plans)))
        self.assertEqual(1, len(results))
        plan, auth = results[0]
        self.run_op("plan", **auth)
        self.run_op("rotate", id=plan["id"])
        self.start("revoke", "ledger", "legacy")
        with self.assertRaises(ValueError):
            self.run_op("resume", id=plan["id"])
        with self.assertRaises(ValueError):
            control.execute(self.home, self.pin, "prod", "status", {}, START)
        with self.assertRaises(ValueError):
            self.start("rotate", "index", "idx", new="forbidden")
        with self.assertRaises(ValueError):
            self.start("rotate", "hmac-iam", "v1", new="n", suite="HS256-v2", until=START)
        with self.assertRaises(ValueError):
            self.start("rotate", "jwt", "first", new="second", suite="HS256-v2")

    def test_retirement_requires_backup_online_pending_and_two_operators(self):
        for limit in (0, 51, True):
            with self.assertRaises(ValueError):
                self.start("rotate", "ledger", "legacy", new="two", limit=limit)
        body = self.start("rotate", "ledger", "legacy", new="two", limit=50)
        self.advance(body)
        self.advance(body)
        retired = self.start("retire", "ledger", "legacy")
        for absent in ["online-zero", "pending-zero", "backup-zero", "corrupt-zero", "audit-clear"]:
            checks = {"preinstalled", "readable", "online-zero", "pending-zero", "backup-zero", "corrupt-zero", "audit-clear"}
            with self.assertRaises(ValueError):
                self.run_op("resume", id=retired["id"], receipts=[self.proof(retired, "auth1", sorted(checks - {absent}))])
        self.advance(retired)
        self.advance(retired)
        _, invalid = self.request("destroy", "ledger", "legacy")
        invalid["review"]["actor"] = "operator"
        with self.assertRaises(ValueError):
            self.run_op("plan", **invalid)
        destroy = self.start("destroy", "ledger", "legacy")
        self.advance(destroy)
        self.advance(destroy)
        self.assertEqual(["legacy"], self.policy()["rules"]["ledger"]["destroyed"])
        with self.assertRaises(ValueError):
            self.start("rotate", "ledger", "two", new="legacy", limit=1)
        for action in ["reset", "restore"]:
            body = self.start(action, "index", "idx", targetInstance="sim-recovered")
            self.advance(body)
            self.advance(body)

    def test_blocked_active_cannot_prevent_delivery_or_renew_from_old_backup(self):
        earlier = self.copies()
        folder = self.folder / "mounted"
        folder.mkdir()
        self.start("revoke", "hmac-iam", "v1")
        deliver(self.site, *self.copies(), "gateway", folder, self.now)
        policy = control.verify(self.site["anchor"], json.loads((folder / "policy.json").read_bytes()))
        self.assertEqual(["v1"], policy["rules"]["hmac-iam"]["blocked"])
        with self.assertRaises(ValueError):
            deliver(self.site, *earlier, "gateway", folder, self.now)
        state = control.verify(self.site["anchor"], self.copies()[1])["state"]
        (self.home / ("state-" + state + ".json")).unlink()
        with self.assertRaises(FileNotFoundError):
            self.run_op("publish")
        with self.assertRaises(ValueError):
            self.run_op("bootstrap")

    def test_issuer_proof_and_key_separation(self):
        body = self.start("rotate", "external-db", "one", new="two")
        self.advance(body)
        with self.assertRaises(ValueError):
            self.run_op("resume", id=body["id"], receipts=[self.proof(body, "issuer", ["business"])])
        self.assertEqual("complete", self.advance(body)["phase"])
        for path in self.home.glob("*.json"):
            self.assertNotIn(control.b64((self.home / "policy.key").read_bytes()), path.read_text())

    def test_suite_registration_in_test_only(self):
        alternate = "AES128GCM-test-2"
        body, request = self.request("rotate", "ledger", "legacy", new="two", suite=alternate, limit=2)
        with self.assertRaises(ValueError):
            self.run_op("plan", **request)
        state = control.initial(self.site, control.SUITES)
        test_only = dict(control.SUITES, ledger=control.SUITES["ledger"] | {alternate})
        control.transition(self.site, state, "plan", request, START, test_only)
        control.transition(self.site, state, "rotate", {"id": body["id"]}, START, test_only)
        self.assertEqual("legacy", state["rules"]["ledger"]["active"])
        self.assertNotIn(alternate, control.SUITES["ledger"])
        with patch.dict(control.SUITES, test_only):
            self.run_op("plan", **request)
            self.run_op("rotate", id=body["id"])
            self.assertEqual(["worker"], self.advance(body, ["auth1", "auth2"])["missing"])
            self.advance(body, ["worker"])
            self.assertEqual(alternate, self.policy()["rules"]["ledger"]["suite"])
            key = AESGCM.generate_key(bit_length=128)
            nonce = secrets.token_bytes(12)
            aad = b"test:sim:ledger:2:two:operation"
            ciphertext = AESGCM(key).encrypt(nonce, b"pending", aad)
            self.assertEqual(b"pending", AESGCM(key).decrypt(nonce, ciphertext, aad))
            from cryptography.exceptions import InvalidTag
            for changed in (b"jwt", b"1", b"other"):
                with self.assertRaises(InvalidTag):
                    AESGCM(key).decrypt(nonce, ciphertext, aad + changed)
            self.advance(body)
            exit_plan = self.start("rotate", "ledger", "two", new="three", suite="AES256GCM-1", limit=2)
            self.advance(exit_plan)
            self.advance(exit_plan)
            retire = self.start("retire", "ledger", "two")
            self.advance(retire)
            self.advance(retire)
        self.assertNotIn(alternate, control.SUITES["ledger"])

    def test_h2_renewal_dual_roots_and_compromise(self):
        roots = [ec.generate_private_key(ec.SECP256R1()) for _ in range(3)]
        encoded = [control.b64(r.private_bytes(Encoding.DER, PrivateFormat.PKCS8, NoEncryption())) for r in roots]
        pairs = {name: {"suite": "RSA_AES256GCM", "public-key": control.public(
            rsa.generate_private_key(public_exponent=65537, key_size=2048))} for name in ["k1", "k2", "k3"]}
        last = dict(scope="test:sim", generation=1, issued=START, expires=START+14*DAY, active="k1",
                    roots=[control.public(roots[0])])
        clients = {"dualReady": True, "oldExited": True, "minimum": 100}
        def issue(days, ids, signers, previous, emergency=False):
            self.now = START + days*DAY
            self.run_op("publish")
            with patch("preflight.time.time", return_value=self.now):
                selected = {item: pairs[item] for item in ids}
                wire, saved = sign_manifest(self.policy(), selected, [encoded[i] for i in signers],
                                             previous, self.now, clients, emergency)
                self.assertEqual(len(signers), len(wire.splitlines()))
                self.assertEqual(self.now+14*DAY, saved["renew"])
                self.assertEqual(self.now+30*DAY, saved["expires"])
                self.assertEqual(1, len({line.split(".")[1] for line in wire.splitlines()}))
                self.assertFalse(manifest_issues("iam", {"key-set": wire, "trusted-roots": saved["roots"],
                                 "key-pairs": selected, "active-kid": saved["active"]}))
                return saved
        first = issue(0, ["k1"], [0], last)
        until = first["expires"] + 300
        body = self.start("rotate", "h2", "k1", new="k2", generation=3, until=until)
        self.assertEqual(["member"], self.advance(body, ["bff", "iam"])["missing"])
        self.advance(body, ["member"])
        self.advance(body)
        with self.assertRaises(ValueError):
            issue(0, ["k1", "k2"], [0, 0], first)
        second = issue(0, ["k1", "k2"], [0, 1], first)
        third = issue(14, ["k1", "k2"], [0, 1], second)
        self.assertEqual(until, self.policy()["rules"]["h2"]["history"]["k1"])
        with self.assertRaises(ValueError):
            issue(28, ["k1", "k2"], [1], third)
        fourth = issue(28, ["k1", "k2"], [0, 1], third)
        renewed = issue(31, ["k2"], [1], fourth)
        bad = self.start("revoke", "h2", "k2")
        self.advance(bad)
        self.assertIn("k2", self.policy()["rules"]["h2"]["blocked"])
        body = self.start("rotate", "h2", "k2", new="k3", generation=10, until=renewed["expires"]+300)
        self.advance(body)
        self.advance(body)
        with self.assertRaises(ValueError):
            issue(31, ["k3"], [1], renewed, True)
        recovered = issue(31, ["k3"], [2], renewed, True)
        self.assertEqual(10, recovered["generation"])
        self.assertNotIn(control.public(roots[1]), recovered["roots"])


if __name__ == "__main__":
    unittest.main()
