"""独立 Compose / Swarm 的受保护交付。仅使用经独立验包的目录，不连接数据库或发布 Nacos。"""
import argparse
from contextlib import contextmanager
import copy
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

from runtime_env import (HERE, ALL_SERVICES, DEFAULT_AUDIT_MODE, Problem, bound_stack_reservations,
                         encode_env, read_env, require, services_for_mode)
import swarm_deploy as swarm

MOUNT = "/run/ingot/field-keys.json"
DOMAINS = {"iam", "member"}
OWNER = "io.ingot.direct.owner"
REVISION = "io.ingot.direct.revision"
HEX = r"[0-9a-f]{64}"


def sha(data):
    return hashlib.sha256(data).hexdigest()


def file_digest(path):
    h = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def fingerprint(value):
    return sha(json.dumps(value, sort_keys=True, separators=(",", ":")).encode())


def private(path, directory=False):
    require(path.is_absolute() and path.resolve() == path and path.stat().st_uid == os.getuid()
            and path.stat().st_mode & 0o077 == 0
            and (path.is_dir() if directory else path.is_file() and path.stat().st_nlink == 1),
            "目录或文件须由部署账户独占，不允许链接")


def save(path, value):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as out:
        out.write(json.dumps(value, sort_keys=True).encode())
        out.flush()
        os.fsync(out.fileno())
    os.replace(out.name, path)
    fd = os.open(path.parent, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def load(path):
    if not path.exists() and not path.is_symlink():
        return {}
    private(path)
    return json.loads(path.read_bytes())


def material(args, package, manifest, checksum, before):
    info = manifest["environmentMaterial"]
    require(manifest["schema"] == 1 and manifest["kind"] == "delivery"
            and manifest["environment"] == manifest["profile"] in ("test", "prod")
            and info["state"] == "included", "需要已验包的 TEST 或 PROD 加密客户包")
    names = [image["service"] for image in manifest["services"]]
    enabled = services_for_mode(manifest.get("auditMode", DEFAULT_AUDIT_MODE))
    require(names and names == sorted(set(names)) and set(names) <= set(enabled), "服务范围错误")
    credential = {"PUBLIC_KEY": args.identity, "PASSPHRASE": args.passphrase_file}.get(info["mode"])
    require(credential, "请按交付方式提供 --identity 或 --passphrase-file")
    credential = credential.absolute()
    private(credential)
    require(package not in credential.parents and ":" not in str(credential), "解密凭据须单独保存")
    platform = swarm.query("version", "--format", "{{.Server.Os}}/{{.Server.Arch}}")
    scope = "full" if set(names) == set(enabled) else "update-" + "-".join(names)
    require(manifest["scope"] == scope and all(r["platform"] == platform for r in manifest["services"]),
            "需要服务范围与架构匹配的交付包")
    tools = [r for r in manifest["tools"] if r["platform"] == platform]
    require(len(tools) == 1 and tools[0]["versions"].get("fieldKeys") == 1
            and re.fullmatch("sha256:" + HEX, tools[0]["imageId"]), "缺少当前架构的字段密钥部署工具")
    request = dict(manifest=checksum, baseline=before,
                   template="docker-compose.yml" if args.stack else "docker-compose.standalone.yml")
    # 私有管道只存在于部署进程和临时容器之间。不要转发 stdout、stderr 或挂载 Docker 套接字。
    cmd = ["docker", "run", "--rm", "-i", "--pull=never", "--network", "none", "--read-only",
           "--log-driver", "none", "--cap-drop", "ALL", "--security-opt", "no-new-privileges",
           "--user", f"{os.getuid()}:{os.getgid()}", "--tmpfs", "/tmp:rw,noexec,nosuid,mode=1777",
           "-v", f"{package}:/release:ro", "-v", f"{credential}:/credential:ro",
           "-v", f"{HERE}/direct_material.py:/bridge.py:ro", "--entrypoint", "python3",
           tools[0]["imageId"], "-I", "-B", "/bridge.py"]
    result = subprocess.run(cmd, input=json.dumps(request).encode(), capture_output=True, timeout=900)
    require(result.returncode == 0, "验包或解密失败，请检查 prepare-tools、目录和解密凭据")
    data = json.loads(result.stdout)
    if "error" in data:
        raise Problem(data["error"])
    require(sorted(data["rows"]) == names and data["identity"], "缺少实例或服务材料")
    return data


def image_ref(image, transport):
    require(re.fullmatch("sha256:" + HEX, image["imageId"]), "镜像 ID 无效")
    if transport == "online":
        ref = image["repoDigest"]
        require(re.fullmatch(r"[a-z0-9.:/_-]+@sha256:" + HEX, ref), "在线镜像缺少固定摘要")
        return ref
    require(transport == "offline" and re.fullmatch(r"[A-Za-z0-9.:/_-]+:[A-Za-z0-9._-]+", image["reference"]),
            "离线镜像记录无效")
    # 离线 Worker 预载后按 ID 启动，避免部署时标签被改指到其他镜像。
    return image["imageId"]


def compose_image(package, image, transport):
    ref = image_ref(image, transport)
    if transport == "offline":
        name = image["file"]
        require(re.fullmatch(r"images/(?:arm64/|amd64/)?ingot-[a-z-]+\.tar", name), "镜像文件路径错误")
        require(file_digest(package / name) == image["sha256"], "离线镜像摘要不符")
        swarm.query("load", "-i", str(package / name))
    else:
        swarm.query("pull", ref)
    require(swarm.query("image", "inspect", "--format", "{{.Id}}", ref) == image["imageId"], "镜像身份不符")


def field_path(root, name, row):
    return root / "field-keys" / row["inputs"][f"field-keys/{name}.json"] / (name + ".json")


def immutable(root, path, data):
    for directory in (path.parent.parent, path.parent):
        directory.mkdir(mode=0o700, exist_ok=True)
        private(directory, True)
    require(root in path.parents, "私有版本路径无效")
    if not path.exists() and not path.is_symlink():
        with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as out:
            out.write(data)
            out.flush()
            os.fsync(out.fileno())
        os.replace(out.name, path)
    private(path)
    require(path.read_bytes() == data, "已安装文件发生变化，停止覆盖")


def secret_name(owner, service, digest):
    return f"ingot-{owner[:16]}-{service}-{digest[:24]}"


def ensure_secret(owner, name, row, data, create):
    digest = row["inputs"][f"field-keys/{name}.json"]
    require(sha(data.encode()) == digest, "字段密钥摘要不匹配")
    secret = row["secret"]
    require(secret == secret_name(owner, name, digest), "Secret 名称与实例不符")
    labels = {OWNER: owner, REVISION: digest, "io.ingot.direct.service": name}
    found = swarm.query("secret", "ls", "--format", "{{.Name}}").splitlines()
    if secret not in found:
        require(not row.get("secretId"), "已登记的 Secret 丢失，请核查恢复材料")
        if not create:
            return
        options = [arg for k, v in labels.items() for arg in ("--label", k + "=" + v)]
        row["secretId"] = swarm.query("secret", "create", *options, secret, "-", source=data)
    item = json.loads(swarm.query("secret", "inspect", "--format", "{{json .}}", secret))
    require(row.get("secretId") == item["ID"] and item["Spec"]["Labels"] == labels,
            "同名 Secret 未登记或身份变化，拒绝接管")


def interpolate(value, settings):
    if isinstance(value, list):
        return [interpolate(item, settings) for item in value]
    if isinstance(value, dict):
        return {k: interpolate(v, settings) for k, v in value.items()}
    if not isinstance(value, str):
        return value

    def expand(match):
        result = settings.get(match[1], match[3] if match[2] == "-" else None)
        require(result is not None, "编排缺少变量 " + match[1])
        return result
    return re.sub(r"\$\{([A-Z][A-Z0-9_]*)(?::([-?])([^}]*))?\}", expand, value)


def model_for(args, data, owner, rows):
    _, model = swarm.yaml_model(data["template"])
    services = model["services"]
    require(set(services) == {"ingot-" + s for s in rows} and not model.get("secrets"),
            "编排服务或 Secret 范围不匹配")
    settings = dict(data["compose"], VIRTUAL_HOST=args.virtual_host, DOCKER_VOLUME=args.data_dir)
    if args.stack:
        bound_stack_reservations(settings, data["template"])
    for s, row in rows.items():
        name = "ingot-" + s
        svc = services[name]
        svc.pop("env_file")
        svc.pop("depends_on", None)
        svc["image"] = row["image"]
        volumes = svc["volumes"]
        expected = ["$" + "{DOCKER_VOLUME}:/ingot-data"]
        if s in DOMAINS:
            expected.append("$" + "{INGOT_FIELD_KEY_DIR:-/etc/ingot/field-keys}/" + s + ".json:" + MOUNT + ":ro")
        require(sorted(volumes) == sorted(expected), "编排挂载与服务不符")
        svc["volumes"] = [expected[0]]
        svc = services[name] = interpolate(svc, settings)
        if s == "gateway":
            if args.internal_gateway:
                swarm.private_gateway(svc)
            for port in svc.get("ports", []):
                port["published"] = int(port["published"])
        if args.stack:
            svc["deploy"]["replicas"] = int(svc["deploy"]["replicas"])
            # 标记服务本身，避免传统堆栈入口误将 Secrets 改回外部挂载。
            svc["deploy"].setdefault("labels", []).append(OWNER + "=" + owner)
        else:
            svc["pull_policy"] = "never"
        variables = data["values"][s]
        refs = {k: v for k, v in variables.items() if k.endswith("_FIELD_KEYS")}
        required = {f"INGOT_{s.upper()}_FIELD_KEYS": MOUNT} if s in DOMAINS else {}
        overrides = dict(item.split("=", 1) for item in svc.get("environment", []))
        require(refs == required and {k: v for k, v in overrides.items() if k.endswith("_FIELD_KEYS")} == required,
                "密钥引用不匹配")
        if s in DOMAINS:
            digest = row["inputs"][f"field-keys/{s}.json"]
            if args.stack:
                secret = row["secret"] = secret_name(owner, s, digest)
                model.setdefault("secrets", {})[secret] = dict(external=True)
                svc["secrets"] = [dict(source=secret, target=MOUNT, mode=0o400)]
            else:
                svc["volumes"].append(dict(type="bind", source=str(field_path(args.root, s, row)),
                                           target=MOUNT, read_only=True, bind=dict(create_host_path=False)))
        if args.stack:
            svc["environment"] = {k: v.replace("$", "$$") for k, v in {**variables, **overrides}.items()}
        else:
            row["runtime"] = sha(encode_env(variables).encode())
            svc["env_file"] = [str(runtime_path(args.root, s, row))]
        row["revision"] = fingerprint([svc, row["inputs"]])
        svc.setdefault("labels", {}).update({OWNER: owner, REVISION: row["revision"]})
        if not args.stack:
            row["model"] = svc
    return model


def runtime_path(root, name, row):
    return root / "runtime" / row["runtime"] / (name + ".env")


def compose(owner, model, *commands):
    return swarm.query("compose", "--project-name", "ingot-" + owner[:16], "--env-file", "/dev/null",
                       "-f", "-", *commands, source=json.dumps(model), timeout=660)


def compose_model(rows):
    return dict(services={"ingot-" + s: row["model"] for s, row in rows.items()},
                networks=dict(extnet=dict(name="ingot-net", external=True)))


def verify_files(root, name, row):
    paths = [(runtime_path(root, name, row), row["runtime"])]
    if name in DOMAINS:
        paths.append((field_path(root, name, row), row["inputs"][f"field-keys/{name}.json"]))
    for path, expected in paths:
        private(path.parent.parent, True)
        private(path.parent, True)
        private(path)
        require(sha(path.read_bytes()) == expected, "已安装的运行文件或密钥已变化")


def live_swarm(owner, before, pending):
    names = swarm.query("service", "ls", "--filter", "label=com.docker.stack.namespace=" + swarm.STACK,
                        "--format", "{{.Name}}").splitlines()
    ready = {}
    for name in names:
        s = name.removeprefix(swarm.STACK + "_ingot-")
        require(s in before or s in pending, "堆栈已有其他来源的服务，拒绝接管")
        spec = json.loads(swarm.query("service", "inspect", "--format", "{{json .Spec}}", name))
        container = spec["TaskTemplate"]["ContainerSpec"]
        labels = container.get("Labels") or {}
        require(labels.get(OWNER) == owner, "Swarm 部署归属冲突")
        refs = container.get("Secrets") or []
        options = [rows[s] for rows in (before, pending) if s in rows]
        require(any(labels.get(REVISION) == row["revision"] and container["Image"] == row["image"]
                    and (not refs if s not in DOMAINS else len(refs) == 1
                         and refs[0]["SecretID"] == row.get("secretId") and refs[0]["File"]["Name"] == MOUNT)
                    for row in options), "服务镜像或 Secret 引用偏离记录 " + s)
        ready[name] = swarm.current_demand(spec)
    require(all(swarm.service_name("ingot-" + s) in ready for s in before), "当前堆栈不完整")
    if ready and not pending:
        swarm.wait_ready(ready, timeout=0)
    return {name.removeprefix(swarm.STACK + "_ingot-") for name, demand in ready.items() if demand.replicas}


def live_compose(root, owner, before, pending):
    for s, row in before.items():
        verify_files(root, s, row)
    ids = swarm.query("ps", "-aq", "--filter", "label=com.docker.compose.project=ingot-" + owner[:16]).split()
    ready = set()
    for cid in ids:
        labels = json.loads(swarm.query("inspect", "--format", "{{json .Config.Labels}}", cid))
        s = labels["com.docker.compose.service"].removeprefix("ingot-")
        image = swarm.query("inspect", "--format", "{{.Config.Image}}", cid)
        require(labels.get(OWNER) == owner and any(s in rows and rows[s]["revision"] == labels.get(REVISION)
                and rows[s]["image"] == image for rows in (before, pending)), "Compose 项目归属或版本冲突")
        if swarm.query("inspect", "--format", "{{if .State.Health}}{{.State.Health.Status}}{{end}}", cid) == "healthy":
            ready.add(s)
    return ready


def prepare_compose(args, owner, model, data, rows, package, manifest):
    with tempfile.TemporaryDirectory() as tmp:
        preview = copy.deepcopy(model)
        for s in rows:
            path = Path(tmp) / (s + ".env")
            path.write_text(encode_env(data["values"][s]))
            preview["services"]["ingot-" + s]["env_file"] = [str(path)]
        compose(owner, preview, "config", "--quiet")
    if args.command == "check":
        return
    for image in manifest["services"]:
        compose_image(package, image, manifest["transport"])
    for s, row in rows.items():
        immutable(args.root, runtime_path(args.root, s, row), encode_env(data["values"][s]).encode())
        if s in DOMAINS:
            raw = data["fields"][s].encode()
            require(sha(raw) == row["inputs"][f"field-keys/{s}.json"], "字段密钥摘要不符")
            immutable(args.root, field_path(args.root, s, row), raw)
    networks = swarm.query("network", "ls", "--format", "{{.Name}}").splitlines()
    if "ingot-net" not in networks:
        swarm.query("network", "create", "--driver", "bridge", "ingot-net")
    require(swarm.query("network", "inspect", "--format", "{{.Driver}}", "ingot-net") == "bridge",
            "ingot-net 网络类型错误")


def retire_audit(args, owner, old):
    if args.stack:
        name = swarm.service_name("ingot-audit")
        ids = swarm.query("service", "ls", "--no-trunc", "--filter", "name=" + name,
                          "--format", "{{.ID}} {{.Name}}")
        selected = [line.split()[0] for line in ids.splitlines() if line.split()[1] == name]
    else:
        selected = swarm.query("ps", "-aq", "--no-trunc", "--filter", "label=com.docker.compose.project=ingot-" + owner[:16],
                               "--filter", "label=com.docker.compose.service=ingot-audit").split()
    if not selected:
        return
    require(len(selected) == 1, "审计服务实例数异常")
    identifier = selected[0]
    if args.stack:
        spec = json.loads(swarm.query("service", "inspect", "--format", "{{json .Spec}}", identifier))
        config = spec["TaskTemplate"]["ContainerSpec"]
    else:
        config = json.loads(swarm.query("inspect", "--format", "{{json .Config}}", identifier))
    labels = config.get("Labels") or {}
    require(labels.get(OWNER) == owner and labels.get(REVISION) == old["revision"]
            and config["Image"] == old["image"], "待停用的审计服务已变化")
    if args.stack:
        swarm.query("service", "rm", identifier)
    else:
        swarm.query("stop", identifier)
        swarm.query("rm", identifier)


def deploy(args, state, store):
    package = args.release_dir.absolute()
    raw = (package / "manifest.json").read_bytes()
    manifest = json.loads(raw)
    before = state.get("services", {})
    mode = manifest.get("auditMode", DEFAULT_AUDIT_MODE)
    same_mode = state.get("auditMode", DEFAULT_AUDIT_MODE) == mode
    require(not before or same_mode or manifest["scope"] == "full",
            "切换审计模式需要全量包")
    data = material(args, package, manifest, sha(raw), before)
    owner = fingerprint([args.engine, str(args.root), args.stack, manifest["environment"],
                         manifest["customer"], data["identity"]])
    require(state.get("owner", owner) == owner, "实例、客户、环境或 Docker 目标与已安装记录冲突")
    rows = data["rows"]
    for image in manifest["services"]:
        s = image["service"]
        row = rows[s]
        row["image"] = image_ref(image, manifest["transport"])
        if s in before and same_mode:
            old = before[s]
            row["previous"] = old["image"] if old["image"] != row["image"] else old.get("previous")
    model = model_for(args, data, owner, rows)
    plan = fingerprint([manifest, owner, model])
    pending = state.get("pending", {})
    require(not pending or pending.get("plan") == plan, "有未结部署，请用原包及原参数续办")
    previous = pending.get("rows", {})
    retiring = "audit" in before and mode != "CENTRAL"
    target = rows if manifest["scope"] == "full" else {**before, **rows}
    # 已提交停用的续办允许旧服务缺席，仍核对所有存在的容器和服务。
    expected = before
    if retiring and pending.get("retiring"):
        expected = {s: row for s, row in before.items() if s != "audit"}
        previous = {**previous, "audit": before["audit"]}
    ready = (live_swarm(owner, expected, previous) if args.stack
             else live_compose(args.root, owner, before, previous))
    for s in DOMAINS.intersection(rows, before):
        if rows[s]["active"] != before[s]["active"] and not pending:
            require(s in ready, "切换写版本前需要已验证的运行副本 " + s)
    if args.stack:
        source = json.dumps(model)
        demands = swarm.precheck(source, args.internal_gateway)
        if args.command == "check":
            swarm.network()
        for s in DOMAINS.intersection(rows):
            row = rows[s]
            known = previous.get(s, before.get(s, {}))
            registered = state.get("secretIds", {}).get(row["secret"])
            if known.get("secret") == row["secret"] and known.get("secretId"):
                registered = known["secretId"]
            if registered:
                row["secretId"] = registered
            ensure_secret(owner, s, row, data["fields"][s], False)
    else:
        prepare_compose(args, owner, model, data, rows, package, manifest)
    if args.command == "check":
        print("加密交付检查通过，未提交部署。")
        return
    state.update(owner=owner, engine=args.engine, stack=args.stack, pending=dict(plan=plan, rows=rows, retiring=bool(pending.get("retiring"))))
    save(store, state)
    if args.stack:
        swarm.network(create=True)
        for s in sorted(DOMAINS.intersection(rows)):
            ensure_secret(owner, s, rows[s], data["fields"][s], True)
            state.setdefault("secretIds", {})[rows[s]["secret"]] = rows[s]["secretId"]
            save(store, state)
        if "audit" in rows and len(rows) > 1:
            receiver = dict(model, services={"ingot-audit": model["services"]["ingot-audit"]})
            receiver.pop("secrets", None)
            swarm.query("stack", "deploy", "--resolve-image", "never", "-c", "-", "--detach=true",
                        swarm.STACK, source=json.dumps(receiver))
            name = swarm.service_name("ingot-audit")
            swarm.wait_ready({name: demands[name]})
        swarm.query("stack", "deploy", "--resolve-image", "never", "-c", "-", "--detach=true",
                    swarm.STACK, source=source)
        swarm.wait_ready(demands)
        if not retiring:
            live_swarm(owner, target, {})
    else:
        up = ("up", "--wait", "--wait-timeout", "600", "--no-build", "--pull", "never")
        if "audit" in rows and len(rows) > 1:
            compose(owner, model, *up, "ingot-audit")
        compose(owner, model, *up)
    if retiring:
        state["pending"]["retiring"] = True
        save(store, state)
        # 不使用全项目 prune。只允许移除当前实例中、版本与原记录匹配的审计服务。
        retire_audit(args, owner, before["audit"])
        if args.stack:
            live_swarm(owner, target, {})
        else:
            live_compose(args.root, owner, target, {})
    state.update(services=target, auditMode=mode)
    del state["pending"]
    save(store, state)
    print("受保护部署已完成，请复验业务和挂载。")


def maintain(args, state, store):
    require(state and state["engine"] == args.engine and state["stack"] == args.stack and state.get("services"),
            "缺少本机已确认的部署记录")
    rows, owner = state["services"], state["owner"]
    require(not args.service or args.service in rows, "未知服务")
    pending = state.get("pending", {}).get("rows", {})
    if pending:
        # 仅应用镜像更新失败时允许直接恢复。禁止无凭据丢弃一次换钥或共享配置变化。
        require(args.command == "rollback" and set(pending) == {args.service}
                and rows[args.service]["inputs"] == pending[args.service]["inputs"],
                "未结部署含配置或密钥变更，请核对现场后用原包续办")
    if args.stack:
        live_swarm(owner, rows, pending)
    else:
        live_compose(args.root, owner, rows, pending)
    if args.command != "rollback":
        selected = ["ingot-" + args.service] if args.service else []
        action = "ps" if args.command == "status" else args.command
        print(compose(owner, compose_model(rows), action, *selected))
        return
    s = args.service
    require(s and (pending or rows[s].get("previous")), "该服务没有可回退的应用镜像")
    # 回退自身也可能中断。先记录目标，重试时只允许已登记的两种状态。
    if not pending:
        target_row = copy.deepcopy(rows[s])
        target_row["image"], target_row["previous"] = target_row["previous"], target_row["image"]
        if not args.stack:
            target_row["model"]["image"] = target_row["image"]
        state["pending"] = dict(rollback=True, rows={s: target_row})
        save(store, state)
    if state["pending"].get("rollback"):
        rows[s] = state["pending"]["rows"][s]
    row = rows[s]
    name = "ingot-" + s
    if args.stack:
        swarm.network()
        target = swarm.service_name(name)
        spec = json.loads(swarm.query("service", "inspect", "--format", "{{json .Spec}}", target))
        demands = {target: swarm.current_demand(spec)}
        swarm.check_capacity(swarm.query, swarm.STACK, demands)
        # stack deploy 将此标签视为镜像缓存键，回退时必须同步，否则再发同版可能保留旧镜像。
        force = ["--force"] if pending else []
        swarm.query("service", "update", "--no-resolve-image", "--detach=true", *force,
                    "--image", row["image"], "--label-add", "com.docker.stack.image=" + row["image"],
                    "--container-label-add", REVISION + "=" + row["revision"], target)
        swarm.wait_ready(demands)
        live_swarm(owner, rows, {})
    else:
        compose(owner, compose_model(rows), "up", "--wait", "--wait-timeout", "600", "--no-deps", "--pull", "never", name)
    state.pop("pending", None)
    save(store, state)
    print("已回退应用镜像，继续使用当前运行配置和密钥。")


def main():
    os.umask(0o077)
    parser = swarm.Parser(description="受保护的独立部署。请先核对整包 SHA-256 并执行 deploy.sh prepare-tools。")
    parser.add_argument("mode", choices=["swarm", "compose"])
    parser.add_argument("command", choices=["check", "deploy", "rollback", "start", "stop", "restart", "status"])
    parser.add_argument("--release-dir", type=Path)
    parser.add_argument("--state-dir", type=Path)
    parser.add_argument("--service", choices=ALL_SERVICES)
    credentials = parser.add_mutually_exclusive_group()
    credentials.add_argument("--identity", type=Path)
    credentials.add_argument("--passphrase-file", type=Path)
    parser.add_argument("--internal-gateway", action="store_true")
    args = parser.parse_args()
    args.stack = args.mode == "swarm"
    installing = args.command in ("check", "deploy")
    require(not args.stack or installing or args.command == "rollback", "请使用原有 Swarm 运维入口")
    require(not args.internal_gateway or installing, "--internal-gateway 仅适用于检查和部署")
    require((installing and args.release_dir and not args.service)
            or (not installing and not args.release_dir and not args.identity and not args.passphrase_file),
            "检查与部署须提供 --release-dir，维护操作只使用已安装记录")
    if args.stack:
        swarm.manager()
    args.engine = swarm.query("info", "--format", "{{.Swarm.Cluster.ID}}" if args.stack else "{{.ID}}")
    require(args.engine, "无法确认 Docker 实例")
    args.root = (args.state_dir or Path.home() / ".ingot" / "direct" / args.mode).absolute()
    require(args.root.resolve() == args.root and not set("$:\n").intersection(str(args.root)), "私有目录路径无效")
    if installing:
        package = args.release_dir.absolute()
        require(package.resolve() == package and ":" not in str(package) and package not in args.root.parents
                and args.root not in package.parents and args.root != package, "安装目录、交付目录须隔离且不得使用链接")
    site = HERE / ".env"
    settings = read_env(site) if site.exists() else {}
    args.data_dir = settings.get("DOCKER_VOLUME", "/ingot-data" if args.stack else str(args.root / "data"))
    args.virtual_host = settings.get("VIRTUAL_HOST", "")
    require(args.data_dir.startswith("/") and not set("$:\n").intersection(args.data_dir)
            and re.fullmatch(r"[A-Za-z0-9_.-]*", args.virtual_host), "请核实数据目录和入口域名")
    shared = Path(args.data_dir)
    require(shared.resolve() == shared, "数据目录必须是规范绝对路径")
    # 共享业务卷不能包含解密身份、私有状态或任何版本的密钥。
    for path in (args.root, args.release_dir, args.identity, args.passphrase_file):
        if path:
            require(shared != path.resolve() and shared not in path.resolve().parents,
                    "共享数据挂载不得包含部署状态、交付目录或解密凭据")
    require(args.root not in shared.parents or shared == args.root / "data", "业务目录与私有版本目录重叠")
    store = args.root / "state.json"
    if args.command == "deploy":
        args.root.mkdir(parents=True, mode=0o700, exist_ok=True)
    with lock(args.root, args.command == "check"):
        state = load(store)
        if installing:
            deploy(args, state, store)
        else:
            maintain(args, state, store)


@contextmanager
def lock(root, check):
    if check and not root.exists():
        yield
        return
    private(root, True)
    fd = os.open(root, os.O_RDONLY)
    try:
        fcntl.flock(fd, (fcntl.LOCK_SH if check else fcntl.LOCK_EX) | fcntl.LOCK_NB)
        yield
    finally:
        os.close(fd)


if __name__ == "__main__":
    try:
        main()
    except Problem as error:
        sys.exit(str(error))
    except (OSError, ValueError, KeyError, TypeError, AttributeError, IndexError, subprocess.TimeoutExpired):
        sys.exit("部署未完成，请核对私有目录、交付记录、工具镜像和现场状态。")
