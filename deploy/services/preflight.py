#!/usr/bin/env python3
"""Read-only configuration/environment checks; never prints credentials or publishes Nacos data."""

import argparse
import base64
from urllib.parse import urlsplit
import binascii
import hmac
import json
from functools import lru_cache
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
from runtime_env import (ALL_SERVICES, SERVICES, AUDIT_MODES, AUDIT_MODE_REFERENCE, DEFAULT_AUDIT_MODE, Problem,
                         interpolation, read_env, require, runtime_dir, services_for_mode, verify_iam)

try:
    import yaml
except ImportError:
    raise SystemExit("PyYAML is required; use the repository Python environment with PyYAML installed.")

ROOT = Path(__file__).resolve().parent.parent.parent
IMPORTS = {
    "audit": ("common",),
    "auth": ("common", "bff-apps", "database", "service-auth", "security-messages"),
    "bff": ("common", "bff-apps", "security-crypto", "security-policy", "service-bff"),
    "gateway": ("common", "bff-apps", "security-gateway", "service-gateway"),
    "iam": ("common", "database", "security-crypto", "security-policy", "service-iam"),
    "member": ("common", "database", "security-crypto", "security-policy", "service-member"),
    "file": ("common", "bff-apps", "security-gateway", "database", "security-policy", "service-file"),
    "security": ("common", "database", "security-policy", "service-security"),
}
REQUIRED = re.compile(r"\$\{([A-Z][A-Z0-9_]*)\}")
REFERENCE = re.compile(r"\$\{([A-Z][A-Z0-9_]*)(?=[:}])")
PLACEHOLDER = re.compile(r"CHANGE_ME|REPLACE_WITH|^<[^>]+>$", re.IGNORECASE)
STORAGE_MODE_ENV = "INGOT_SECURITY_LEDGER_STORAGE_MODE"
STORAGE_MODES = {"standalone", "group-replication"}


class UniqueKeyLoader(yaml.SafeLoader):
    """Reject duplicate YAML fields instead of silently discarding the first definition."""

    def construct_mapping(self, node, deep=False):
        keys = [self.construct_object(key, deep=False) for key, _ in node.value]
        if len(keys) != len(set(keys)):
            raise ValueError("duplicate YAML key")
        return super().construct_mapping(node, deep=deep)


def module(service):
    path = Path("ingot-service", "ingot-" + service)
    if service not in ("gateway", "bff", "audit"):
        path /= "ingot-" + service + "-provider"
    return path


def load_yaml(text, name):
    try:
        return yaml.load(text, Loader=UniqueKeyLoader)
    except (ValueError, TypeError, yaml.YAMLError) as exc:
        raise Problem(f"{name} YAML 格式错误或键重复，请核对") from exc


def profile(service, env):
    resources = ROOT / module(service) / "src/main/resources"
    app = load_yaml((resources / "application.yml").read_text(), service)
    name = app["spring"]["application"]["name"]
    profile = load_yaml((resources / f"application-{env}.yml").read_text(), service)
    imports = [item.split("nacos:", 1)[1].replace("$" + "{spring.application.name}", name)
               for item in profile["spring"]["config"]["import"]]
    require(imports == [f"in-{n}.yml" for n in IMPORTS[service]], f"{service} 导入顺序变化，请更新预检")
    nacos = profile["spring"]["cloud"]["nacos"]
    for channel in ("config", "discovery"):
        require(nacos[channel]["group"] == "${NACOS_GROUP:" + env.upper() + "_GROUP}"
                and nacos[channel]["namespace"] == "${NACOS_NAMESPACE:ingot}",
                f"{service} {env} 配置与发现入口不一致")
    return imports, json.dumps([app, profile])


def configuration(config_dir, service):
    """Return source text plus parsed documents for this service's actual import contract."""
    documents = []
    for name in IMPORTS[service]:
        path = config_dir / f"in-{name}.yml"
        text = path.read_text()
        documents.append(load_yaml(text, path.name))
    return json.dumps(documents), documents


def storage_mode_issue(documents, values):
    """Check the effective Auth/IAM topology, including service and direct environment overrides."""
    mode = None
    for document in documents:
        ledger = document.get("ingot", {}).get("security", {}).get("ledger", {})
        if "storage-mode" in ledger:
            mode = ledger["storage-mode"]
    if STORAGE_MODE_ENV in values:
        mode = values[STORAGE_MODE_ENV]
    if not isinstance(mode, str) or mode not in STORAGE_MODES:
        return "ingot.security.ledger.storage-mode: explicitly select standalone or group-replication"
    return None


def effective_field(documents, path, default=None):
    """Spring applies later imports to individual fields, including optional feature switches."""
    result = default
    for document in documents:
        node = document
        for key in path:
            if not isinstance(node, dict) or key not in node:
                break
            node = node[key]
        else:
            result = node
    return result


