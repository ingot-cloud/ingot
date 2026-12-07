"""根据已校验的组件包生成实例专属编排。"""
import copy
from pathlib import PurePosixPath
import re
import yaml

from materials import need, key

KINDS = ("mysql", "redis", "minio", "nacos", "xxl-job")


def merge(manifest, previous, bundle):
    rows = copy.deepcopy((previous or {}).get("middleware", {}))
    for name in KINDS:
        item = manifest["components"].get(name, {})
        if item.get("state") == "included":
            rows[name] = dict(bundle=bundle, transport=manifest["transport"], definition=item)
    return rows


def ordered(rows):
    remaining = dict(rows)
    while remaining:
        ready = [
            n
            for n in remaining
            if not set(remaining[n]["definition"]["dependencies"]).intersection(remaining)
        ]
        need(ready, "中间件依赖成环")
        for n in sorted(ready):
            del remaining[n]
            yield n


def compose(name, row, artifact, root, instance, owner, platform):
    item = row["definition"]
    image = next(i for i in item["images"] if i["platform"] == platform)
    path = artifact / item["compose"]
    doc = yaml.safe_load(path.read_text())
    ((alias, svc),) = doc["services"].items()
    need(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]*", alias), "中间件别名无效")
    allowed = {
        "image",
        "environment",
        "volumes",
        "networks",
        "command",
        "entrypoint",
        "restart",
        "healthcheck",
        "ports",
        "expose",
        "mem_limit",
        "cpus",
        "depends_on",
        "container_name",
        "hostname",
        "user",
        "env_file",
    }
    need(set(svc) <= allowed, "组件编排含未支持的宿主机选项 " + name)
    svc = dict(svc)
    env_files = svc.get("env_file", [])
    if isinstance(env_files, str):
        env_files = [env_files]
    resolved = []
    for ref in env_files:
        if ref == "${INGOT_COMPONENT_ENV_FILE}":
            resolved.append(root.replace("$", "$$") + f"/config/middleware/{name}.env")
            continue
        need(isinstance(ref, str) and not PurePosixPath(ref).is_absolute(), "中间件环境模板路径无效")
        file = path.parent / ref
        need(file.is_file() and file.resolve().is_relative_to(artifact.resolve()), "中间件环境模板缺失或越界")
        resolved.append(
            (
                root
                + "/artifacts/"
                + row["bundle"]
                + "/"
                + file.resolve().relative_to(artifact.resolve()).as_posix()
            ).replace("$", "$$")
        )
    if resolved:
        svc["env_file"] = resolved
    for k in ("container_name", "depends_on"):
        svc.pop(k, None)
    svc.update(image=image["imageId"], pull_policy="never")
    aliases = {alias, name}
    if isinstance(svc.get("networks"), dict):
        for net in svc["networks"].values():
            aliases.update((net or {}).get("aliases", []))
    svc["networks"] = {"shared": {"aliases": sorted(aliases)}}
    volumes = []
    for binding in svc.get("volumes", []):
        if isinstance(binding, str):
            parts = binding.split(":")
            need(2 <= len(parts) <= 3, "持久卷需明确来源和容器内路径")
            src, dst = parts[:2]
            ro = len(parts) == 3 and parts[2] == "ro"
            need(len(parts) == 2 or parts[2] in ("ro", "rw"), "中间件卷参数无效")
        else:
            src, dst, ro = binding["source"], binding["target"], binding.get("read_only", False)
        need(dst.startswith("/") and ".." not in PurePosixPath(dst).parts, "中间件挂载目标无效")
        if src.startswith("./") and ro:
            file = path.parent / src
            need(file.is_file() and file.resolve().is_relative_to(path.parent.resolve()), "组件只读材料越界或不存在")
            host = root + "/artifacts/" + row["bundle"] + "/" + file.relative_to(artifact).as_posix()
        elif src.startswith("${WORK_DIR}/") or src.startswith("${DOCKER_VOLUME}/"):
            tail = src.split("/", 1)[1]
            need(re.fullmatch(r"[A-Za-z0-9_/-]+", tail) and not tail.startswith("/"), "持久卷位置不受管理")
            host = f"{root}/data/middleware/{name}/{tail}"
        else:
            need(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]*", src), "组件持久卷必须由实例管理")
            host = f"{root}/data/middleware/{name}/{src}"
        volumes.append(dict(type="bind", source=host.replace("$", "$$"), target=dst, read_only=ro))
    need(any(not v["read_only"] for v in volumes) or name == "xxl-job", "有状态中间件缺少持久卷 " + name)
    svc["volumes"] = volumes
    signature = key([svc, item["version"], row["bundle"]])
    svc["labels"] = {"io.ingot.instance": owner, "io.ingot.revision": signature}
    return dict(services={name: svc}, networks={"shared": {"external": True, "name": instance + "-net"}})
