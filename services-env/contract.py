"""Test fixtures only. An independent reading of the configuration contract, used by test_setup.py
to build matched material and snapshots without going through the environment tool under test."""
import base64
import hashlib
import json
from pathlib import Path
import re
import secrets
import sys
import uuid

ROOT = Path(__file__).resolve().parents[1]
DEPLOY = ROOT / "deploy/services"
GROUPS = {env: env.upper() + "_GROUP" for env in ("dev", "test", "prod")}

sys.path.insert(0, str(DEPLOY))
import preflight as pf
from runtime_env import SERVICES, require

yaml = pf.yaml
module = pf.module
load = pf.load_yaml
PLACE = "REPLACE_WITH_INITIALIZED_LEDGER_INCARNATION"
LEDGER = ("ingot", "security", "ledger")
RETENTION = ("ingot", "security", "retention")
HYBRID = ("ingot", "security", "crypto", "hybrid")
HMAC = {s.upper() + "_AUTHORITY_HMAC_KEY" for s in SERVICES if s != "auth"}
HMAC.update(("AUTH_MUTATION_HMAC_KEY", "IAM_MUTATION_HMAC_KEY"))


def at(obj, path):
    for key in path:
        obj = obj[key]
    return obj


def digest(text):
    return hashlib.sha256(text.encode()).hexdigest()


def reference(value, prefix):
    match = pf.REQUIRED.fullmatch(str(value))
    require(match and match[1].startswith(prefix), f"请核对 {prefix} 变量引用")
    return match[1]


def replace_scalars(text, updates):
    """Use YAML node offsets so comments, formatting and unrelated values survive."""
    root = yaml.compose(text, Loader=yaml.SafeLoader)
    edits = []
    for path, value in updates.items():
        node = root
        for key in path:
            if isinstance(key, int):
                node = node.value[key]
            else:
                node = next(v for k, v in node.value if k.value == key)
        require(isinstance(node, yaml.ScalarNode), "目标 YAML 字段必须是标量")
        edits.append((node.start_mark.index, node.end_mark.index, json.dumps(value)))
    for start, end, value in sorted(edits, reverse=True):
        text = text[:start] + value + text[end:]
    return text


def required_fields(template, actual, path):
    if isinstance(template, str) and any(
            re.search(r"PASSWORD|SECRET|ACCESS_KEY|FC1_[A-Z_]+_KEY|HMAC_KEY|CRYPTO_AES|IAM_DATABASE", name)
            for name in pf.REFERENCE.findall(template)):
        require(isinstance(actual, str) and (actual == template or "IAM_DATABASE" in template and "$" + "{IAM_DATABASE}" in actual),
                ".".join(map(str, path)) + " 请保留模板中的环境引用")
    if not isinstance(template, dict) or path[-1] in ("key-pairs", "encryption-keys"):
        return
    for key, value in template.items():
        require(isinstance(actual, dict) and key in actual, ".".join(map(str, (*path, key))) + " 缺失，请对照模板合并")
        required_fields(value, actual[key], (*path, key))