def conditional_credentials(documents, values):
    """Return whether each optional credential is needed by this service."""
    login = effective_field(documents, ("spring", "datasource", "druid", "stat-view-servlet", "enabled"), False)
    match = re.fullmatch(r"\$\{DRUID_STAT_VIEW_ENABLED:(true|false)\}", str(login), re.IGNORECASE)
    if match:
        login = values.get("DRUID_STAT_VIEW_ENABLED", match[1])
    elif "DRUID_STAT_VIEW_ENABLED" in values:
        raise Problem("DRUID_STAT_VIEW_ENABLED 未被实际控制台开关引用，请核对快照")
    if str(login).lower() not in ("true", "false"):
        raise Problem("DRUID_STAT_VIEW_ENABLED 必须为 true 或 false")
    generation = effective_field(documents, ("ingot", "security", "credential", "policy", "initialPassword", "generation"), "RANDOM")
    if str(generation).upper() not in ("RANDOM", "FIXED"):
        raise Problem("请核对 initialPassword.generation")
    enabled = str(login).lower() == "true"
    return {"DRUID_USERNAME": enabled, "DRUID_PASSWORD": enabled,
            "INITIAL_PASSWORD_FIXED_VALUE": str(generation).upper() == "FIXED"}


def required_names(text, values, service, documents=None):
    """Identify mandatory references, including explicitly enabled conditional capabilities."""
    names = set(REQUIRED.findall(text)) | {"NACOS_SERVER_ADDR", "NACOS_USERNAME", "NACOS_PASSWORD"}
    if documents is not None:
        names.update(k for k, enabled in conditional_credentials(documents, values).items() if enabled)
    elif service in {"auth", "iam", "member", "security", "file"} and values.get("DRUID_STAT_VIEW_ENABLED", "false").lower() == "true":
        names.update(("DRUID_USERNAME", "DRUID_PASSWORD"))
    if values.get("FC1_BUSINESS_ENABLED", "false").lower() == "true":
        names.update(name for name in REFERENCE.findall(text)
                     if name.startswith("FC1_") and (name.endswith("_KEY") or
                     name.endswith("_ORIGIN") and (service == "file" or name == "FC1_FILE_ORIGIN")))
    if values.get("FC1_ISOLATION_ENABLED", "false").lower() == "true":
        if service in {"iam", "member"}:
            names.update(("FC1_PEER_SHA256", "FC1_KEY_STORE", "FC1_TRUST_STORE",
                          "FC1_STORE_PASSWORD", "FC1_AUTH_ORIGIN"))
        if service in {"auth", "iam"}:
            names.add("FC1_MEMBER_PEER_SHA256")
        if service == "auth":
            names.add("FC1_IAM_PEER_SHA256")
        if service == "member":
            names.add("FC1_IAM_ORIGIN")
    if values.get("FC1_ENABLED", "false").lower() == "true" and service in {"auth", "file"}:
        names.update(("FILE_ENTRY_AUTHORITY_HMAC_KEY", "FC1_PEER_SHA256", "FC1_KEY_STORE",
                      "FC1_TRUST_STORE", "FC1_STORE_PASSWORD"))
        if service == "file":
            # MINIO_URL follows the template. Only DEV has a loopback default.
            names.update(("FC1_EDGE_SECRET", "MINIO_ACCESS_KEY", "MINIO_SECRET_KEY"))
    return names


def openssl(*args, data=b""):
    binary = shutil.which("openssl")
    if not binary:
        raise Problem("HYBRID 配对需要 OpenSSL，请安装后重试")
    result = subprocess.run([binary, *args], input=data, capture_output=True, timeout=30)
    if result.returncode:
        raise Problem("请核对 OpenSSL 支持与传输密钥材料")
    return result.stdout


def rsa_public(raw):
    """Use the PKCS8 and RSA commands supported by both OpenSSL and macOS LibreSSL."""
    pem = openssl("pkcs8", "-nocrypt", "-inform", "DER", data=raw)
    canonical = openssl("pkcs8", "-topk8", "-nocrypt", "-outform", "DER", data=pem)
    if not hmac.compare_digest(raw, canonical):
        raise Problem("HYBRID 需要未加密 PKCS8 DER")
    openssl("rsa", "-check", "-noout", data=pem)
    public = openssl("rsa", "-pubout", "-outform", "DER", data=pem)
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric import rsa
    key = serialization.load_der_public_key(public)
    if not isinstance(key, rsa.RSAPublicKey) or key.key_size != 2048:
        raise Problem("HYBRID 需要 RSA 2048")
    return public


# SEC1 ECPrivateKey 仅编码标量和 SM2 曲线 OID，强制 OpenSSL 重新推导公钥。
_SM2_ORDER = int("FFFFFFFEFFFFFFFFFFFFFFFFFFFFFFFF7203DF6B21C6052B53BBF40939D54123", 16)
_SM2_SEC1_PREFIX = bytes.fromhex("30310201010420")
_SM2_PARAMETERS = bytes.fromhex("a00a06082a811ccf5501822d")
_SM2_SPKI_PREFIX = bytes.fromhex("3059301306072a8648ce3d020106082a811ccf5501822d034200")


def sm2_public(private):
    """Derive the uncompressed SM2 point without trusting an embedded public key."""
    if len(private) != 32 or not 0 < int.from_bytes(private, "big") < _SM2_ORDER:
        raise Problem("HYBRID SM2 标量越界")
    derived = openssl("pkey", "-inform", "DER", "-pubout", "-outform", "DER",
                      data=_SM2_SEC1_PREFIX + private + _SM2_PARAMETERS)
    if len(derived) != len(_SM2_SPKI_PREFIX) + 65 or not derived.startswith(_SM2_SPKI_PREFIX + b"\x04"):
        raise Problem("HYBRID 需要 SM2 未压缩公钥")
    return derived[len(_SM2_SPKI_PREFIX):]


