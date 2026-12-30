"""Exercise meaningful environment failures without touching runtime files or network services."""

import base64
import hashlib
from contextlib import redirect_stderr
import importlib.util
import io
import json
import time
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

    def test_first_install_snapshots_reject_retired_modes_and_invalid_overrides(self):
        for group in ("DEV_GROUP", "TEST_GROUP", "PROD_GROUP"):
            with self.subTest(group=group):
                configs = {s: preflight.configuration(preflight.ROOT / "nacos" / group, s) for s in ("iam", "auth")}
                env = {"iam": {}, "auth": {}}
                self.assertFalse(preflight.projection_issues(configs, env))
                self.assertFalse(preflight.group_concurrency_issues(configs, env))
                self.assertFalse(preflight.password_storage_issues(configs, env))
                env["auth"]["INGOT_LEDGER_PROJECTION_WRITES_ENABLED"] = "true"
                self.assertTrue(preflight.projection_issues(configs, env))
                for mode in ("MIRROR", "SHADOW"):
                    env["iam"]["INGOT_PASSWORD_STORAGE"] = mode
                    self.assertTrue(preflight.password_storage_issues(configs, env))
                for total, search in ((4, 6), (13, 6), (8, 0), (4, 4), (12, 6)):
                    env["iam"] = {"INGOT_IAM_GROUP_FILTER_CONCURRENCY": str(total),
                                  "INGOT_IAM_GROUP_SEARCH_CONCURRENCY": str(search)}
                    self.assertEqual(bool(preflight.group_concurrency_issues(configs, env)), (total, search) not in
                                     ((4, 4), (12, 6)))

    def test_group_limits_are_checked_as_one_effective_pair(self):
        total, search = "INGOT_IAM_GROUP_FILTER_CONCURRENCY", "INGOT_IAM_GROUP_SEARCH_CONCURRENCY"
        config = {"group-filter-concurrency": "${INGOT_IAM_GROUP_FILTER_CONCURRENCY:12}",
                  "group-search-concurrency": "${INGOT_IAM_GROUP_SEARCH_CONCURRENCY:6}"}
        configs = {"iam": ("", [{"ingot": {"iam": config}}])}

        def check(**env):
            return preflight.group_concurrency_issues(configs, {"iam": env})

        self.assertFalse(check())
        self.assertFalse(check(**{total: "4", search: "4"}))
        for values in ({total: "4"}, {total: "13"}, {search: "0"}, {search: "2.5"}, {search: ""}):
            self.assertTrue(check(**values))
        config["group-filter-concurrency"] = 4
        self.assertTrue(check())
        self.assertFalse(check(**{search: "2"}))
        self.assertTrue(check(**{total: "12", search: "2"}))

    def test_password_storage_requires_matching_writers_and_explicit_compatible_config(self):
        docs = [{"ingot": {"security": {"password-storage": "${INGOT_PASSWORD_STORAGE:TARGET}"}}}]
        configs = {name: ("", docs) for name in ("auth", "iam")}
        env = {"iam": {}, "auth": {}}
        self.assertEqual([], preflight.password_storage_issues(configs, env))
        env["iam"]["INGOT_PASSWORD_STORAGE"] = "SHADOW"
        self.assertTrue(preflight.password_storage_issues(configs, env))
        env["auth"]["INGOT_PASSWORD_STORAGE"] = "SHADOW"
        self.assertTrue(preflight.password_storage_issues(configs, env))
        env["auth"]["INGOT_SECURITY_PASSWORD_STORAGE"] = "unknown"
        self.assertTrue(preflight.password_storage_issues(configs, env))
        self.assertTrue(preflight.password_storage_issues({"iam": ("", [{}])}, {"iam": {}}))

    def test_password_storage_override_must_reach_the_snapshot(self):
        fixed = {"iam": ("", [{"ingot": {"security": {"password-storage": "TARGET"}}}])}
        self.assertEqual([], preflight.password_storage_issues(fixed, {"iam": {}}))
        self.assertTrue(preflight.password_storage_issues(fixed, {"iam": {"INGOT_PASSWORD_STORAGE": "SHADOW"}}))

    def test_retention_confirmation_requires_the_same_initialized_instance(self):
        instance = "test-ledger-instance-01"
        target = {"confirmation-enabled": False, "auth-incarnation": "REPLACE_WITH_INITIALIZED_LEDGER_INCARNATION"}
        configs = {"auth": ("", [{"ingot": {"security": {"ledger": {"incarnation": instance}}}}]),
                   "iam": ("", [{"ingot": {"security": {"retention": target}}}])}
        env = {"iam": {}, "auth": {}}
        self.assertFalse(preflight.retention_binding_issues(configs, env))
        target["confirmation-enabled"] = True
        self.assertTrue(preflight.retention_binding_issues(configs, {"iam": {}}))
        target["auth-incarnation"] = instance
        self.assertFalse(preflight.retention_binding_issues(configs, env))
        for service, key in (("iam", "INGOT_SECURITY_RETENTION_AUTHINCARNATION"),
                             ("auth", "INGOT_SECURITY_LEDGER_INCARNATION")):
            env[service][key] = "other-ledger-instance-02"
            issues = preflight.retention_binding_issues(configs, env)
            self.assertTrue(issues)
            self.assertNotIn(instance, str(issues))
            self.assertNotIn("other-ledger-instance-02", str(issues))
            del env[service][key]

    def test_confirmation_receiver_must_precede_sender(self):
        sender = {"confirmation-enabled": True, "proof-writes-enabled": False}
        env = {"auth": {}, "iam": {}}
        source = {"ledger": {"incarnation": "local-test-instance-01"}, "retention": sender}
        target = {"confirmation-enabled": False, "auth-incarnation": "local-test-instance-01"}
        configs = {"auth": ("", [{"ingot": {"security": source}}]),
                   "iam": ("", [{"ingot": {"security": {"retention": target}}}])}
        self.assertTrue(preflight.retention_binding_issues(configs, {"auth": {}}))
        sender["proof-writes-enabled"] = True
        self.assertTrue(preflight.retention_binding_issues(configs, env))
        target["confirmation-enabled"] = True
        self.assertFalse(preflight.retention_binding_issues(configs, env))
        env["iam"]["INGOT_SECURITY_RETENTION_CONFIRMATIONENABLED"] = "false"
        self.assertTrue(preflight.retention_binding_issues(configs, env))
        env["auth"]["INGOT_SECURITY_RETENTION_CONFIRMATIONENABLED"] = "false"
        self.assertFalse(preflight.retention_binding_issues(configs, env))

    def test_malformed_proof_flag_is_rejected_during_a_staged_rollout(self):
        for service in ("auth", "iam"):
            configs = {service: ("", [{"ingot": {"security": {"retention": {"confirmation-enabled": False}}}}])}
            env = {service: {"INGOT_SECURITY_RETENTION_PROOFWRITESENABLED": "mistyped"}}
            self.assertTrue(preflight.retention_binding_issues(configs, env))

    def test_auth_outbox_batch_limit_uses_the_effective_value_or_single_batch_default(self):
        retention = {}
        configs = {"auth": ("", [{"ingot": {"security": {"retention": retention}}}])}
        self.assertEqual([], preflight.retention_binding_issues(configs, {"auth": {}}))
        for value in (1, 2, "10"):
            retention["outbox-batches"] = value
            self.assertEqual([], preflight.retention_binding_issues(configs, {"auth": {}}))
        for value in (0, 11, -1, True, 1.5, "invalid"):
            retention["outbox-batches"] = value
            self.assertEqual(["auth: invalid retention.outbox-batches"],
                             preflight.retention_binding_issues(configs, {"auth": {}}))
        override = {"auth": {"INGOT_SECURITY_RETENTION_OUTBOXBATCHES": "1"}}
        self.assertEqual([], preflight.retention_binding_issues(configs, override))
        retention["outbox-batches"] = 1
        override["auth"]["INGOT_SECURITY_RETENTION_OUTBOXBATCHES"] = "11"
        self.assertTrue(preflight.retention_binding_issues(configs, override))

    def test_confirmation_flag_must_be_an_explicit_boolean(self):
        configs = {"auth": ("", [{"ingot": {"security": {"retention": {"proof-writes-enabled": True}}}}])}
        for value in ("unexpected", "1", "", "on"):
            result = preflight.retention_binding_issues(
                configs, {"auth": {"INGOT_SECURITY_RETENTION_CONFIRMATIONENABLED": value}})
            self.assertTrue(result)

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

    def test_audit_mode_is_shared_and_cannot_be_overridden_in_yaml(self):
        with self.assertRaisesRegex(ValueError, "AUDIT_MODE"):
            preflight.services_for_mode("central")
        env = {"iam": {"AUDIT_MODE": "OFF"}, "file": {}}
        self.assertTrue(preflight.audit_issues(env))
        self.assertTrue(preflight.audit_issues({"iam": {"INGOT_AUDIT_MODE": "LOCAL"}}))
        self.assertTrue(preflight.audit_issues({"audit": {}}))
        for mode in ("LOCAL", "OFF", "CENTRAL"):
            services = preflight.services_for_mode(mode)
            self.assertEqual("audit" in services, mode == "CENTRAL")
            env = {s: {"AUDIT_MODE": mode} for s in services}
            if mode == "CENTRAL":
                env["audit"].update(AUDIT_DATABASE_USER="audit", AUDIT_DATABASE_PASSWORD="db-password")
                for s, key in preflight.AUDIT_KEYS.items():
                    env["audit"][key] = env[s][key] = (s + "-") * 10
            self.assertEqual([], preflight.audit_issues(env))
        env["file"]["AUDIT_FILE_KEY"] = "b" * 40
        self.assertTrue(preflight.audit_issues(env))
        config = {"audit": ("", [{"ingot": {"audit": {"mode": "CENTRAL"}}}])}
        issues = preflight.validate(config, {"audit": env["audit"]}, "TEST_GROUP")
        self.assertTrue(any("AUDIT_MODE" in issue for issue in issues))

    def test_file_governance_needs_both_services_and_cleanup_is_opt_in(self):
        file = {"FC1_ENABLED":"true", "FC1_BUSINESS_ENABLED":"true"}
        iam = {"FC1_BUSINESS_ENABLED":"true"}
        env = {"file": file, "iam": iam}
        self.assertEqual([], preflight.file_issues(env))
        file["FC1_AUTOMATIC_CLEANUP"]="true"
        self.assertTrue(preflight.file_issues(env))
        file["FC1_MANAGEMENT_ENABLED"]="true"
        self.assertTrue(preflight.file_issues(env))
        iam["FC1_MANAGEMENT_ENABLED"]="true"
        self.assertEqual([], preflight.file_issues(env))
        iam["FC1_BUSINESS_ENABLED"]="false"
        self.assertTrue(preflight.file_issues(env))

    def test_extensions_require_matching_gates(self):
        base = dict(FC1_ENABLED="true", FC1_BUSINESS_ENABLED="true", FC1_MANAGEMENT_ENABLED="true")
        for name in ("FC1_MIGRATION_ENABLED", "FC1_MULTIPART_ENABLED"):
            self.assertTrue(preflight.file_issues({"file": {**base, name: "true"}}))
            self.assertEqual([], preflight.file_issues({"file": {**base, name: "true", "FC1_SPACES_ENABLED": "true"}}))
        enabled = dict(base, FC1_SHARING_ENABLED="true")
        self.assertTrue(preflight.file_issues({"file": enabled, "iam": base}))
        self.assertEqual([], preflight.file_issues({"file": enabled, "iam": enabled}))

    def test_space_extension_needs_management_and_safe_byte_limit(self):
        file = dict(FC1_ENABLED="true", FC1_BUSINESS_ENABLED="true", FC1_SPACES_ENABLED="true")
        self.assertTrue(preflight.file_issues({"file": file}))
        file["FC1_MANAGEMENT_ENABLED"] = "true"
        self.assertEqual([], preflight.file_issues({"file": file}))
        for value in ("-1", "0", "1.5", "9007199254740992", "bad"):
            file["FC1_SPACE_LIMIT_BYTES"] = value
            self.assertTrue(preflight.file_issues({"file": file}))

    def test_file_entry_security_imports_match_every_profile(self):
        for env in ("dev", "test", "prod"):
            for service in ("auth", "file", "gateway"):
                imports, _ = preflight.profile(service, env)
                self.assertIn("in-bff-apps.yml", imports)
                if service != "auth":
                    self.assertIn("in-security-gateway.yml", imports)

    def test_file_entry_rejects_legacy_gateway_and_shared_secrets(self):
        direct = dict(FC1_ENABLED="true", FILE_ENTRY_AUTHORITY_HMAC_KEY=self.key)
        env = dict(gateway={}, auth=dict(direct), file=dict(direct))
        self.assertFalse(preflight.file_issues(env))
        self.assertIn("FC1_EDGE_SECRET", preflight.required_names("", direct, "file"))
        self.assertNotIn("FC1_EDGE_SECRET", preflight.required_names("", direct, "gateway"))
        self.assertIn("FC1_PEER_SHA256", preflight.required_names("", direct, "auth"))
        self.assertTrue(preflight.validate_value("FC1_PEER_SHA256", "invalid"))
        for svc, name, value in (("gateway","FC1_ENABLED","true"), ("gateway","FC1_EDGE_SECRET","legacy"),
                                 ("file","FILE_AUTHORITY_HMAC_KEY",self.key),
                                 ("auth","FILE_ENTRY_AUTHORITY_HMAC_KEY","different")):
            bad = {s: dict(v) for s, v in env.items()}
            bad[svc][name] = value
            issues = preflight.file_issues(bad)
            self.assertTrue(issues)
            self.assertNotIn(self.key, str(issues))

    def test_file_service_credentials_are_separate_and_matched(self):
        names = preflight.required_names("${FC1_IAM_REQUEST_KEY:} ${FC1_IAM_ORIGIN:}",
                                         {"FC1_BUSINESS_ENABLED": "true"}, "file")
        self.assertTrue({"FC1_IAM_REQUEST_KEY", "FC1_IAM_ORIGIN"} <= names)
        self.assertIsNotNone(preflight.validate_value("FC1_IAM_REQUEST_KEY", "short"))
        self.assertIsNotNone(preflight.validate_value("FC1_IAM_ORIGIN", "http://iam.invalid"))
        self.assertIsNone(preflight.validate_value("FC1_IAM_ORIGIN", "https://iam.invalid:8443"))
        shared = {"FC1_BUSINESS_ENABLED": "true", "FC1_IAM_REQUEST_KEY": self.key}
        env = {"iam": dict(shared), "file": dict(shared, FC1_ENABLED="true")}
        self.assertEqual([], preflight.file_issues(env))
        env["file"]["FC1_IAM_EVENT_KEY"] = self.key
        env["iam"]["FC1_IAM_REQUEST_KEY"] = base64.b64encode(bytes(reversed(range(32)))).decode()
        issues = preflight.file_issues(env)
        self.assertEqual(2, len(issues))
        self.assertNotIn(self.key, str(issues))

    def test_sm2_pairing_checks_the_point_not_only_lengths(self):
        from cryptography.hazmat.primitives import serialization
        from cryptography.hazmat.primitives.asymmetric import ec
        # SM2 的标准基点对应标量 1，换成标量 2 后长度不变。
        point = bytes.fromhex("04" "32c4ae2c1f1981195f9904466a39c9948fe30bbff2660be1715a4589334c74c7"
                              "bc3736a2f4f6779c59bdcee36b692153d0a9877cc62a474002df32e52139f0a0")
        root = ec.generate_private_key(ec.SECP256R1())
        public = root.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
        now = int(time.time())
        payload = {"version": 1, "purpose": "transport-crypto", "audience": "shared", "generation": 1,
                   "issuedAt": now, "notBefore": now, "expiresAt": now + 3600, "activeKid": "sm",
                   "keys": [{"kid": "sm", "suite": "SM2_SM4GCM", "keyFormat": "SM2_UNCOMPRESSED",
                             "publicKey": preflight._b64url(point), "status": "active"}]}
        name = "CRYPTO_HYBRID_PRIVATE_KEY_H2"
        pair = {"private-key": "${" + name + "}", "public-key": base64.b64encode(point).decode(), "suite": "SM2_SM4GCM"}
        hybrid = {"key-pairs": {"sm": pair}, "active-kid": "sm", "trusted-roots": [base64.b64encode(public).decode()],
                  "key-set": preflight._sign_jws(root, json.dumps(payload).encode())}
        doc = {"ingot": {"audit": {"mode": preflight.AUDIT_MODE_REFERENCE}, "security": {"crypto": {"hybrid": hybrid}}}}
        values = preflight.read_env(self.env / "common.env")

        def validate(scalar):
            values[name] = base64.b64encode(scalar.to_bytes(32, "big")).decode()
            return preflight.validate({"bff": (json.dumps(doc), [doc])}, {"bff": values}, "DEV_GROUP")

        for scalar in (2, 0, 2 ** 256 - 1):
            errors = validate(scalar)
            self.assertTrue(errors)
            self.assertNotIn(values[name], str(errors))
        supported = subprocess.run(["openssl", "ecparam", "-name", "SM2", "-noout"], capture_output=True).returncode == 0
        if supported:
            self.assertEqual([], validate(1))
        else:
            self.assertTrue(validate(1))

    def test_signed_manifest_requires_exact_suite_status_and_generation(self):
        from cryptography.hazmat.primitives import serialization
        standard = preflight.ROOT / "nacos/DEV_GROUP/in-security-crypto.yml"
        hybrid = preflight.yaml.safe_load(standard.read_text())["ingot"]["security"]["crypto"]["hybrid"]
        kid = hybrid["active-kid"]
        pair = hybrid["key-pairs"][kid]
        wire, roots, private = preflight.issue_manifest(kid, {kid: pair["public-key"]}, {kid: pair["suite"]})
        hybrid.update({"trusted-roots": roots, "key-set": wire})
        self.assertEqual([], preflight.manifest_issues("iam", hybrid))
        signer = serialization.load_der_private_key(base64.b64decode(private[0]), password=None)
        doc = json.loads(preflight._b64url_decode(wire.split(".")[1]))
        key = doc["keys"][0]
        for patch in ({"generation": 0}, {"generation": 2**53}, {"generation": 1.5}, {"keys": [key, key]},
                      {"keys": [dict(key, keyFormat="SM2_UNCOMPRESSED")]}, {"keys": [dict(key, status="accept")]},
                      {"keys": [dict(key, suite="SM2_SM4GCM")]}, {"extra": 1}):
            hybrid["key-set"] = preflight._sign_jws(signer, json.dumps(dict(doc, **patch)).encode())
            self.assertTrue(preflight.manifest_issues("iam", hybrid))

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
        for name in ("auth", "iam"):
            snapshot = config / f"in-service-{name}.yml"
            snapshot.write_text(snapshot.read_text().replace("REPLACE_WITH_INITIALIZED_LEDGER_INCARNATION", "fixture-incarnation"))
        names = ["MYSQL_USERNAME", "MYSQL_PASSWORD", "BFF_AUTHORITY_HMAC_KEY", "GATEWAY_AUTHORITY_HMAC_KEY",
                 "IAM_AUTHORITY_HMAC_KEY", "MEMBER_AUTHORITY_HMAC_KEY", "FILE_AUTHORITY_HMAC_KEY", "SECURITY_AUTHORITY_HMAC_KEY",
                 "AUTH_MUTATION_HMAC_KEY", "IAM_MUTATION_HMAC_KEY", "AUTH_LEDGER_ENCRYPTION_KEY_V1", "AUTH_LEDGER_INDEX_KEY"]
        other = base64.b64encode(bytes(reversed(range(32)))).decode()
        (self.env / "auth.env").write_text("FC1_ENABLED=false\n" + "\n".join(name + "=" + other for name in names) + "\n")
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
    def test_all_seven_services_form_a_complete_coherent_environment(self):
        config = self.folder / "DEV_GROUP"
        shutil.copytree(preflight.ROOT / "nacos/DEV_GROUP", config)
        for name in ("auth", "iam"):
            snapshot = config / f"in-service-{name}.yml"
            snapshot.write_text(snapshot.read_text().replace("REPLACE_WITH_INITIALIZED_LEDGER_INCARNATION", "fixture-incarnation"))
        pem = subprocess.run(["openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048"],
                             capture_output=True, check=True).stdout
        private = subprocess.run(["openssl", "pkcs8", "-topk8", "-nocrypt", "-outform", "DER"],
                                 input=pem, capture_output=True, check=True).stdout
        public = subprocess.run(["openssl", "pkey", "-inform", "DER", "-pubout", "-outform", "DER"],
                                input=private, capture_output=True, check=True).stdout
        crypto_file = config / "in-security-crypto.yml"
        crypto = preflight.yaml.safe_load(crypto_file.read_text())
        hybrid = crypto["ingot"]["security"]["crypto"]["hybrid"]
        for pair in hybrid["key-pairs"].values():
            pair["public-key"] = base64.b64encode(public).decode()
        wire, roots, _ = preflight.issue_manifest(hybrid["active-kid"], {
            kid: pair["public-key"] for kid, pair in hybrid["key-pairs"].items()
        }, {kid: pair["suite"] for kid, pair in hybrid["key-pairs"].items()})
        hybrid["trusted-roots"] = roots
        first, _ = wire.split("\n")
        hybrid["key-set"] = first
        self.assertEqual([], preflight.manifest_issues("bff", hybrid))
        hybrid["key-set"] = first + "\n" + first
        self.assertTrue(preflight.manifest_issues("bff", hybrid))
        hybrid["key-set"] = wire
        crypto_file.write_text(preflight.yaml.safe_dump(crypto))
        for service in preflight.SERVICES:
            text, _ = preflight.configuration(config, service)
            values = {}
            # 生成完整的独立用途凭据，但不写启用标记，验证三组模板的默认值。
            toggles = {"FC1_ENABLED": "true", "FC1_BUSINESS_ENABLED": "true"}
            for name in preflight.required_names(text, toggles, service):
                if name.startswith("CRYPTO_HYBRID_PRIVATE_KEY_"):
                    values[name] = base64.b64encode(private).decode()
                elif name.endswith("_ORIGIN") or name == "MINIO_URL":
                    values[name] = "https://fixture.invalid"
                elif name.endswith("_SHA256"):
                    values[name] = hashlib.sha256(service.encode()).hexdigest()
                elif name == "FILE_ENTRY_AUTHORITY_HMAC_KEY" or name.startswith("FC1_") and name.endswith("_KEY"):
                    values[name] = base64.b64encode(hashlib.sha256(name.encode()).digest()).decode()
                elif "HMAC_KEY" in name or name.startswith("AUTH_LEDGER_"):
                    values[name] = self.key
                elif name != "IAM_DATABASE":
                    values[name] = "fixture-only"
            (self.env / f"{service}.env").write_text(
                "\n".join(name + "=" + value for name, value in values.items()) + "\n")
        compose = self.folder / ".env"
        compose.write_text("IAM_DATABASE=fixture_iam\n")
        self.assertEqual([], preflight.check(config, self.env, compose, preflight.SERVICES))
        file = self.env / "file.env"
        file.write_text(file.read_text().replace("FC1_EDGE_SECRET=", "UNUSED="))
        self.assertTrue(any("FC1_EDGE_SECRET" in issue for issue in
                            preflight.check(config, self.env, compose, preflight.SERVICES)))

    def test_file_defaults_in_each_group(self):
        for group in ("DEV_GROUP", "TEST_GROUP", "PROD_GROUP"):
            root = preflight.ROOT / "nacos" / group
            for service in ("auth", "iam", "member", "file"):
                text, _ = preflight.configuration(root, service)
                self.assertEqual(service == "file", "MINIO_SECRET_KEY" in text)
                if service == "file":
                    required = preflight.required_names(text, {"FC1_ENABLED": "true"}, service)
                    self.assertEqual(group != "DEV_GROUP", "MINIO_URL" in required)
                    self.assertTrue({"MINIO_ACCESS_KEY", "MINIO_SECRET_KEY"}.issubset(required))
                if service in ("auth", "file"):
                    self.assertIn("${FC1_ENABLED:true}", text)
                if service in ("iam", "member", "file"):
                    self.assertIn("${FC1_BUSINESS_ENABLED:true}", text)
                if service in ("iam", "file"):
                    self.assertIn("${FC1_MANAGEMENT_ENABLED:true}", text)
                    self.assertIn("${FC1_SHARING_ENABLED:false}", text)


if __name__ == "__main__":
    unittest.main()
