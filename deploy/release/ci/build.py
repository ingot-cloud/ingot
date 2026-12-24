"""把受限 CI 输入映射到本机使用的 Gradle Wrapper 任务。"""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

from handoff import Invalid, manifest, plain, read, require, segment, sha, stage, write

SERVICES = {"auth", "iam", "member", "security", "gateway", "bff", "file"}
PUBLIC = {"registry", "platform", "immutableTags", "envRoot"}
CUSTOMER = {
    "customer",
    "deliveryBatch",
    "middleware",
    "middlewareDir",
    "frontend",
    "includeEnvironment",
    "envRoot",
    "frontendTrust",
    "webBundle",
    "webSha256",
    "ageTool",
    "encryptionMode",
    "recipientFile",
    "passphraseFile",
}


def files_digest(folder, copy_to=None):
    require(folder.is_dir() and not folder.is_symlink(), "选定的前端或代理目录缺失")
    digest = hashlib.sha256()
    for f in sorted(folder.rglob("*")):
        require(not f.is_symlink(), "前端输入含符号链接")
        if f.is_dir():
            continue
        rel = f.relative_to(folder)
        body = plain(f)
        if copy_to is not None:
            body = copy_to / rel
            body.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(f, body)
        digest.update(rel.as_posix().encode() + b"\0" + sha(body).encode() + b"\n")
    return digest.hexdigest()


def frontend_inputs(inputs, temp, props):
    require(isinstance(inputs, dict) and inputs.keys() <= {"platform", "tenant", "proxy"}, "前端选择无效")
    require(not inputs or ("proxy" in inputs and len(inputs) >= 2), "选择前端时需要配套代理")
    provenance = {}
    for end, item in inputs.items():
        version, source = segment(item["version"]), segment(item["source"])
        dist = temp / end
        checksum = files_digest(Path(item["directory"]), dist)
        require(checksum == item["sha256"], "前端来源摘要不匹配 " + end)
        props["proxyDir" if end == "proxy" else end + "Dist"] = str(dist)
        if end != "proxy":
            props[end + "Version"] = version
        provenance[end] = dict(source=source, version=version, sha256=checksum)
    return provenance


def choices(e):
    env, action = e.get("INGOT_ENV"), e.get("INGOT_ACTION", "package")
    mode = e.get("INGOT_MODE") or ("OFFLINE" if action == "deliver" else "")
    require(env in ("test", "prod") and action in ("package", "publish", "deliver"), "须选择发布环境及动作")
    require(mode in (("OFFLINE", "ONLINE", "REUSE") if action == "deliver" else ("",)), "动作与交付模式冲突")
    selected = e.get("INGOT_SERVICES", "")
    services = selected.split(",") if selected else []
    require(set(services) <= SERVICES | {"audit"} and len(set(services)) == len(services), "服务范围无效")
    require(env != "prod" or e.get("CI_COMMIT_REF_PROTECTED") == "true", "PROD 需要受控来源")
    ids = [e["CI_" + v + "_ID"] for v in ("PROJECT", "PIPELINE", "JOB")]
    require(all(re.fullmatch(r"[0-9]+", i) for i in ids), "CI 来源编号无效")
    return env, action, mode, sorted(services), "ci-" + "-".join(ids)


def service_scope(services, mode=None):
    enabled = SERVICES | ({"audit"} if mode == "CENTRAL" or (mode is None and "audit" in services) else set())
    return "full" if not services or set(services) == enabled else "update-" + "-".join(services)


def push_results(work):
    rows = []
    for pattern in ("*/*/*/image.json", "tools/*/tool.json"):
        for path in sorted(work.glob(pattern)):
            data = read(plain(path))
            state = data.get("pushStatus")
            if state not in ("started", "verified"):
                continue
            service = "deploy-tools" if path.name == "tool.json" else segment(path.parents[1].name)
            row = dict(service=service, arch=segment(path.parent.name), status=state)
            if state == "verified":
                digest = data["repoDigest"].rsplit("@", 1)[-1]
                require(re.fullmatch(r"sha256:[a-f0-9]{64}", digest), "仓库摘要无效")
                row["digest"] = digest
            rows.append(row)
    return rows


def profile_properties(opts, action, mode, audit):
    """只映射受支持的 Runner 参数，登记本次加密实际使用的文件。"""
    require(isinstance(opts, dict), "配置文件必须为对象")
    require("envDir" not in opts, "envDir 已停用，请用 envRoot 指向 test、prod 的父目录")
    allowed = PUBLIC | (CUSTOMER if action == "deliver" else set())
    if mode == "REUSE":
        allowed = CUSTOMER | {"basePackage", "basePackageSha256"}
    require(opts.keys() <= allowed, "配置文件含不适用的参数")
    props = {k: v for k, v in opts.items() if k != "frontend"}
    require(all(isinstance(v, (str, bool)) for v in props.values()), "Gradle 参数类型无效")
    if "envRoot" in props:
        require(isinstance(props["envRoot"], str) and Path(props["envRoot"]).is_absolute(),
                "envRoot 需要环境根目录的绝对路径")
    # 受保护组装必须由 Runner 显式选中，避免本机 env.gradle 默认值绕过工具登记。
    if action == "deliver":
        props.setdefault("includeEnvironment", False)
    if props.get("includeEnvironment") in (True, "true"):
        name = props.get("ageTool", "ingot-age")
        tool = shutil.which(name) if isinstance(name, str) else None
        require(tool, "受保护配置需要可执行的 ingot-age")
        path = plain(Path(tool).resolve())
        props["ageTool"] = str(path)
        audit["ageToolSha256"] = sha(path)
    return props