KEY_FORMATS = {"RSA_AES256GCM": "SPKI_DER", "SM2_SM4GCM": "SM2_UNCOMPRESSED"}
PUBLIC_DERIVERS = {"RSA_AES256GCM": rsa_public, "SM2_SM4GCM": sm2_public}
_JWS_HEADER = b'{"alg":"ES256","typ":"ingot-keyset"}'
_RETIRED_KIDS = {"k-2026-07", "k-2026-08"}


def _b64url(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def _b64url_decode(value):
    if not value or any(ch not in "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_" for ch in value):
        raise ValueError("non-canonical base64url")
    raw = base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))
    if _b64url(raw) != value:
        raise ValueError("non-canonical base64url")
    return raw


def issue_manifest(active_kid, public_by_kid, suites):
    """Sign a fresh shared manifest for a new environment. Root private keys stay with the caller."""
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    if active_kid not in public_by_kid or set(suites) != set(public_by_kid):
        raise Problem("HYBRID 活动密钥或套件映射错误")
    roots = [ec.generate_private_key(ec.SECP256R1()) for _ in range(2)]
    not_before = int(time.time()) - 60
    keys = []
    for kid, public_b64 in public_by_kid.items():
        suite = suites[kid]
        if suite not in KEY_FORMATS or kid in _RETIRED_KIDS or not re.fullmatch(r"[A-Za-z0-9._-]{1,64}", kid):
            raise Problem("HYBRID kid 或套件无效")
        raw = base64.b64decode(public_b64, validate=True)
        keys.append({
            "kid": kid, "suite": suite, "keyFormat": KEY_FORMATS[suite],
            "publicKey": _b64url(raw), "status": "active" if kid == active_kid else "accept",
        })
    payload = json.dumps({
        "version": 1, "purpose": "transport-crypto", "audience": "shared", "generation": 1,
        "issuedAt": not_before, "notBefore": not_before, "expiresAt": not_before + 14 * 24 * 3600,
        "activeKid": active_kid, "keys": keys,
    }, separators=(",", ":")).encode()
    wire = "\n".join(_sign_jws(key, payload) for key in roots)
    pubs, privs = [], []
    for key in roots:
        pubs.append(base64.b64encode(key.public_key().public_bytes(
            serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)).decode())
        privs.append(base64.b64encode(key.private_bytes(
            serialization.Encoding.DER, serialization.PrivateFormat.PKCS8, serialization.NoEncryption())).decode())
    return wire, pubs, privs


def _sign_jws(private_key, payload):
    from cryptography.hazmat.primitives import hashes
    from cryptography.hazmat.primitives.asymmetric import ec, utils
    header = _b64url(_JWS_HEADER)
    body = _b64url(payload)
    der = private_key.sign(f"{header}.{body}".encode(), ec.ECDSA(hashes.SHA256()))
    r, s = utils.decode_dss_signature(der)
    return f"{header}.{body}.{_b64url(r.to_bytes(32, 'big') + s.to_bytes(32, 'big'))}"


def _unique_fields(fields):
    values = dict(fields)
    if len(values) != len(fields):
        raise ValueError("duplicate key-set field")
    return values


