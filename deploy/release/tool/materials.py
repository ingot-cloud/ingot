"""验证交付配置和服务级运行材料，在私有目录中生成不可变候选版本。"""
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


def contract(pkg, manifest):
    spec = read(pkg / "nacos/requirements.json")
    services = [s["service"] for s in manifest["services"]]
    need(
        spec["group"] == manifest["environment"].upper() + "_GROUP" and set(services) == set(spec["imports"]),
        "服务与 Nacos 范围不符",
    )
    files = {"compose.env", "runtime/common.env"}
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
            shutil.copyfile(protected_file(Path("/input"), n), target)
        return
    source = pkg / "protected/environment.tar.age"
    need(info["file"] == "protected/environment.tar.age" and filehash(source) == info["sha256"], "密文与清单不符")
    # 完成 age 的流认证后再读取任何私有清单或配置项。
    with tempfile.TemporaryFile() as plain, source.open("rb") as cipher:
        result = subprocess.run(
            ["ingot-age", "decrypt", info["mode"], "/credential"],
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
                and all(e.isfile() and e.size <= 32 * 1024 * 1024 for e in entries),
                "私有配置载荷不完整",
            )
            record = json.load(archive.extractfile("manifest.json"))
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
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(data)
            encoded = json.dumps(record["files"], sort_keys=True, indent=2) + "\n"
            need(digest(encoded.encode()) == info["configVersion"], "私有配置版本不符")
            (dst / "incarnation").write_text(record["instance"])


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
    return compose, signatures, next(iter(ledger_ids), ""), targets(docs, environments)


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
            minio = d.get("ingot", {}).get("oss", {}).get("minio", {})
            if "url" in minio:
                endpoint = interpolate(env.get("MINIO_URL", minio["url"]), env)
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


def service_model(template, row, compose, hostroot, revision, instance):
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