def build(e, audit):
    env, action, mode, services, producer = choices(e)
    audit.update(environment=env, action=action, mode=mode, producer=producer, actor=e["GITLAB_USER_LOGIN"])
    require(
        subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip() == e["CI_COMMIT_SHA"],
        "检出与流水线提交不匹配",
    )
    work = Path("output/ci-work").resolve() / producer
    work.mkdir(parents=True, exist_ok=False)
    audit.update(commit=e["CI_COMMIT_SHA"], phase="inputs")
    profile_dir = Path(e.get("INGOT_PROFILE_DIR", "/etc/ingot-ci/profiles"))
    profile = profile_dir / env / ((mode.lower() if mode else action) + ".json")
    opts = read(plain(profile)) if profile.exists() else {}
    props = profile_properties(opts, action, mode, audit)
    props["outputDir"] = str(work)
    build_id = producer
    scope = service_scope(services)
    if services:
        props["services"] = ",".join(services)
    if action == "deliver":
        props["deliveryMode"] = mode
        props.setdefault("deliveryBatch", producer)
    if mode == "REUSE":
        base = plain(Path(props["basePackage"]))
        require(sha(base) == props["basePackageSha256"], "标准包独立摘要不符")
        original = manifest(base)
        require(
            original["kind"] == "standard"
            and original["environment"] == env
            and (not services or (original["scope"] == service_scope(services, original.get("auditMode", "LOCAL"))
                                  and [row["service"] for row in original["services"]] == services)),
            "复用来源环境或范围不符",
        )
        scope, build_id = original["scope"], original["buildId"]
    else:
        props["buildId"] = build_id
    with tempfile.TemporaryDirectory() as private:
        frontend = frontend_inputs(opts.get("frontend", {}), Path(private), props)
        if "webBundle" in props:
            require(not frontend, "webBundle 与 dist 不能同时选择")
            source = Path(props["webBundle"])
            require(sha(plain(source / "web.json")) == props.get("webSha256"), "前端容器清单摘要不匹配")
            frontend["web"] = dict(sha256=props["webSha256"], version=read(source / "web.json")["version"])
        task = "ingot" + action.capitalize() + env.capitalize()
        push = action == "publish" or mode == "ONLINE"
        audit.update(phase="gradle", task=task, buildId=build_id, scope=scope, pushRequested=push)
        print(f"{task}  scope={scope}  build={build_id}  push={push}", flush=True)
        args = [
            f"-Pingot{k[0].upper() + k[1:]}={str(v).lower() if isinstance(v, bool) else v}"
            for k, v in props.items()
        ]
        try:
            subprocess.run(["./gradlew", "--no-daemon", task, *args], check=True)
        finally:
            if push:
                audit["images"] = push_results(work / ".work" / env / producer)
    if "ageToolSha256" in audit:
        require(sha(plain(Path(props["ageTool"]))) == audit["ageToolSha256"], "构建期间 ingot-age 已变化")
    audit["phase"] = "handoff"
    kind = "delivery" if action == "deliver" else "standard"
    pattern = "deliveries/*/*" if kind == "delivery" else "standard"
    # 显式选择七个基础服务时，范围由 Gradle 实际读取的模式决定。
    scopes = {scope}
    if mode != "REUSE" and set(services) == SERVICES:
        scopes.add(service_scope(services, "CENTRAL"))
    results = [p for name in scopes for p in work.glob(f"{env}/*/{segment(build_id)}/*/*/{name}/{pattern}/result.json")]
    require(len(results) == 1, "本次作业的发布结果缺失或不唯一")
    scope = results[0].relative_to(work).parts[5]
    audit["scope"] = scope
    report = stage(
        results[0],
        Path("output/ci-transfer"),
        Path(e["INGOT_PROOF_DIR"]),
        producer,
        env,
        kind,
        build_id,
        scope,
        e["GITLAB_USER_LOGIN"],
        frontend,
    )
    audit.update(status="built", sha256=report["sha256"])
    print(
        json.dumps(dict(status="built", producer=producer, kind=kind, pushed=push, sha256=report["sha256"]))
    )


if __name__ == "__main__":
    os.umask(0o077)
    try:
        if len(sys.argv) == 3 and sys.argv[1] == "tree-sha256":
            print(files_digest(Path(sys.argv[2])))
        elif len(sys.argv) == 1:
            audit = dict(status="failed", phase="selection")
            try:
                build(os.environ, audit)
            finally:
                out = Path("output/ci-build.json")
                out.parent.mkdir(exist_ok=True)
                write(out, audit)
        else:
            sys.exit("用法：build.py [tree-sha256 DIR]")
    except (ValueError, OSError, KeyError, subprocess.CalledProcessError) as exc:
        sys.exit(str(exc) if isinstance(exc, Invalid) else "准备或构建未完成，请检查作业记录和本阶段输入")