def manifest_issues(service, hybrid):
    """Return redacted reasons. A document without a key-set is not a manifest."""
    if not hybrid or ("key-set" not in hybrid and "key-pairs" not in hybrid):
        return []
    key_set = hybrid.get("key-set")
    if not isinstance(key_set, str) or key_set.count("\n") > 1 or key_set.startswith("\n") or key_set.endswith("\n"):
        return [f"{service}: key-set must be one or two compact JWS lines"]
    try:
        from cryptography.hazmat.primitives import hashes
        from cryptography.hazmat.primitives.asymmetric import ec, utils
        from cryptography.hazmat.primitives import serialization
    except ImportError:
        return [f"{service}: cryptography is required to verify the key-set"]
    pubs = []
    for root in hybrid.get("trusted-roots") or []:
        try:
            pub = serialization.load_der_public_key(base64.b64decode(str(root), validate=True))
            if not isinstance(pub, ec.EllipticCurvePublicKey) or not isinstance(pub.curve, ec.SECP256R1):
                return [f"{service}: trusted root must be P-256"]
            pubs.append(pub)
        except (ValueError, TypeError, binascii.Error):
            return [f"{service}: trusted root is not an EC SPKI"]
    if not pubs:
        return [f"{service}: trusted-roots missing"]
    payloads = []
    signers = set()
    for compact in key_set.split("\n"):
        verified = _verify_jws(compact, pubs, hashes, ec, utils)
        if verified is None:
            return [f"{service}: key-set signature does not match trusted-roots"]
        payload, signer = verified
        if signer in signers:
            return [f"{service}: dual signatures require different roots"]
        signers.add(signer)
        payloads.append(payload)
    if payloads[0] != payloads[-1]:
        return [f"{service}: dual-signed payloads differ"]
    try:
        document = json.loads(payloads[0].decode("utf-8"), object_pairs_hook=_unique_fields)
    except ValueError:
        return [f"{service}: key-set payload is not JSON"]
    fields = {"version", "purpose", "audience", "generation", "issuedAt", "notBefore", "expiresAt", "activeKid", "keys"}
    if not isinstance(document, dict) or set(document) != fields or not isinstance(document["activeKid"], str):
        return [f"{service}: invalid key-set fields"]
    issues = []
    now = int(time.time())
    try:
        issued, start, end = document["issuedAt"], document["notBefore"], document["expiresAt"]
        generation = document["generation"]
        if any(type(v) is not int for v in (issued, start, end, generation)) or not 1 <= generation < 2**53:
            return [f"{service}: invalid key-set generation or timestamps"]
        if not (0 <= issued <= start < end) or end - start > 2_592_000 or not (start <= now < end):
            issues.append(f"{service}: key-set time window is not acceptable")
        if (type(document["version"]) is not int or document["version"] != 1
                or document["purpose"] != "transport-crypto" or document["audience"] != "shared"):
            issues.append(f"{service}: key-set identity fields are not h2")
        if document.get("activeKid") != hybrid.get("active-kid"):
            issues.append(f"{service}: active-kid does not match the key-set")
        items = document["keys"]
    except (KeyError, TypeError, ValueError):
        return issues or [f"{service}: key-set payload is incomplete"]
    pairs = hybrid.get("key-pairs") or {}
    key_fields = {"kid", "suite", "keyFormat", "publicKey", "status"}
    if not isinstance(items, list) or not all(
            isinstance(i, dict) and set(i) == key_fields and isinstance(i["kid"], str)
            and re.fullmatch(r"[A-Za-z0-9._-]{1,64}", i["kid"]) for i in items):
        return [f"{service}: invalid key-set entries"]
    if (len(items) != len(pairs) or set(pairs) != {item["kid"] for item in items}
            or document["activeKid"] not in pairs):
        issues.append(f"{service}: key-pairs do not match the key-set")
    for item in items:
        kid = item.get("kid")
        if kid in _RETIRED_KIDS:
            issues.append(f"{service}: HYBRID {kid}: retired")
            continue
        pair = pairs.get(kid) or {}
        suite = str(pair.get("suite"))
        if (suite not in KEY_FORMATS or suite != item.get("suite")
                or KEY_FORMATS[suite] != item.get("keyFormat")):
            issues.append(f"{service}: HYBRID {kid}: suite does not match the key-set")
        if item.get("status") != ("active" if kid == document["activeKid"] else "accept"):
            issues.append(f"{service}: HYBRID {kid}: invalid key status")
        try:
            configured = base64.b64decode(str(pair.get("public-key", "")), validate=True)
            published = _b64url_decode(item["publicKey"])
        except (ValueError, TypeError, binascii.Error, KeyError):
            issues.append(f"{service}: HYBRID {kid}: public key is not canonical")
            continue
        if not hmac.compare_digest(configured, published):
            issues.append(f"{service}: HYBRID {kid}: manifest public key does not match")
    return issues


def _verify_jws(compact, pubs, hashes, ec, utils):
    parts = compact.split(".")
    if len(parts) != 3:
        return None
    try:
        if _b64url_decode(parts[0]) != _JWS_HEADER:
            return None
        signature = _b64url_decode(parts[2])
        payload = _b64url_decode(parts[1])
    except ValueError:
        return None
    if len(signature) != 64:
        return None
    der = utils.encode_dss_signature(int.from_bytes(signature[:32], "big"), int.from_bytes(signature[32:], "big"))
    signed = f"{parts[0]}.{parts[1]}".encode()
    for pub in pubs:
        try:
            pub.verify(der, signed, ec.ECDSA(hashes.SHA256()))
            return payload, pub.public_numbers()
        except Exception:
            continue
    return None


def validate_value(name, value):
    """Validate secret formats by purpose; diagnostics return reasons and never include input values."""
    if not value or PLACEHOLDER.search(value):
        return "missing or example placeholder"
    if name.startswith("FC1_") and name.endswith("PEER_SHA256") and not re.fullmatch("[0-9a-f]{64}", value):
        return "expected lower-case SHA-256 certificate fingerprint"
    if name.startswith("FC1_") and name.endswith("_ORIGIN"):
        try:
            url = urlsplit(value)
            if (not url.hostname or url.username is not None or url.password is not None
                    or url.path or url.query or url.fragment or url.port == 0
                    or url.scheme != "https" and not (url.scheme == "http" and url.hostname == "127.0.0.1")):
                return "expected internal HTTPS origin"
        except ValueError:
            return "invalid origin"
    if "HMAC_KEY" in name or (name.startswith("FC1_") and name.endswith("_KEY")) or name == "AUTH_LEDGER_INDEX_KEY" or name.startswith("AUTH_LEDGER_ENCRYPTION_KEY_"):
        try:
            key = base64.b64decode(value, validate=True)
        except (ValueError, binascii.Error):
            return "expected Base64"
        expected_exact = name == "AUTH_LEDGER_INDEX_KEY" or name.startswith("AUTH_LEDGER_ENCRYPTION_KEY_")
        if (expected_exact and len(key) != 32) or (not expected_exact and len(key) < 32):
            return "expected 32 bytes" if expected_exact else "expected at least 32 bytes"
    if name.startswith("CRYPTO_HYBRID_PRIVATE_KEY_"):
        try:
            key = base64.b64decode(value, validate=True)
        except (ValueError, binascii.Error):
            return "expected PKCS8 Base64"
        if not key.startswith(b"\x30") and len(key) != 32:
            return "expected PKCS8 or a 32-byte scalar"
    return None