class Contract:
    def __init__(self, env, source):
        self.env, self.group, self.source = env, GROUPS[env], source
        require(source.name not in GROUPS.values() or source.name == self.group, "快照 Group 与 --env 不符")
        template = ROOT / "nacos" / self.group
        names = sorted(p.name for p in template.glob("*.yml"))
        require(len(names) == 14, "仓库模板必须有 14 个 Data ID")
        self.text, self.docs, registered = {}, {}, {}
        for name in names:
            path = source / name
            require(path.is_file() and not path.is_symlink(), f"请补齐快照 {path}")
            self.text[name] = path.read_bytes().decode()
            self.docs[name] = load(self.text[name], name)
            standard = load((template / name).read_text(), name)
            required_fields(standard, self.docs[name], (name,))
            registered[name] = set(pf.REFERENCE.findall(json.dumps(standard)))
        self.fingerprint = digest(json.dumps(self.text, sort_keys=True))
        self.ledger = at(self.docs["in-service-auth.yml"], LEDGER)
        self.hybrid = at(self.docs["in-security-crypto.yml"], HYBRID)
        ring, pairs = self.ledger["encryption-keys"], self.hybrid["key-pairs"]
        require(self.ledger["current-key-id"] in ring and self.hybrid["active-kid"] in pairs,
                "请核对 current-key-id、active-kid 与历史版本")
        self.ring = {k: reference(v, "AUTH_LEDGER_ENCRYPTION_KEY_") for k, v in ring.items()}
        self.pairs = {k: reference(v["private-key"], "CRYPTO_HYBRID_PRIVATE_KEY_") for k, v in pairs.items()}
        self.suites = {k: v.get("suite") for k, v in pairs.items()}
        require(all(suite in pf.KEY_FORMATS for suite in self.suites.values()), "请核对传输密钥 suite")
        self.keys = HMAC | {"AUTH_LEDGER_INDEX_KEY"} | set(self.ring.values()) | set(self.pairs.values())
        require(len(self.keys) == len(HMAC) + 1 + len(ring) + len(pairs), "不同版本须独立引用")
        require(reference(self.ledger["index-key"], "AUTH_LEDGER_INDEX_KEY") == "AUTH_LEDGER_INDEX_KEY",
                "请核对 ledger.index-key")
        self.profiles = {s: pf.profile(s, env) for s in SERVICES}
        self.allowed = {}
        for s, (imports, app) in self.profiles.items():
            refs = set(pf.REFERENCE.findall(app + json.dumps([self.docs[n] for n in imports])))
            known = set(pf.REFERENCE.findall(app)).union(*(registered[n] for n in imports))
            require(not refs - known - self.keys, f"{s} 快照含未登记或越权变量，请对照模板")
            if s in ("auth", "iam"):
                refs.add(pf.STORAGE_MODE_ENV)
            expected = {s.upper() + "_AUTHORITY_HMAC_KEY"}
            if s == "auth":
                expected = self.keys - set(self.pairs.values())
            if s == "iam":
                expected.update(("AUTH_MUTATION_HMAC_KEY", "IAM_MUTATION_HMAC_KEY"))
            if s in ("iam", "member", "bff"):
                expected.update(self.pairs.values())
            require(refs & self.keys == expected, f"{s} 应用材料引用与服务职责不符")
            self.allowed[s] = refs
            # A later service document may override storage mode, but cannot replace the shared key contract.
            security = self.docs[f"in-service-{s}.yml"]["ingot"]["security"]
            if s != "auth":
                require(set(security.get("ledger", {})) <= {"storage-mode"}, f"{s} 请核对额外账本覆盖")
            hybrid = security.get("crypto", {}).get("hybrid", {})
            if s in ("bff", "iam", "member"):
                require(set(hybrid) == {"gateway-prefix"}, f"{s} 服务文件只允许覆盖 gateway-prefix")
                expected = {"iam": "/iam", "member": "/member", "bff": ""}[s]
                require(hybrid["gateway-prefix"] == expected, f"{s} gateway-prefix 与网关入口不符")
            else:
                require(not hybrid, f"{s} 请勿覆盖 HYBRID")
        self.check_roles()
        self.names = set.union(*self.allowed.values())

    def check_roles(self):
        security = {s: self.docs[f"in-service-{s}.yml"]["ingot"]["security"] for s in SERVICES}
        callers = security["auth"]["session-authority"]["callers"]
        ordinary = set(SERVICES) - {"auth"}
        require(set(callers) == ordinary | {"file-entry"}, "请核对 Auth callers")
        entry = callers["file-entry"]
        channel = self.docs["in-service-file.yml"]["ingot"]["file-channel"]
        require(entry["role"] == "FILE_ENTRY" and
                entry["secret"] == channel["entry-secret"] == "${FILE_ENTRY_AUTHORITY_HMAC_KEY:}",
                "文件通道身份、角色或引用与 Auth 不匹配")
        for s in sorted(ordinary):
            caller = callers[s]
            client = security[s]["session-authority"]
            role = s.upper() if s in ("bff", "gateway") else "RESOURCE"
            require(client["client-id"] == s and caller["role"] == role and
                    caller["secret"] == client["client-secret"] == "$" + "{" + s.upper() + "_AUTHORITY_HMAC_KEY}",
                    f"{s} 身份、角色或引用与 Auth 不匹配")
        for s, peer in (("auth", "iam"), ("iam", "auth")):
            client = security[s]["mutation-peer"]
            require(client["client-id"] == s + "-mutation" and
                    security[peer]["mutation-peer"]["callers"].get(client["client-id"]) ==
                    client["client-secret"] == "$" + "{" + s.upper() + "_MUTATION_HMAC_KEY}",
                    f"{s} mutation-peer 不匹配")

    def assignments(self, inputs):
        """Resolve ordinary and service-specific inputs before comparing independent sources."""
        result = {s: {} for s in SERVICES}
        for key in sorted(inputs, key=lambda k: "__" in k):
            prefix, sep, name = key.rpartition("__")
            targets = [s for s in SERVICES if name in self.allowed[s] and (not sep or prefix == s.upper())]
            require(targets and name not in self.keys and not (sep and name in ("NACOS_GROUP", "NACOS_NAMESPACE")),
                    f"inputs.env {key} 未登记或不允许覆盖，请查变量目录")
            require(not pf.PLACEHOLDER.search(inputs[key]), f"inputs.env {key} 请替换占位")
            if not inputs[key]:
                require(not sep, f"inputs.env {key} 请填写或删除覆盖")
                continue
            for s in targets:
                result[s][name] = inputs[key]
        return result

    def expand(self, inputs):
        result = self.assignments(inputs)
        for s, values in result.items():
            imports, _ = self.profiles[s]
            conditions = pf.conditional_credentials([self.docs[n] for n in imports], values)
            for name, enabled in conditions.items():
                if not enabled:
                    values.pop(name, None)
            values.setdefault("NACOS_GROUP", self.group)
            values.setdefault("NACOS_NAMESPACE", "ingot")
            if self.env == "dev":
                values.setdefault("NACOS_SERVER_ADDR", "localhost:8848,localhost:18848,localhost:28848")
            require(values["NACOS_GROUP"] == self.group, f"{s} NACOS_GROUP 与 --env 不符")
        return result

    def generate(self):
        require(self.env == "dev" and self.ledger["incarnation"] == PLACE, "只允许从未指定实例的独立 DEV 模板新建")
        keys = {}
        suites = {name: self.suites[kid] for kid, name in self.pairs.items()}
        for name in sorted(self.keys):
            if suites.get(name) == "SM2_SM4GCM":
                raw = (1 + secrets.randbelow(pf._SM2_ORDER - 1)).to_bytes(32, "big")
            elif suites.get(name) == "RSA_AES256GCM":
                pem = pf.openssl("genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048")
                raw = pf.openssl("pkcs8", "-topk8", "-nocrypt", "-outform", "DER", data=pem)
            else:
                raw = secrets.token_bytes(32)
            keys[name] = base64.b64encode(raw).decode()
        material = self.material(uuid.uuid4().hex, keys, True)
        material["template_public"] = {k: digest(p["public-key"]) for k, p in self.hybrid["key-pairs"].items()}
        return material

    def material(self, incarnation, keys, fresh=False):
        return dict(env=self.env, incarnation=incarnation, keys=keys, generated=fresh,
                    ledger_versions=self.ring, hybrid_versions=self.pairs,
                    config_dir=str(self.source), digest=self.fingerprint)

    def render(self, material):
        keys, incarnation = material["keys"], material["incarnation"]
        require(material["env"] == self.env and re.fullmatch(r"[A-Za-z0-9_-]{16,64}", str(incarnation)),
                "secrets.json 环境或 incarnation 不合法，请恢复匹配材料")
        require(material["ledger_versions"] == self.ring and material["hybrid_versions"] == self.pairs,
                "版本映射变化，请核对历史材料，准备流程不轮换")
        require(set(keys) == self.keys, "secrets.json 请核对缺失或多余变量 " + ", ".join(sorted(set(keys) ^ self.keys)))
        for name, value in keys.items():
            require(isinstance(value, str) and not pf.validate_value(name, value), f"secrets.json {name} 缺失或格式错误")
        require(len({base64.b64decode(v) for v in keys.values()}) == len(keys), "不同用途或版本不能复用密钥")
        text = self.text.copy()
        fresh = material.get("generated") and self.source == (ROOT / "nacos/DEV_GROUP").resolve() and self.env == "dev"
        original = self.ledger["incarnation"]
        require(original == incarnation or original == PLACE and (fresh or material.get("provision", False)),
                "快照 incarnation 与材料不一致，请核对原实例")
        retention = at(self.docs["in-service-iam.yml"], RETENTION)
        auth = at(self.docs["in-service-auth.yml"], RETENTION)
        require(pf.valid_outbox_batches(auth.get("outbox-batches", 1)), "请核对 auth retention.outbox-batches")
        receiver = retention["confirmation-enabled"]
        if auth["confirmation-enabled"]:
            require(receiver is True and auth["proof-writes-enabled"] is True, "启用 Auth 确认需同时开启投递证明和 IAM 接收")
        peer = retention["auth-incarnation"]
        require(peer == incarnation or peer == PLACE and (original == PLACE or receiver is False),
                "请核对 IAM retention.auth-incarnation 与 Auth 账本实例")
        if original == PLACE:
            if peer == PLACE:
                name = "in-service-iam.yml"
                text[name] = replace_scalars(text[name], {(*RETENTION, "auth-incarnation"): incarnation})
            name = "in-service-auth.yml"
            text[name] = replace_scalars(text[name], {(*LEDGER, "incarnation"): incarnation})
        updates = {}
        publics = {}
        for kid, name in self.pairs.items():
            derive = pf.PUBLIC_DERIVERS[self.suites[kid]]
            public = base64.b64encode(derive(base64.b64decode(keys[name], validate=True))).decode()
            publics[kid] = public
            old = self.hybrid["key-pairs"][kid]["public-key"]
            if old != public:
                original_template = fresh and material.get("template_public", {}).get(kid) == digest(old)
                require(original_template or material.get("provision", False) and old == "REPLACE_WITH_PUBLIC_KEY",
                        f"{name} 与已有公钥不匹配，请恢复配套材料")
                updates[(*HYBRID, "key-pairs", kid, "public-key")] = public
        if updates:
            if material.get("h2_public") == publics and isinstance(material.get("h2_wire"), str):
                wire, roots = material["h2_wire"], material["h2_root_public"]
            else:
                wire, roots, private_roots = pf.issue_manifest(self.hybrid["active-kid"], publics, self.suites)
                material["h2_public"] = dict(publics)
                material["h2_wire"] = wire
                material["h2_root_public"] = roots
                material["h2_roots"] = private_roots
            updates[(*HYBRID, "key-set")] = wire
            updates[(*HYBRID, "trusted-roots", 0)] = roots[0]
            updates[(*HYBRID, "trusted-roots", 1)] = roots[1]
        name = "in-security-crypto.yml"
        text[name] = replace_scalars(text[name], updates)
        issues = pf.manifest_issues("HYBRID", at(load(text[name], name), HYBRID))
        require(not issues, ", ".join(issues))
        return text

    def validate(self, text, environments):
        docs = {name: load(value, name) for name, value in text.items()}
        configs = {}
        for s, values in environments.items():
            imports, app = self.profiles[s]
            documents = [docs[n] for n in imports]
            configs[s] = (app + json.dumps(documents), documents)
            require(values.get("NACOS_GROUP", self.group) == self.group, f"{s} NACOS_GROUP 错误")
            require(values.get("SPRING_PROFILES_ACTIVE", self.env) == self.env, f"{s} profile 冲突")
            for name in ("JAVA_OPTS", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"):
                for prop, value in re.findall(r"-D([\w.-]+)=([^\s]+)", values.get(name, "")):
                    if prop == "spring.profiles.active":
                        require(value == self.env, f"{s} {name} profile 冲突")
                    else:
                        require(not prop.startswith(("ingot.", "spring.")), f"{s} {name} 存在未核对的配置覆盖")
            require(not values.get("SPRING_APPLICATION_JSON"), f"{s} 请移除额外 Spring JSON 覆盖")
            if s == "iam":
                require(re.fullmatch(r"[A-Za-z0-9_-]+", values.get("IAM_DATABASE", "")),
                        "inputs.env 请显式核对 IAM_DATABASE")
            if s == "auth":
                require(re.fullmatch(r"[A-Za-z0-9_-]{16,64}", str(at(docs["in-service-auth.yml"], LEDGER)["incarnation"]))
                        and not pf.PLACEHOLDER.search(str(at(docs["in-service-auth.yml"], LEDGER)["incarnation"])),
                        "请核对 Auth incarnation")
        issues = pf.validate(configs, environments, self.group)
        require(not issues, "\n".join(issues))
