"""独立临时签发端，不读取本机签发材料。"""
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import h2_templates as templates
from lifecycle import DAY, atomic, private
from preflight import Problem, issue_manifest, manifest_issues


class TemplateRenewalTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        home = Path(temp.name).resolve()
        group = home / "nacos/DEV_GROUP"
        store = home / "h2-template-checkpoints/dev"
        issuer = home / "h2-template-issuer/dev"
        for directory in (store.parent, issuer.parent, store, issuer, home / "nacos", group):
            directory.mkdir(mode=0o700)
        self.record = store / "record.json"
        self.roots = issuer / "roots.json"
        (store / "issuer.lock").touch(mode=0o600)
        self.path = group / "in-security-crypto.yml"
        self.auth = group / "in-service-auth.yml"
        self.auth.write_text("ingot: {security: {ledger: {incarnation: REPLACE_WITH_INITIALIZED_LEDGER_INCARNATION}}}")
        kid = "k-h2-dev"
        pair = templates.read_template("dev")[2]["key-pairs"][kid]
        wire, pubs, keys = issue_manifest(kid, {kid: pair["public-key"]}, {kid: pair["suite"]})
        self.initial = {"active-kid": kid, "key-pairs": {kid: pair}, "key-set": wire, "trusted-roots": pubs}
        self.write_template(self.initial)
        self.first = templates.checkpoint("dev", self.initial)
        atomic(self.roots, keys)
        atomic(self.record, self.first)
        context = patch.multiple(templates, NACOS=home / "nacos", HOME=home)
        context.start()
        self.addCleanup(context.stop)

    def write_template(self, hybrid):
        self.path.write_text("# keep\n" + json.dumps({"ingot": {"security": {"crypto": {"hybrid": hybrid}}}}))

    def renew_at(self, timestamp):
        with patch("time.time", return_value=timestamp):
            state = templates.renew("dev")
            self.assertFalse(manifest_issues("h2", templates.read_template("dev")[2]))
            return state

    def test_due_boundaries_and_idempotence(self):
        now = self.first["expires"] - 7 * DAY
        before = self.path.read_bytes(), private(self.record)
        self.assertEqual(self.renew_at(now - 1), self.first)
        self.assertEqual((self.path.read_bytes(), private(self.record)), before)
        second = self.renew_at(now)
        self.assertEqual(second["generation"], 2)
        self.assertEqual(second["expires"], now + 30 * DAY)
        self.assertEqual(second["renew"], now + 14 * DAY)
        self.assertEqual(self.renew_at(second["renew"] - 1), second)
        third = self.renew_at(second["renew"])
        self.assertEqual(third["generation"], 3)
        self.assertEqual(third["roots"], self.first["roots"])
        self.assertEqual(third["bindings"], self.first["bindings"])
        self.assertEqual(self.renew_at(second["renew"]), third)
        self.assertTrue(self.path.read_text().startswith("# keep\n"))

    def test_expired_source_still_requires_both_signatures(self):
        now = self.first["expires"] + 1
        with patch("time.time", return_value=now):
            self.assertTrue(manifest_issues("h2", self.initial))
        bad = dict(self.initial)
        line, other = bad["key-set"].split("\n")
        body, signature = line.rsplit(".", 1)
        bad["key-set"] = body + "." + ("A" if signature[0] != "A" else "B") + signature[1:] + "\n" + other
        self.write_template(bad)
        atomic(self.record, templates.checkpoint("dev", bad))
        with self.assertRaises(ValueError):
            self.renew_at(now)
        self.write_template(self.initial)
        atomic(self.record, self.first)
        self.assertEqual(self.renew_at(now)["generation"], 2)

    def test_interruption_replays_only_the_committed_manifest(self):
        now = self.first["expires"]
        with patch.object(templates, "publish", side_effect=OSError), self.assertRaises(OSError):
            self.renew_at(now)
        saved = private(self.record)
        with patch.object(templates, "sign", side_effect=AssertionError):
            self.assertEqual(self.renew_at(now + 1)["manifest"], json.loads(saved)["manifest"])
        self.assertEqual(private(self.record), saved)
        self.renew_at(now + 14 * DAY)
        self.write_template(self.initial)
        with self.assertRaises(ValueError):
            self.renew_at(now + 15 * DAY)

    def test_binding_scope_generation_and_clock_are_pinned(self):
        for mutation in ({"scope": "template:test"}, {"bindings": {}}, {"generation": 8}, {"roots": []}):
            with self.subTest(changed=list(mutation)):
                atomic(self.record, dict(self.first, **mutation))
                with self.assertRaises(ValueError):
                    self.renew_at(self.first["expires"])
        atomic(self.record, self.first)
        with self.assertRaises(ValueError):
            self.renew_at(self.first["issued"] - 1)
        self.auth.write_text("ingot: {security: {ledger: {incarnation: live}}}")
        with self.assertRaises(ValueError):
            self.renew_at(self.first["expires"])

    def test_no_replacement_for_missing_exposed_or_wrong_roots(self):
        original = private(self.roots)
        before = self.path.read_bytes(), private(self.record)
        self.roots.chmod(0o644)
        with self.assertRaises(ValueError):
            self.renew_at(self.first["expires"])
        atomic(self.roots, list(reversed(json.loads(original))))
        with self.assertRaises(ValueError):
            self.renew_at(self.first["expires"])
        self.roots.unlink()
        with self.assertRaises(FileNotFoundError):
            self.renew_at(self.first["expires"])
        self.assertFalse(self.roots.exists())
        self.assertEqual((self.path.read_bytes(), private(self.record)), before)

    def test_rejects_duplicate_fields_and_edited_transport_key(self):
        before = private(self.record)
        self.path.write_text(self.path.read_text().replace('"ingot":', '"ingot": {}, "ingot":'))
        with self.assertRaises(Problem):
            self.renew_at(self.first["expires"])
        self.initial["key-pairs"]["k-h2-dev"]["public-key"] = "AA=="
        self.write_template(self.initial)
        with self.assertRaises(ValueError):
            self.renew_at(self.first["expires"])
        self.assertEqual(private(self.record), before)

    def test_symlinked_issuer_and_public_target_are_rejected(self):
        for path in (self.roots, self.path):
            real = path.with_suffix(".original")
            path.rename(real)
            path.symlink_to(real)
            with self.assertRaises(ValueError):
                self.renew_at(self.first["expires"])
            path.unlink()
            real.rename(path)
        self.assertEqual(json.loads(private(self.record)), self.first)


if __name__ == "__main__":
    unittest.main()