def check(config_dir, env_dir, compose_env, services, process_env=False, group=None):
    """Check selected runtime inputs, return redacted issues, and perform no network or database operations."""
    common = {} if process_env else read_env(env_dir / "common.env")
    mode = (os.environ if process_env else common).get("AUDIT_MODE", DEFAULT_AUDIT_MODE)
    if services is None:
        services = services_for_mode(mode)
    compose = {} if process_env else interpolation(compose_env)
    environments, configs = {}, {}
    for service in services:
        values = dict(os.environ) if process_env else {**common, **read_env(env_dir / f"{service}.env")}
        if values.get("AUDIT_MODE", DEFAULT_AUDIT_MODE) != mode:
            return [f"{service}: 审计模式与 common.env 不一致"]
        if service == "iam" and not process_env:
            values["IAM_DATABASE"] = verify_iam(compose, values)
        environments[service] = values
        configs[service] = configuration(config_dir, service)
    return validate(configs, environments, group or config_dir.name)


def file_issues(environments):
    """Only compare services present in this preflight. Never print a value."""
    issues, seen, peers = [], {}, {}
    receivers = {"auth", "iam", "member", "file"} & environments.keys()
    isolated = {environments[s].get("FC1_ISOLATION_ENABLED", "false").lower() for s in receivers}
    if len(isolated) > 1 or not isolated.issubset({"true", "false"}):
        issues.append("FC1_ISOLATION_ENABLED: inconsistent or invalid")
    if "true" in isolated:
        pins = {}
        for service in sorted(receivers):
            values = environments[service]
            flag = "FC1_ENABLED" if service == "auth" else "FC1_BUSINESS_ENABLED"
            if values.get(flag, "false").lower() != "true":
                issues.append(f"{service}: isolation requires {flag}")
            for key, role in (("FC1_PEER_SHA256", "proxy" if service == "file" else "file"),
                              ("FC1_IAM_PEER_SHA256", "iam"), ("FC1_MEMBER_PEER_SHA256", "member")):
                if key in values and values[key] != pins.setdefault(role, values[key]):
                    issues.append(f"{service}: inconsistent {key}")
        if len(set(pins.values())) != len(pins):
            issues.append("FC1: certificate reused across roles")
    flags = set()
    management = set()
    sharing = set()
    for service in ("file", "member", "iam"):
        if service not in environments:
            continue
        values = environments[service]
        enabled = values.get("FC1_BUSINESS_ENABLED", "false").lower()
        flags.add(enabled)
        if service in ("iam", "file"):
            admin = values.get("FC1_MANAGEMENT_ENABLED", "false").lower()
            management.add(admin)
            shares = values.get("FC1_SHARING_ENABLED", "false").lower()
            sharing.add(shares)
            if shares == "true" and admin != "true":
                issues.append(f"{service}: FC1_SHARING_ENABLED requires FC1_MANAGEMENT_ENABLED")
            if admin == "true" and enabled != "true":
                issues.append(f"{service}: FC1_MANAGEMENT_ENABLED requires FC1_BUSINESS_ENABLED")
            if service == "file":
                spaces = values.get("FC1_SPACES_ENABLED", "false").lower()
                if spaces not in ("true", "false") or spaces == "true" and admin != "true":
                    issues.append("file: FC1_SPACES_ENABLED requires FC1_MANAGEMENT_ENABLED")
                for name in ("FC1_MIGRATION_ENABLED", "FC1_MULTIPART_ENABLED"):
                    flag = values.get(name, "false").lower()
                    if flag not in ("true", "false") or flag == "true" and spaces != "true":
                        issues.append(f"file: {name} requires FC1_SPACES_ENABLED")
                limit = values.get("FC1_SPACE_LIMIT_BYTES", "9007199254740991")
                if not re.fullmatch(r"[1-9][0-9]{0,15}", limit) or int(limit) > 9007199254740991:
                    issues.append("file: invalid FC1_SPACE_LIMIT_BYTES")
            cleanup = values.get("FC1_AUTOMATIC_CLEANUP", "false").lower()
            if service == "file" and (cleanup not in ("true", "false") or
                                      cleanup == "true" and admin != "true"):
                issues.append("file: FC1_AUTOMATIC_CLEANUP requires FC1_MANAGEMENT_ENABLED")
        if enabled != "true":
            continue
        if service == "file" and values.get("FC1_ENABLED", "false").lower() != "true":
            issues.append("file: FC1_BUSINESS_ENABLED requires FC1_ENABLED")
        for name, value in values.items():
            if not name.startswith("FC1_") or not name.endswith("_KEY") or validate_value(name, value):
                continue
            key = base64.b64decode(value, validate=True)
            if key != peers.setdefault(name, key):
                issues.append(f"{service}: {name}: differs from peer environment")
            if name != seen.setdefault(key, name):
                issues.append(f"{service}: {name}: reused key")
    if len(sharing) > 1 or not sharing.issubset({"true", "false"}):
        issues.append("FC1_SHARING_ENABLED: inconsistent or invalid")
    if len(management) > 1 or not management.issubset({"true", "false"}):
        issues.append("FC1_MANAGEMENT_ENABLED: inconsistent or invalid")
    if len(flags) > 1 or not flags.issubset({"true", "false"}):
        issues.append("FC1_BUSINESS_ENABLED: inconsistent or invalid")
    gateway = environments.get("gateway", {})
    if gateway.get("FC1_ENABLED", "false").lower() != "false" or gateway.get("FC1_EDGE_SECRET"):
        issues.append("gateway: remove legacy file entry and proxy secret")
    listeners = []
    for service in ("auth", "file"):
        values = environments.get(service, {})
        if values.get("FC1_ENABLED", "false").lower() != "true":
            continue
        entry = values.get("FILE_ENTRY_AUTHORITY_HMAC_KEY")
        if entry:
            listeners.append(entry)
            if any(v == entry for k, v in values.items() if k != "FILE_ENTRY_AUTHORITY_HMAC_KEY"
                   and (k.endswith("_KEY") or k == "FC1_EDGE_SECRET")):
                issues.append(f"{service}: file entry signing key must be independent")
    if len(set(listeners)) > 1:
        issues.append("file: FILE_ENTRY_AUTHORITY_HMAC_KEY differs from file Auth")
    return issues


