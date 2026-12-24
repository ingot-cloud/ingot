"""验证交付配置和服务级运行材料，在私有目录中生成不可变候选版本。"""
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import socket
import subprocess
import tarfile
import tempfile
from urllib.parse import urlsplit

import yaml

FIELD_SERVICES = {"iam", "member"}
FIELD_MOUNT = "/run/ingot/field-keys.json"
CREDENTIAL = Path("/credential")
EXTERNAL = Path("/input")


class Invalid(Exception):
    """可以安全展示给操作者的错误。"""


class Unavailable(Invalid):
    """现场接口或读取权限不可用，允许提交独立复验材料。"""


def need(ok, why):
    if not ok:
        raise Invalid(why)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def filehash(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def key(value):
    return digest(json.dumps(value, sort_keys=True, separators=(",", ":")).encode())


def read(path):
    return json.loads(path.read_text())


def write(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as stream:
        stream.write((json.dumps(value, sort_keys=True, indent=2) + "\n").encode())
        stream.flush()
        os.fsync(stream.fileno())
    os.replace(stream.name, path)
    fd = os.open(path.parent, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def protected_file(root, name):
    path = root / name
    need(
        path.resolve() == path
        and path.is_file()
        and path.stat().st_uid == os.getuid()
        and path.stat().st_mode & 0o077 == 0,
        "配置文件路径、所有者或权限错误 " + name,
    )
    return path


def unique_object(pairs):
    result = dict(pairs)
    need(len(result) == len(pairs), "私有配置包含重复属性")
    return result


def field_name(service):
    need(service in FIELD_SERVICES, "未知字段密钥服务")
    return f"field-keys/{service}.json"


def field_history(root, service, env, variables):
    """与准备端 FieldKeyRings 同步校验。记录仅保留域内版本和不可逆摘要。"""
    error = "字段密钥格式、权限或作用域不符 " + service
    path = protected_file(root, field_name(service))
    for directory in (root, path.parent):
        need(directory.stat().st_uid == os.getuid() and directory.stat().st_mode & 0o077 == 0, error)
    need(path.stat().st_nlink == 1 and path.stat().st_size <= 65536, error)

    def identifier(value):
        need(isinstance(value, str) and re.fullmatch("[A-Za-z0-9_-]{1,64}", value), error)
        return value

    def fingerprint(value, length):
        need(isinstance(value, str), error)
        raw = base64.b64decode(value, validate=True)
        need(len(raw) == length and base64.b64encode(raw).decode() == value, error)
        return digest(raw)

    try:
        ring = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique_object)
        need(isinstance(ring, dict) and set(ring) == {"scope", "domain", "active", "indexId", "indexKey", "keys"}, error)
        scope = ring["scope"]
        need(ring["domain"] == service and scope == variables.get("INGOT_FIELD_SCOPE")
             and scope == variables.get("INGOT_TRUST_SCOPE", scope)
             and re.fullmatch(env + ":[A-Za-z0-9_-][A-Za-z0-9._-]{0,63}", scope), error)
        need(variables.get(f"INGOT_{service.upper()}_FIELD_KEYS") == FIELD_MOUNT, error)
        entries = ring["keys"]
        need(isinstance(entries, dict) and len(entries) <= 128 and identifier(ring["active"]) in entries, error)
        history = {"field/scope": key(scope), "field/index-id": key(identifier(ring["indexId"])),
                   "field/index": fingerprint(ring["indexKey"], 32)}
        for version, entry in entries.items():
            need(isinstance(entry, dict) and set(entry) == {"suite", "key"}, error)
            length = {"SM4GCM": 16, "AES256GCM": 32}.get(entry["suite"])
            history["field/data/" + identifier(version)] = fingerprint(entry["key"], length)
        return history
    except (ValueError, TypeError, RecursionError):
        raise Invalid(error) from None


def contract(pkg, manifest):
    spec = read(pkg / "nacos/requirements.json")
    services = [s["service"] for s in manifest["services"]]
    need(
        spec["group"] == manifest["environment"].upper() + "_GROUP" and set(services) == set(spec["imports"]),
        "服务与 Nacos 范围不符",
    )
    files = {"compose.env", "runtime/common.env"}
    info = manifest.get("environmentMaterial", {})
    if info.get("state") == "included":
        domains = sorted(FIELD_SERVICES.intersection(services))
        need(info.get("fieldKeys", []) == domains, "密文的字段密钥范围不符，请使用新版交付包")
        files.update(field_name(s) for s in domains)
    for s in services:
        files.add("runtime/" + s + ".env")
        for data_id in spec["imports"][s]:
            need(re.fullmatch(r"in-[a-z-]+\.yml", data_id), "Data ID 不可用")
            files.add("nacos/" + spec["group"] + "/" + data_id)
    return spec, files


def collect(pkg, manifest, dst):
    spec, names = contract(pkg, manifest)
    info = manifest["environmentMaterial"]
    if info["state"] == "external":
        for n in names:
            target = dst / n
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(protected_file(EXTERNAL, n), target)
        return
    need(info["state"] == "included" and info["mode"] in ("PUBLIC_KEY", "PASSPHRASE"), "配置交付方式无效")
    source = pkg / "protected/environment.tar.age"
    need(info["file"] == "protected/environment.tar.age" and filehash(source) == info["sha256"], "密文与清单不符")
    # 完成 age 的流认证后再读取任何私有清单或配置项。
    with tempfile.TemporaryFile() as plain, source.open("rb") as cipher:
        result = subprocess.run(
            ["ingot-age", "decrypt", info["mode"], CREDENTIAL],
            stdin=cipher,
            stdout=plain,
            stderr=subprocess.DEVNULL,
        )
        need(result.returncode == 0, "配置解密或认证失败")
        plain.seek(0)
        with tarfile.open(fileobj=plain, mode="r:") as archive:
            entries = archive.getmembers()
            need(
                len(entries) == len(names) + 1
                and {e.name for e in entries} == names | {"manifest.json"}
                and all(e.isfile() and not e.issparse() and 0 <= e.size <= 32 * 1024 * 1024 for e in entries)
                and all(e.mode == 0o600 and e.size <= 65536 for e in entries if e.name.startswith("field-keys/")),
                "私有配置载荷不完整",
            )
            record = json.load(archive.extractfile("manifest.json"), object_pairs_hook=unique_object)
            expected = dict(
                environment=manifest["environment"],
                applicationSha256=manifest["applicationSha256"],
                applicationVersion=manifest["version"],
                services=sorted(spec["imports"]),
                buildId=manifest["buildId"],
                batch=manifest["batch"],
                customer=manifest["customer"],
                configVersion=info["configVersion"],
            )
            need(
                all(record.get(k) == v for k, v in expected.items())
                and record.get("instance")
                and set(record["files"]) == names,
                "私有清单的应用、实例、服务或批次不符",
            )
            for n in names:
                data = archive.extractfile(n).read()
                need(digest(data) == record["files"][n], "私有配置摘要不符")
                path = dst / n
                path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
                with path.open("xb") as output:
                    os.fchmod(output.fileno(), 0o600)
                    output.write(data)
            encoded = json.dumps(record["files"], sort_keys=True, indent=2) + "\n"
            need(digest(encoded.encode()) == info["configVersion"], "私有配置版本不符")
            (dst / "incarnation").write_text(record["instance"])
            if record.get("managedAuditUser") is True:
                need("audit" in spec["imports"], "托管审计账号不在本包范围内")
                (dst / "managed-audit-user").touch(mode=0o600)


def interpolate(text, values):
    def replace(m):
        name, fallback = m[1], m[2]
        result = values.get(name, fallback)
        need(result is not None, "缺少变量 " + name)
        return str(result)

    return re.sub(r"\$\{([A-Z][A-Z0-9_]*)(?:(?::-|:|-)([^}]*))?\}", replace, str(text))


def validate_config(pkg, manifest, cfg):
    from runtime_env import read_env, verify_iam
    import preflight

    spec, names = contract(pkg, manifest)
    common = read_env(cfg / "runtime/common.env")
    mode = manifest.get("auditMode", "LOCAL")
    need(mode == spec.get("auditMode", "LOCAL") == common.get("AUDIT_MODE", "LOCAL"),
         "交付包与运行配置的审计模式不一致")
    need(not preflight.AUDIT_CREDENTIALS.intersection(common), "审计凭据不能放入共享配置")
    compose = read_env(cfg / "compose.env")
    configs, environments, signatures, docs = {}, {}, {}, {}
    for service, imports in spec["imports"].items():
        own = f"runtime/{service}.env"
        variables = {**common, **read_env(cfg / own)}
        if service == "iam":
            variables["IAM_DATABASE"] = verify_iam(compose, variables)
        need(
            variables.get("NACOS_GROUP", spec["group"]) == spec["group"]
            and variables.get("SPRING_PROFILES_ACTIVE", manifest["profile"]) == manifest["profile"],
            "配置 profile 或 Group 不匹配",
        )
        rel = [f"nacos/{spec['group']}/{name}" for name in imports]
        content = [preflight.load_yaml((cfg / n).read_text(), n) for n in rel]
        need(all(isinstance(d, dict) for d in content), "Nacos 快照格式无效")
        configured = preflight.effective_field(content, ("ingot", "audit", "mode"), "LOCAL")
        need(variables.get("AUDIT_MODE", "LOCAL") == mode == interpolate(configured, variables)
             and "INGOT_AUDIT_MODE" not in variables, "审计模式与公共配置不一致")
        if mode == "CENTRAL" and service in ("file", "iam"):
            endpoint = preflight.effective_field(content, ("ingot", "audit", "endpoint"), "")
            uri = urlsplit(interpolate(endpoint, variables))
            need(uri.scheme in ("http", "https") and uri.hostname
                 and uri.hostname not in ("localhost", "127.0.0.1", "0.0.0.0", "::1")
                 and not uri.username and not uri.password, "请配置容器可达的 AUDIT_ENDPOINT")
        if service == "audit":
            need(not any(k.startswith("SPRING_DATASOURCE_") for k in variables)
                 and not any("datasource" in d.get("spring", {}) for d in content), "审计库须使用独立配置")
            content.insert(0, {"spring": {"datasource": spec["auditDatasource"]}})
        configs[service] = (json.dumps(content), content)
        environments[service] = variables
        docs[service] = content
        signatures[service] = {n: filehash(cfg / n) for n in ["runtime/common.env", own, *rel]}
    issues = preflight.validate(configs, environments, spec["group"])
    need(not issues, "运行配置未通过预检 " + ", ".join(str(i).split(":")[0] for i in issues[:6]))
    ledger_ids = {
        str(d["ingot"]["security"]["ledger"]["incarnation"])
        for group in docs.values()
        for d in group
        if "incarnation" in d.get("ingot", {}).get("security", {}).get("ledger", {})
    }
    if (cfg / "incarnation").is_file():
        ledger_ids.add((cfg / "incarnation").read_text())
    need(len(ledger_ids) <= 1, "配置来自不同账本实例")
    addresses = targets(docs, environments)
    if "audit/mysql" in addresses:
        need(all(addr != addresses["audit/mysql"] for name, addr in addresses.items()
                 if name.endswith("/mysql") and name != "audit/mysql"), "审计库必须独立")
    return compose, signatures, next(iter(ledger_ids), ""), addresses


def targets(docs, environments):
    result = {}
    for service, entries in docs.items():
        env = environments[service]

        def add(label, uri, port):
            uri = interpolate(uri, env)
            address = urlsplit(uri if "://" in uri else "//" + uri)
            host = address.hostname
            need(
                host
                and host not in {"localhost", "0.0.0.0", "::1", "127.0.0.1"}
                and not address.username
                and not address.password,
                "外部设施须使用实例网络可解析的地址",
            )
            result[service + "/" + label] = [host, address.port or port, address.path.strip("/")]

        for i, addr in enumerate(env["NACOS_SERVER_ADDR"].split(",")):
            add("nacos-" + str(i), addr.strip(), 8848)
        for d in entries:
            spring = d.get("spring", {})
            if "url" in spring.get("datasource", {}):
                url = env.get("SPRING_DATASOURCE_URL", spring["datasource"]["url"])
                need(url.startswith("jdbc:mysql://"), "不支持的数据源协议")
                add("mysql", url.removeprefix("jdbc:"), 3306)
            storage = d.get("ingot", {}).get("file", {})
            if service == "file" and "endpoint" in storage:
                endpoint = interpolate(env.get("MINIO_URL", storage["endpoint"]), env)
                add("minio", endpoint, 443 if endpoint.startswith("https://") else 80)
            redis = spring.get("data", {}).get("redis", {})
            if "host" in redis:
                add(
                    "redis",
                    env.get("SPRING_DATA_REDIS_HOST", redis["host"])
                    + ":"
                    + str(env.get("SPRING_DATA_REDIS_PORT", redis.get("port", 6379))),
                    6379,
                )
    return result


def connection_check(targets):
    # 在已选择的实例网络上运行。目标来自配置快照，报告只包含逻辑标识。
    for name, (hostname, port, _) in targets.items():
        try:
            with socket.create_connection((hostname, port), timeout=4):
                pass
        except OSError:
            raise Invalid("连接检查失败 " + name) from None


def field_bind(hostroot, revision, service):
    need(re.fullmatch("[a-f0-9]{64}", revision), "字段密钥版本无效")
    source = hostroot.replace("$", "$$") + f"/config/revisions/{revision}/" + field_name(service)
    return dict(type="bind", source=source, target=FIELD_MOUNT, read_only=True, bind=dict(create_host_path=False))


def service_model(template, row, compose, hostroot, revision, instance, field_revision=None):
    raw_root = hostroot
    hostroot = hostroot.replace("$", "$$")
    svc = dict(template)
    need(
        not (
            set(svc)
            - {
                "image",
                "restart",
                "networks",
                "ports",
                "env_file",
                "environment",
                "volumes",
                "mem_limit",
                "cpus",
                "healthcheck",
                "depends_on",
            }
        ),
        "编排含不支持的服务字段",
    )
    s = row["service"]
    svc.pop("depends_on", None)
    svc["image"] = row["imageId"]
    svc["pull_policy"] = "never"
    svc["networks"] = ["extnet"]
    svc["volumes"] = [f"{hostroot}/data:/ingot-data"]
    # 旧版服务未声明字段密钥，不能把新实例材料挂给旧镜像。
    field_refs = [v for v in svc.get("environment", []) if v.startswith(("INGOT_IAM_FIELD_KEYS=", "INGOT_MEMBER_FIELD_KEYS="))]
    need(not field_revision or field_refs, "旧服务不支持字段密钥挂载")
    if field_refs:
        need(s in FIELD_SERVICES and field_refs == [f"INGOT_{s.upper()}_FIELD_KEYS={FIELD_MOUNT}"],
             "字段密钥引用与服务不符")
        if field_revision:
            svc["volumes"].append(field_bind(raw_root, field_revision, s))
        else:
            directory = compose.get("INGOT_FIELD_KEY_DIR", "/etc/ingot/field-keys")
            need(re.fullmatch(r"(/[A-Za-z0-9_.-]+)+", directory) and not {".", ".."}.intersection(directory.split("/")),
                 "字段密钥挂载目录不合法")
            svc["volumes"].append(dict(type="bind", source=f"{directory}/{s}.json",
                                       target=FIELD_MOUNT, read_only=True,
                                       bind=dict(create_host_path=False)))
    base = f"{hostroot}/config/revisions/{revision}/runtime/"
    svc["env_file"] = [base + "common.env", base + s + ".env"]
    values = dict(compose)
    values.setdefault("VIRTUAL_HOST", "")
    for field in ("mem_limit", "cpus"):
        if field in svc:
            svc[field] = interpolate(svc[field], values)
    if "ports" in svc:
        for port in svc["ports"]:
            port["published"] = interpolate(port["published"], values)
            need(port["published"].isdigit() and 0 < int(port["published"]) <= 65535, "端口无效")
    svc["environment"] = [interpolate(v, values) for v in svc.get("environment", [])]
    return svc
