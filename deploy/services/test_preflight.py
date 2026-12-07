"""Exercise meaningful environment failures without touching runtime files or network services."""

import base64
from contextlib import redirect_stderr
import importlib.util
import io
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).with_name("preflight.py")
SPEC = importlib.util.spec_from_file_location("nacos_preflight", SCRIPT)
preflight = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(preflight)


class EnvironmentPreflightTest(unittest.TestCase):
    """Check conditional consumers, redaction, and independently distributed HMAC values."""

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.folder = Path(self.temporary.name)
        self.env = self.folder / "env"
        self.env.mkdir()
        (self.env / "common.env").write_text(
            "NACOS_SERVER_ADDR=127.0.0.1:8848\nNACOS_GROUP=DEV_GROUP\n"
            "NACOS_USERNAME=fixture-user\nNACOS_PASSWORD=fixture-nacos-password\nREDIS_PASSWORD=fixture-redis-password\n")
        self.key = base64.b64encode(bytes(range(32))).decode()
        (self.env / "gateway.env").write_text("GATEWAY_AUTHORITY_HMAC_KEY=" + self.key + "\n")

    def test_gateway_does_not_require_database_or_crypto_secrets(self):
        issues = preflight.check(preflight.ROOT / "nacos/DEV_GROUP", self.env, None, ["gateway"])
        self.assertEqual([], issues)

    def test_invalid_secret_reports_name_and_never_value(self):
        secret = "fixture-private-value-that-must-not-be-displayed"
        (self.env / "gateway.env").write_text("GATEWAY_AUTHORITY_HMAC_KEY=" + secret + "\n")
        stderr = io.StringIO()
        with redirect_stderr(stderr):
            code = preflight.main(["--env-dir", str(self.env), "--service", "gateway"])
        self.assertEqual(1, code)
        self.assertIn("GATEWAY_AUTHORITY_HMAC_KEY", stderr.getvalue())
        self.assertNotIn(secret, stderr.getvalue())

    def test_separately_valid_but_mismatched_caller_keys_are_rejected(self):
        config = self.folder / "DEV_GROUP"
        shutil.copytree(preflight.ROOT / "nacos/DEV_GROUP", config)
        auth = config / "in-service-auth.yml"
        auth.write_text(auth.read_text().replace("REPLACE_WITH_INITIALIZED_LEDGER_INCARNATION", "fixture-incarnation"))
        names = ["MYSQL_USERNAME", "MYSQL_PASSWORD", "BFF_AUTHORITY_HMAC_KEY", "GATEWAY_AUTHORITY_HMAC_KEY",
                 "IAM_AUTHORITY_HMAC_KEY", "MEMBER_AUTHORITY_HMAC_KEY", "SECURITY_AUTHORITY_HMAC_KEY",
                 "AUTH_MUTATION_HMAC_KEY", "IAM_MUTATION_HMAC_KEY", "AUTH_LEDGER_ENCRYPTION_KEY_V1", "AUTH_LEDGER_INDEX_KEY"]
        other = base64.b64encode(bytes(reversed(range(32)))).decode()
        (self.env / "auth.env").write_text("\n".join(name + "=" + other for name in names) + "\n")
        issues = preflight.check(config, self.env, None, ["auth", "gateway"])
        self.assertEqual(["gateway: GATEWAY_AUTHORITY_HMAC_KEY: differs from Auth registration environment"], issues)

    def test_duplicate_yaml_is_not_silently_accepted(self):
        with self.assertRaises(ValueError):
            preflight.yaml.load("setting: first\nsetting: second\n", Loader=preflight.UniqueKeyLoader)

    def test_every_group_has_an_explicit_mode_for_both_consumers(self):
        for group in ("DEV_GROUP", "TEST_GROUP", "PROD_GROUP"):
            for service in ("auth", "iam"):
                _, documents = preflight.configuration(preflight.ROOT / "nacos" / group, service)
                self.assertIsNone(preflight.storage_mode_issue(documents, {}))
                for mode in preflight.STORAGE_MODES:
                    self.assertIsNone(preflight.storage_mode_issue(documents, {preflight.STORAGE_MODE_ENV: mode}))

    def test_missing_invalid_and_blank_mode_override_are_rejected(self):
        self.assertIsNotNone(preflight.storage_mode_issue([], {}))
        valid = {"ingot": {"security": {"ledger": {"storage-mode": "group-replication"}}}}
        for value in (None, "", " ", "auto", "GR", "STANDALONE", "group_replication", []):
            self.assertIsNotNone(preflight.storage_mode_issue([valid], {preflight.STORAGE_MODE_ENV: value}))

    def test_service_mode_override_is_validated_after_shared_database(self):
        shared = {"ingot": {"security": {"ledger": {"storage-mode": "group-replication"}}}}
        override = {"ingot": {"security": {"ledger": {"storage-mode": "standalone"}}}}
        self.assertIsNone(preflight.storage_mode_issue([shared, override], {}))
        override["ingot"]["security"]["ledger"]["storage-mode"] = "auto"
        self.assertIsNotNone(preflight.storage_mode_issue([shared, override], {}))

    @unittest.skipUnless(shutil.which("openssl"), "OpenSSL is needed for an ephemeral RSA fixture")
    def test_all_six_services_form_a_complete_coherent_environment(self):
        config = self.folder / "DEV_GROUP"
        shutil.copytree(preflight.ROOT / "nacos/DEV_GROUP", config)
        auth = config / "in-service-auth.yml"
        auth.write_text(auth.read_text().replace("REPLACE_WITH_INITIALIZED_LEDGER_INCARNATION", "fixture-incarnation"))
        pem = subprocess.run(["openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048"],
                             capture_output=True, check=True).stdout
        private = subprocess.run(["openssl", "pkcs8", "-topk8", "-nocrypt", "-outform", "DER"],
                                 input=pem, capture_output=True, check=True).stdout
        public = subprocess.run(["openssl", "pkey", "-inform", "DER", "-pubout", "-outform", "DER"],
                                input=private, capture_output=True, check=True).stdout
        crypto_file = config / "in-security-crypto.yml"
        crypto = preflight.yaml.safe_load(crypto_file.read_text())
        for pair in crypto["ingot"]["security"]["crypto"]["hybrid"]["key-pairs"].values():
            pair["public-key"] = base64.b64encode(public).decode()
        crypto_file.write_text(preflight.yaml.safe_dump(crypto))
        for service in preflight.SERVICES:
            text, _ = preflight.configuration(config, service)
            values = {}
            for name in preflight.required_names(text, {}, service):
                if name.startswith("CRYPTO_HYBRID_PRIVATE_KEY_"):
                    values[name] = base64.b64encode(private).decode()
                elif "HMAC_KEY" in name or name.startswith("AUTH_LEDGER_"):
                    values[name] = self.key
                elif name != "IAM_DATABASE":
                    values[name] = "fixture-only"
            (self.env / f"{service}.env").write_text(
                "\n".join(name + "=" + value for name, value in values.items()) + "\n")
        compose = self.folder / ".env"
        compose.write_text("IAM_DATABASE=fixture_iam\n")
        self.assertEqual([], preflight.check(config, self.env, compose, preflight.SERVICES))


if __name__ == "__main__":
    unittest.main()