AUDIT_KEYS = {"iam": "AUDIT_IAM_KEY", "file": "AUDIT_FILE_KEY"}
AUDIT_CREDENTIALS = {*AUDIT_KEYS.values(), "AUDIT_DATABASE_USER", "AUDIT_DATABASE_PASSWORD"}


def audit_issues(environments):
    issues = []
    if len({row.get("AUDIT_MODE", DEFAULT_AUDIT_MODE) for row in environments.values()}) > 1:
        issues.append("各服务的 AUDIT_MODE 必须一致")
    for service, values in environments.items():
        mode = values.get("AUDIT_MODE", DEFAULT_AUDIT_MODE)
        if mode not in AUDIT_MODES or service not in AUDIT_MODES[mode] or "INGOT_AUDIT_MODE" in values:
            issues.append(f"{service}: AUDIT_MODE 与服务范围不一致")
        allowed = set()
        if mode == "CENTRAL":
            if service == "audit":
                allowed = AUDIT_CREDENTIALS
            elif service in AUDIT_KEYS:
                allowed = {AUDIT_KEYS[service]}
        if allowed != AUDIT_CREDENTIALS.intersection(values) or any(
                validate_value(k, values.get(k, "")) for k in allowed):
            issues.append(f"{service}: 集中审计凭据缺失或超出范围")
        for source, name in AUDIT_KEYS.items():
            if name not in allowed:
                continue
            value = values.get(name, "")
            if not re.fullmatch(r"[!-~]{32,}", value) or (
                    service == "audit" and source in environments and value != environments[source].get(name)):
                issues.append(f"{service}: {name} 无效或与来源不符")
        if service == "audit" and values.get("AUDIT_IAM_KEY") == values.get("AUDIT_FILE_KEY"):
            issues.append("audit: 来源密钥不能相同")
    return issues


def password_storage_issues(configs, environments):
    """Only the account model is supported by the current services."""
    issues = []
    for service in sorted({"iam", "auth"} & environments.keys()):
        documents = configs[service][1]
        configured = effective_field(documents, ("ingot", "security", "password-storage"))
        env = environments[service]
        if configured == "${INGOT_PASSWORD_STORAGE:TARGET}":
            configured = env.get("INGOT_PASSWORD_STORAGE", "TARGET")
        elif "INGOT_PASSWORD_STORAGE" in env:
            issues.append(f"{service}: INGOT_PASSWORD_STORAGE is not referenced by ingot.security.password-storage")
        value = env.get("INGOT_SECURITY_PASSWORD_STORAGE", configured)
        if value != "TARGET":
            issues.append(f"{service}: missing or invalid ingot.security.password-storage")
    return issues


def projection_issues(configs, environments):
    """Reject requests to recreate the retired session projection producer."""
    issues = []
    if "auth" in environments:
        env = environments["auth"]
        key = "INGOT_LEDGER_PROJECTION_WRITES_ENABLED"
        writes = effective_field(configs["auth"][1], ("ingot", "security", "ledger", "projection-writes-enabled"), False)
        if writes == "${INGOT_LEDGER_PROJECTION_WRITES_ENABLED:false}":
            writes = env.get(key, "false")
        elif key in env:
            issues.append("auth: projection-writes-enabled does not reference its override")
        if str(env.get("INGOT_SECURITY_LEDGER_PROJECTIONWRITESENABLED", writes)).lower() != "false":
            issues.append("auth: projection-writes-enabled must be false")
    return issues


def group_concurrency_issues(configs, environments):
    """Validate each effective IAM limit, including fixed snapshots and scoped overrides."""
    if "iam" not in environments:
        return []
    env = environments["iam"]
    invalid = ["iam: expected 1 <= group-search-concurrency <= group-filter-concurrency <= 12"]
    limits = []
    for kind, default in (("filter", 12), ("search", 6)):
        name = f"group-{kind}-concurrency"
        key = "INGOT_IAM_" + name.upper().replace("-", "_")
        value = effective_field(configs["iam"][1], ("ingot", "iam", name), default)
        if value == "${" + key + ":" + str(default) + "}":
            value = env.get(key, default)
        elif key in env:
            return invalid
        if not re.fullmatch(r"[1-9]|1[0-2]", str(value)):
            return invalid
        limits.append(int(value))
    return invalid if limits[1] > limits[0] else []


def valid_outbox_batches(value):
    return re.fullmatch(r"[1-9]|10", str(value)) is not None


def retention_binding_issues(configs, environments):
    """Compare the IAM confirmation target with the selected Auth ledger, without printing either ID."""
    path = ("ingot", "security", "retention")

    def flag(service, name):
        override = "INGOT_SECURITY_RETENTION_" + name.replace("-", "").upper()
        value = environments[service].get(override, effective_field(configs[service][1], (*path, name), False))
        return str(value).lower()

    if "auth" in environments:
        count = effective_field(configs["auth"][1], (*path, "outbox-batches"), 1)
        if not valid_outbox_batches(environments["auth"].get("INGOT_SECURITY_RETENTION_OUTBOXBATCHES", count)):
            return ["auth: invalid retention.outbox-batches"]

    statuses = {s: flag(s, "confirmation-enabled") for s in ("auth", "iam") if s in environments}
    if any(value not in {"true", "false"} for value in statuses.values()):
        return ["Auth/IAM: invalid retention.confirmation-enabled"]
    proofs = {s: flag(s, "proof-writes-enabled") for s in statuses}
    if any(value not in {"true", "false"} for value in proofs.values()):
        return ["Auth/IAM: invalid retention.proof-writes-enabled"]
    sender = statuses.get("auth") == "true"
    if sender and proofs["auth"] != "true":
        return ["auth: confirmation-enabled requires proof-writes-enabled"]
    if "iam" not in environments:
        return []
    receiver = statuses["iam"]
    if sender and receiver != "true":
        return ["Auth/IAM: confirmation-enabled requires an enabled IAM receiver"]
    peer = environments["iam"].get("INGOT_SECURITY_RETENTION_AUTHINCARNATION",
                                   effective_field(configs["iam"][1], (*path, "auth-incarnation")))
    if receiver == "false" and peer in (None, "REPLACE_WITH_INITIALIZED_LEDGER_INCARNATION"):
        return []
    if not isinstance(peer, str) or not re.fullmatch(r"[A-Za-z0-9_-]{16,64}", peer) or PLACEHOLDER.search(peer):
        return ["iam: invalid retention.auth-incarnation"]
    if "auth" in environments:
        ledger = effective_field(configs["auth"][1], ("ingot", "security", "ledger", "incarnation"))
        if environments["auth"].get("INGOT_SECURITY_LEDGER_INCARNATION", ledger) != peer:
            return ["Auth/IAM: retention.auth-incarnation differs from ledger.incarnation"]
    return []


def validate(configs, environments, group):
    """Same checks for staged, file and process inputs."""
    # 对照导入快照解析实际缺省值，环境显式覆盖优先，不能由未传开关跳过材料校验。
    resolved = {}
    for service, values in environments.items():
        text, _ = configs[service]
        defaults = dict(re.findall(r"\$\{(FC1_[A-Z_]*ENABLED):(true|false)\}", text))
        resolved[service] = {**defaults, **values}
    environments = resolved
    issues = file_issues(environments) + audit_issues(environments) + password_storage_issues(configs, environments)
    issues.extend(retention_binding_issues(configs, environments))
    issues.extend(group_concurrency_issues(configs, environments))
    issues.extend(projection_issues(configs, environments))
    checked = lru_cache(maxsize=128)(validate_value)
    pairs = set()
    services = environments.keys()
    for service, values in environments.items():
        text, documents = configs[service]
        if effective_field(documents, ("ingot", "audit", "mode")) != AUDIT_MODE_REFERENCE:
            issues.append(f"{service}: 公共审计模式须引用 {AUDIT_MODE_REFERENCE}")
        if service == "file" and values.get("FC1_ENABLED", "false").lower() == "true":
            if effective_field(documents, ("ingot", "security", "file-entry-policy-version"), None) != "fc1-v1":
                issues.append("file: missing shared entry security policy fc1-v1")
        if service in {"auth", "iam"}:
            issue = storage_mode_issue(documents, values)
            if issue:
                issues.append(f"{service}: {issue}")
        for name in sorted(required_names(text, values, service, documents)):
            reason = checked(name, values.get(name, ""))
            if reason:
                issues.append(f"{service}: {name}: {reason}")
        actual_group = values.get("NACOS_GROUP")
        if actual_group and actual_group != group and group in {"DEV_GROUP", "TEST_GROUP", "PROD_GROUP"}:
            issues.append(f"{service}: NACOS_GROUP: differs from selected configuration directory")
        if service == "auth":
            ledger = documents[-2].get("ingot", {}).get("security", {}).get("ledger", {})
            incarnation = str(ledger.get("incarnation", ""))
            if not incarnation or PLACEHOLDER.search(incarnation):
                issues.append("auth: ledger.incarnation: replace with the initialized control record value in Nacos")
            if ledger.get("current-key-id") not in ledger.get("encryption-keys", {}):
                issues.append("auth: ledger.current-key-id: absent from encryption-keys")
        for document in documents:
            hybrid = document.get("ingot", {}).get("security", {}).get("crypto", {}).get("hybrid", {})
            for kid, pair in hybrid.get("key-pairs", {}).items():
                reference = REQUIRED.fullmatch(str(pair.get("private-key", "")))
                if reference is None:
                    issues.append(f"{service}: HYBRID {kid}: private key must reference a process variable")
                    continue
                name = reference[1]
                if not shutil.which("openssl"):
                    issues.append(f"{service}: OpenSSL required for HYBRID pairing")
                    continue
                if checked(name, values.get(name, "")):
                    continue
                suite = str(pair.get("suite"))
                identity = (suite, values[name], str(pair.get("public-key", "")))
                if identity in pairs:
                    continue
                private = base64.b64decode(values[name], validate=True)
                if suite not in PUBLIC_DERIVERS:
                    issues.append(f"{service}: HYBRID {kid}: unknown suite")
                    continue
                try:
                    public = base64.b64decode(pair.get("public-key", ""), validate=True)
                    matches = hmac.compare_digest(PUBLIC_DERIVERS[suite](private), public)
                except (Problem, subprocess.TimeoutExpired, OSError, ImportError):
                    issues.append(f"{service}: HYBRID {kid}: check {suite} key material and OpenSSL support")
                    continue
                except (ValueError, TypeError, binascii.Error):
                    matches = False
                if not matches:
                    issues.append(f"{service}: HYBRID {kid}: public/private key pair does not match")
                else:
                    pairs.add(identity)
            issues.extend(manifest_issues(service, hybrid))
    if "auth" in environments:
        for service in services:
            if service in ("auth", "audit"):
                continue
            name = service.upper() + "_AUTHORITY_HMAC_KEY"
            left, right = environments["auth"].get(name, ""), environments[service].get(name, "")
            if left and right and not hmac.compare_digest(left, right):
                issues.append(f"{service}: {name}: differs from Auth registration environment")
        if "iam" in environments:
            for name in ("AUTH_MUTATION_HMAC_KEY", "IAM_MUTATION_HMAC_KEY"):
                left, right = environments["auth"].get(name, ""), environments["iam"].get(name, "")
                if left and right and not hmac.compare_digest(left, right):
                    issues.append(f"iam: {name}: differs from peer environment")
    return issues


def catalog():
    """Emit the complete variable-name/source/consumer catalog without evaluating or printing secret values."""
    rows = {STORAGE_MODE_ENV: {"services": {"auth", "iam"}, "required": set()}}
    for env in ("dev", "test", "prod"):
        group = env.upper() + "_GROUP"
        for service in ALL_SERVICES:
            _, app = profile(service, env)
            text, _ = configuration(ROOT / "nacos" / group, service)
            required = set(REQUIRED.findall(app + text))
            for name in REFERENCE.findall(app + text):
                row = rows.setdefault(name, {"services": set(), "required": set()})
                row["services"].add(service)
                if name in required:
                    row["required"].add(env)
    for source, name in AUDIT_KEYS.items():
        rows[name] = {"services": {source, "audit"}, "required": set()}
    conditions = {
        "AUDIT_MODE": "可选，默认 LOCAL。CENTRAL 全量交付包含 audit",
        **{k: "仅 CENTRAL 必填，由 Setup 按服务分发" for k in AUDIT_CREDENTIALS},
        "NACOS_SERVER_ADDR": "DEV 可沿用本机默认，TEST/PROD 准备工具要求显式填写",
        "DRUID_USERNAME": "启用控制台时必填",
        "DRUID_PASSWORD": "启用控制台时必填",
        "INITIAL_PASSWORD_FIXED_VALUE": "FIXED 时必填",
        STORAGE_MODE_ENV: "可选实例覆盖，默认读对应 Group 的显式拓扑",
    }
    print("| 变量 | 消费服务 | 条件 |")
    print("|---|---|---|")
    for name, row in sorted(rows.items()):
        required = row["required"]
        rule = "可选覆盖"
        if required:
            rule = "必填" if len(required) == 3 else "/".join(sorted(required)) + " 必填"
        print(f"| `{name}` | {', '.join(sorted(row['services']))} | {conditions.get(name, rule)} |")
    print("\n版本化变量按所选快照的全部现役及历史映射准备。控制台与固定初始密码凭据只分发给启用该功能的进程。")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--group", choices=("DEV_GROUP", "TEST_GROUP", "PROD_GROUP"), default="DEV_GROUP")
    parser.add_argument("--config-dir", type=Path, help="matching YAML snapshot to publish or exported from Nacos")
    parser.add_argument("--env-dir", type=Path)
    parser.add_argument("--compose-env", type=Path, default=Path(__file__).parent / ".env")
    parser.add_argument("--service", choices=ALL_SERVICES, action="append", help="repeat to select services; default all enabled services")
    parser.add_argument("--process-env", action="store_true", help="check this process environment, e.g. terminal/IDE launcher")
    parser.add_argument("--catalog", action="store_true", help="print complete variable-name catalog only")
    args = parser.parse_args(argv)
    try:
        if args.catalog:
            catalog()
            return 0
        if args.config_dir and args.config_dir.name in ("DEV_GROUP", "TEST_GROUP", "PROD_GROUP") and args.config_dir.name != args.group:
            raise Problem("--group 与 --config-dir 不匹配")
        folder = None if args.process_env else runtime_dir(interpolation(args.compose_env), args.env_dir)
        issues = check(args.config_dir or ROOT / "nacos" / args.group, folder,
                       args.compose_env, args.service, args.process_env, args.group)
    except Problem as failure:
        print(failure, file=sys.stderr)
        return 1
    except (OSError, ValueError, yaml.YAMLError, subprocess.SubprocessError, TypeError, AttributeError) as failure:
        # Exception text from a YAML parser may contain secret content; expose only its type.
        print(f"Configuration input unavailable or invalid: {type(failure).__name__}", file=sys.stderr)
        return 2
    if issues:
        print("Environment preflight failed (names/reasons only):", file=sys.stderr)
        for issue in issues:
            print(f"- {issue}", file=sys.stderr)
        return 1
    print("Environment references/formats and available local pairing checks: PASS. Live Nacos values, database readiness and service health still require actual verification.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
