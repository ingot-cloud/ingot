"""单机发布状态机。宿主机执行固定的 Docker 操作，本进程持有宿主机实例目录锁。"""
import copy
import fcntl
import json
import os
from pathlib import Path
import re
import shutil
import sys
import tempfile
import time
import uuid

import yaml
from materials import (
    FIELD_MOUNT,
    FIELD_SERVICES,
    Invalid,
    collect,
    contract,
    field_bind,
    field_history,
    field_name,
    filehash,
    key,
    need,
    read,
    service_model,
    validate_config,
    write,
)
from verify import verify
import change_plan
import components

BASE = Path("/instance")
PKG = Path("/release")
CHECK_DATA = Path("/check-data")
STATE = BASE / "state"
RELEASES = BASE / "releases"
ARTIFACTS = BASE / "artifacts"
REVISIONS = BASE / "config/revisions"
PENDING = STATE / "pending.json"
ORDER = ["audit", "security", "iam", "auth", "member", "file", "bff", "gateway"]
SERVICES = set(ORDER) - {"audit"}
SIGNIN = {
    "platform-login",
    "platform-authorize",
    "platform-logout",
    "tenant-login",
    "tenant-authorize",
    "tenant-logout",
}


def host(verb, *args):
    fields = [verb, str(len(args)), *map(str, args)]
    sys.stdout.buffer.write(("\0".join(fields) + "\0").encode())
    sys.stdout.buffer.flush()
    code = int(sys.stdin.buffer.readline())
    length = int(sys.stdin.buffer.readline())
    need(0 <= length <= 4 * 1024 * 1024, "宿主机响应长度错误")
    result = sys.stdin.buffer.read(length).decode()
    need(not code, "宿主机操作失败 " + verb)
    return result.strip()


class Pending(Exception):
    def __init__(self, status, **detail):
        self.result = dict(status=status, **detail)


def observe():
    rows = {}
    for line in host("observe").splitlines():
        fields = line.split()
        need(len(fields) == 8, "实例下存在无法识别的容器")
        s, cid, image, status, health, started, owner, revision = fields
        s = s.removeprefix("ingot-")
        need(s in ORDER and s not in rows and owner == ctx.owner, "Compose 项目资源所有权或副本数冲突")
        rows[s] = dict(id=cid, image=image, status=status, health=health, started=started, revision=revision)
    return rows


def container_ids(rows):
    return {s: [v["id"], v["started"], v["revision"]] for s, v in rows.items()}


def record(rid):
    need(re.fullmatch(r"deploy-[0-9a-f]{24}", rid), "部署记录标识无效")
    d = RELEASES / rid
    value = read(d / "record.json")
    proof = read(d / "verified.json")
    need(
        value["id"] == rid
        and proof["record"] == key(value)
        and proof["compose"] == filehash(d / "compose.json"),
        "部署记录或编排摘要不符",
    )
    return value


def current():
    link = host("pointer")
    if not link:
        return None
    need(re.fullmatch(r"releases/deploy-[0-9a-f]{24}", link), "current 指向错误")
    return record(link.split("/")[1])


def live_matches(row, actual):
    return actual and actual["image"] == row["image"]["imageId"] and actual["revision"] == row["signature"]


def drift(previous, actual, skip=()):
    expected = previous["services"] if previous else {}
    saved = {}
    if previous:
        live = STATE / "live.json"
        snapshot = read(live) if live.exists() else {}
        if snapshot.get("record") == previous["id"]:
            saved = snapshot["containers"]
        else:
            saved = read(RELEASES / previous["id"] / "verified.json").get("containers", {})
    for s in set(expected) | set(actual):
        if s not in skip:
            need(
                s in expected
                and live_matches(expected[s], actual.get(s))
                and (s not in saved or saved[s][0] == actual[s]["id"]),
                "现场漂移或未授权的服务 " + s,
            )


def audit_mode(record):
    # 旧版七服务包没有模式字段，按原默认 LOCAL 兼容。
    mode = record.get("auditMode", "LOCAL")
    need(mode in ("OFF", "LOCAL", "CENTRAL"), "未知审计模式")
    return mode


def validate_manifest(m):
    rows = m["services"]
    names = [r["service"] for r in rows]
    enabled = SERVICES | ({"audit"} if audit_mode(m) == "CENTRAL" else set())
    need(
        m["schema"] == 1
        and m["environment"] == ctx.env == m["profile"]
        and m["transport"] in ("online", "offline")
        and set(names) <= enabled
        and names == sorted(set(names)),
        "包环境或服务范围无效",
    )
    if names:
        scope = "full" if set(names) == enabled else "update-" + "-".join(names)
    else:
        # 只带中间件或前端的包不改动任何服务。
        scope = "components"
        need(
            any(c.get("state") == "included" for c in m["components"].values()),
            "包内没有服务，也没有中间件或前端",
        )
    need(m["scope"] == scope, "包范围不一致")
    for r in rows + m["tools"] + [i for c in m["components"].values() for i in c.get("images", [])]:
        need(r["platform"] == ctx.platform, "主机不能原生运行全部目标镜像 " + r["platform"])
        need(re.fullmatch(r"sha256:[a-f0-9]{64}", r["imageId"]), "镜像身份无效")
    need(any(t["imageId"] == ctx.tool for t in m["tools"]), "工具与包身份不符")


def retain_bundle():
    dest = ARTIFACTS / ctx.bundle
    if dest.exists():
        verify(dest)
        need(filehash(dest / "manifest.json") == filehash(PKG / "manifest.json"), "已留存制品身份冲突")
        return
    size = sum(p.stat().st_size for p in PKG.rglob("*") if p.is_file())
    need(shutil.disk_usage(ARTIFACTS).free > size, "安装根空间不足以留存离线恢复材料")
    tmp = Path(tempfile.mkdtemp(prefix=".incoming-", dir=ARTIFACTS))
    try:
        shutil.copytree(PKG, tmp, dirs_exist_ok=True, symlinks=True)
        verify(tmp)
        os.rename(tmp, dest)
    finally:
        if tmp.exists():
            shutil.rmtree(tmp)


def cfg_files(cfg):
    need(cfg.is_dir() and not cfg.is_symlink(), "缺少私有配置版本")
    files = {}
    for p in cfg.rglob("*"):
        need(not p.is_symlink() and (p.is_dir() or p.is_file()), "配置内有异常文件类型")
        if p.is_file():
            files[p.relative_to(cfg).as_posix()] = filehash(p)
    return files


def configuration(m, previous, src):
    spec, _ = contract(PKG, m)
    need(ctx.input or m["environmentMaterial"]["state"] == "external", "受保护交付缺少解密输入")
    if previous and audit_mode(previous) != audit_mode(m):
        need(m["scope"] == "full", "切换审计模式需要全量包")
        need(ctx.input, "切换审计模式需要对应的新配置")
    if ctx.input:
        collect(PKG, m, src)
    else:
        need(previous, "初装缺少受控配置")
        for service in spec["imports"]:
            old = previous["services"][service]
            folder = REVISIONS / old["config"]
            for name in [
                "compose.env",
                "runtime/common.env",
                f"runtime/{service}.env",
                *["nacos/" + spec["group"] + "/" + n for n in spec["imports"][service]],
            ]:
                original = folder / name
                target = src / name
                need(original.is_file(), "缺少原配置，请提供对应的配置版本")
                if target.exists():
                    need(filehash(original) == filehash(target), "共享配置不同，需显式提供一致的新版本")
                else:
                    target.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copyfile(original, target)
    compose, parts, identity, targets = validate_config(PKG, m, src)
    return compose, parts, identity, targets, key(cfg_files(src))


def install_configuration(src, revision, mutate, phase):
    if mutate:
        dest = REVISIONS / revision
        if dest.exists():
            need(key(cfg_files(dest)) == revision, "配置版本已变化")
            for path in (src / "field-keys").glob("*.json"):
                stored_field(dest, path.stem, filehash(path))
        else:
            temp = Path(tempfile.mkdtemp(prefix=".incoming-", dir=REVISIONS))
            try:
                shutil.copytree(src, temp, dirs_exist_ok=True)
                os.rename(temp, dest)
            finally:
                if temp.exists():
                    shutil.rmtree(temp)
    elif phase == "P5":
        shutil.copytree(src, CHECK_DATA / revision, ignore=shutil.ignore_patterns("field-keys"))


def security_inputs(cfg, inputs):
    from runtime_env import read_env
    from materials import interpolate

    peers, historical = {}, {}
    for s, files in inputs.items():
        env = {**read_env(cfg / "runtime/common.env"), **read_env(cfg / f"runtime/{s}.env")}
        peers[s] = {
            name: key(value)
            for name, value in env.items()
            if name.endswith(("_AUTHORITY_HMAC_KEY", "_MUTATION_HMAC_KEY"))
            or name in ("AUDIT_IAM_KEY", "AUDIT_FILE_KEY")
        }
        keys = {}
        for name in files:
            if not name.startswith("nacos/"):
                continue
            security = (yaml.safe_load((cfg / name).read_text()) or {}).get("ingot", {}).get("security", {})
            ledger = security.get("ledger", {})
            if "index-key" in ledger:
                keys["ledger-index"] = key(interpolate(ledger["index-key"], env))
            for kid, ref in ledger.get("encryption-keys", {}).items():
                keys["ledger/" + kid] = key(interpolate(ref, env))
            for kid, pair in security.get("crypto", {}).get("hybrid", {}).get("key-pairs", {}).items():
                keys["hybrid/" + kid] = key(pair["public-key"])
        historical[s] = keys
    return peers, historical


def preserve_keys(before, after):
    need(all(after.get(k) == v for k, v in before["historical"].items()), "历史密钥缺失或发生替换")


def compatible(rows):
    shared, used = {}, set()
    audit_db = rows.get("audit", {}).get("targets", {}).get("audit/mysql")
    for s, row in rows.items():
        if audit_db and s != "audit":
            need(audit_db != row.get("targets", {}).get(s + "/mysql"), "审计库必须独立")
        for name, fingerprint in row.get("historical", {}).items():
            if name == "field/scope":
                need(shared.setdefault(name, fingerprint) == fingerprint, "字段密钥作用域不一致")
            elif name == "field/index" or name.startswith("field/data/"):
                need(fingerprint not in used, "字段密钥不得跨服务、用途或版本复用")
                used.add(fingerprint)
        for name, h in row.get("peers", {}).items():
            need(shared.setdefault(name, h) == h, "服务间凭据发生变化，需联动更新 " + name)
        for name, h in row["inputs"].items():
            if name.startswith("nacos/") or name == "runtime/common.env":
                need(shared.setdefault(name, h) == h, "共享配置需要联动更新 " + name)


def stored_field(folder, service, expected):
    from runtime_env import read_env

    name = field_name(service)
    sums = cfg_files(folder)
    need(key(sums) == folder.name and sums.get(name) == expected, "已安装的字段密钥版本不完整 " + service)
    variables = {**read_env(folder / "runtime/common.env"), **read_env(folder / f"runtime/{service}.env")}
    return field_history(folder, service, ctx.env, variables)


def select_field(src, revision, service, previous, variables, inputs, historical):
    name = field_name(service)
    current = previous.get("fieldRevision")
    if current:
        prior = stored_field(REVISIONS / current, service, previous["inputs"][name])
        need(all(previous["historical"].get(k) == v for k, v in prior.items()), "已安装字段密钥记录不符")
    if (src / name).is_file():
        chosen, folder = revision, src
    elif current:
        chosen, folder = current, REVISIONS / current
    else:
        return None
    historical.update(field_history(folder, service, ctx.env, variables))
    inputs[name] = filehash(folder / name)
    if current and previous["inputs"][name] == inputs[name]:
        return current
    if previous and not current and field_mounts(previous):
        # 首次接管原有外置挂载时，先按原容器实际挂载核实同一份文件。
        need(host("field-match", service, inputs[name]) == "matched", "原外置字段密钥与交付不符 " + service)
    return chosen


def field_mounts(row):
    return [v for v in row["model"]["volumes"] if isinstance(v, dict) and v.get("target") == FIELD_MOUNT]


def sign_service(service, row):
    model = row["model"]
    semantic = dict(model, env_file=["common", service])
    semantic.pop("labels", None)
    sig = key([row["image"]["imageId"], semantic, row["inputs"]])
    row["signature"] = sig
    model["labels"] = {"io.ingot.instance": ctx.owner, "io.ingot.revision": sig}


def candidate(m, previous, mutate):
    validate_manifest(m)
    if not m["services"]:
        return components_only(m, previous)
    with tempfile.TemporaryDirectory() as tmp:
        src = Path(tmp)
        compose, inputs, identity, targets, revision = configuration(m, previous, src)
        result = build_candidate(m, previous, src, compose, inputs, identity, targets, revision)
        # 全部域、历史版本及共享配置核对通过后，才允许写入安装根。
        install_configuration(src, revision, mutate, m.get("phase"))
        return result


def build_candidate(m, previous, src, compose, inputs, identity, targets, revision):
    from runtime_env import read_env

    models = yaml.safe_load((PKG / "services/docker-compose.standalone.yml").read_text())["services"]
    rows = copy.deepcopy(previous["services"]) if previous else {}
    if audit_mode(m) != "CENTRAL":
        rows.pop("audit", None)
    peers, historical = security_inputs(src, inputs)
    common = read_env(src / "runtime/common.env")
    nacos, fields = {}, {}
    for name in inputs:
        v = {**common, **read_env(src / f"runtime/{name}.env")}
        nacos[name] = [
            v["NACOS_SERVER_ADDR"],
            v.get("NACOS_NAMESPACE", "ingot"),
            v.get("NACOS_GROUP", m["environment"].upper() + "_GROUP"),
        ]
        if name in FIELD_SERVICES:
            fields[name] = select_field(src, revision, name, rows.get(name, {}), v, inputs[name], historical[name])

    if previous:
        need(not identity or previous["incarnation"] == identity, "账本实例身份冲突")
        identity = previous["incarnation"]
    need(identity, "缺少完整实例身份")
    for image in m["services"]:
        s = image["service"]
        allowance = m["compatibility"][s]
        migrations = {name: m["files"][name]["sha256"] for name in allowance.get("migrations", [])}
        if s in rows:
            preserve_keys(rows[s], historical[s])
            old = rows[s]["image"]["version"]
            need(
                (old == image["version"] and migrations == rows[s]["migrations"])
                or old in allowance["sourceVersions"],
                "缺少可验证的升级来源 " + s,
            )
        model = service_model(models["ingot-" + s], image, compose, ctx.root, revision, ctx.instance, fields.get(s))
        # 后续仅升级 Gateway 时也沿用已安装的前端入口，避免重新打开后端直连。
        proxy = m["components"].get("proxy", {})
        if proxy.get("state") != "included" and previous:
            proxy = previous["frontend"].get("proxy", {}).get("definition", {})
        if s == "gateway" and proxy.get("web"):
            model.pop("ports", None)
            model["environment"] = [item for item in model["environment"]
                                    if not item.startswith(("VIRTUAL_", "LETSENCRYPT_", "ACME_HOST="))]
        rows[s] = dict(
            image=image,
            bundle=ctx.bundle,
            transport=m["transport"],
            config=revision,
            model=model,
            inputs=inputs[s],
            targets={k: v for k, v in targets.items() if k.startswith(s + "/")},
            nacosTarget=nacos[s],
            compatibility=allowance,
            migrations=migrations,
            peers=peers[s],
            historical=historical[s],
        )
        if fields.get(s):
            rows[s]["fieldRevision"] = fields[s]
        sign_service(s, rows[s])
    compatible(rows)
    return assemble(m, previous, rows, identity)


def assemble(m, previous, rows, identity):
    frontend = copy.deepcopy(previous["frontend"]) if previous else {}
    for n in ("platform", "tenant", "proxy"):
        if m["components"].get(n, {}).get("state") == "included":
            frontend[n] = dict(bundle=ctx.bundle, definition=m["components"][n])
    mode = audit_mode(m if m["services"] else previous)
    result = dict(services=rows, incarnation=identity, frontend=frontend, tool=ctx.bundle, auditMode=mode)
    if m.get("phase") == "P5":
        result["maintenanceProtocol"] = 1
        result["middleware"] = components.merge(m, previous, ctx.bundle)
    return result


def components_only(m, previous):
    """只更新中间件或前端。服务镜像、配置和实例身份沿用已验证基线。"""
    need(previous, "只含中间件或前端的包需要已验证的实例基线")
    need(not ctx.input, "只含中间件或前端的包不接收实例配置，请去掉配置参数")
    return assemble(m, previous, copy.deepcopy(previous["services"]), previous["incarnation"])


def port_preflight(r):
    for port in r["services"].get("gateway", {}).get("model", {}).get("ports", []):
        host("port", port["published"])


def paths(r):
    return {label: address for row in r["services"].values() for label, address in row["targets"].items()}


def validate_assets(r, selected):
    for bundle in {
        r["tool"],
        *[r["services"][s]["bundle"] for s in selected],
        *[v["bundle"] for v in r["frontend"].values()],
        *[v["bundle"] for v in r.get("middleware", {}).values()],
    }:
        verify(ARTIFACTS / bundle)
    for s in selected:
        row = r["services"][s]
        need(key(cfg_files(REVISIONS / row["config"])) == row["config"], "历史配置不完整 " + s)
        if row.get("fieldRevision"):
            revision = row["fieldRevision"]
            stored_field(REVISIONS / revision, s, row["inputs"][field_name(s)])
            need(field_mounts(row) == [field_bind(ctx.root, revision, s)], "字段密钥挂载与记录不符")


def ensure_images(r, selected):
    for s in selected:
        row = r["services"][s]
        i = row["image"]
        host(
            "image",
            row["transport"],
            i.get("repoDigest", i["reference"]),
            i["imageId"],
            i["platform"],
            row["bundle"] + "/" + i.get("file", ""),
            i.get("sha256", "-"),
        )


def journal(a, phase):
    a["phase"] = phase
    a["updatedAt"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    write(STATE / "attempts" / (a["id"] + ".json"), a)
    write(PENDING, a)


def component_hashes(folder, r):
    files = [folder / f"middleware-{name}.json" for name in r.get("middleware", {})]
    return {path.name: filehash(path) for path in files}


def begin(r, prior, selected, actual, kind, plan, source):
    rid = "deploy-" + uuid.uuid4().hex[:24]
    r.update(
        id=rid,
        parent=prior["id"] if prior else "",
        instance=ctx.instance,
        environment=ctx.env,
        owner=ctx.owner,
    )
    d = RELEASES / rid
    d.mkdir()
    write(d / "record.json", r)
    write(
        d / "compose.json",
        dict(
            services={"ingot-" + s: v["model"] for s, v in r["services"].items()},
            networks={"extnet": {"name": ctx.instance + "-net", "external": True}},
        ),
    )
    for n, row in r.get("middleware", {}).items():
        write(
            d / ("middleware-" + n + ".json"),
            components.compose(
                n, row, ARTIFACTS / row["bundle"], ctx.root, ctx.instance, ctx.owner, ctx.platform
            ),
        )
    if r["frontend"]:
        handover = d / "frontend"
        handover.mkdir()
        for n, row in r["frontend"].items():
            (handover / n).symlink_to("../../../artifacts/" + row["bundle"] + "/frontend/" + n)
    write(d / "targets.json", paths(r))
    a = dict(
        id=rid,
        kind=kind,
        plan=plan,
        source=source,
        selected=sorted(selected),
        baseline=r["parent"],
        before=container_ids(actual),
        changed=[],
        verifiedLive={},
        receipt=None,
        candidate=key({k: v for k, v in r.items() if k != "external"}),
        compose=filehash(d / "compose.json"),
        targets=filehash(d / "targets.json"),
        components=component_hashes(d, r),
    )
    journal(a, "prepared")
    return a


def external(a, r, prior):
    p = Path("/proof")
    expected = {
        n: h for row in r["services"].values() for n, h in row["inputs"].items() if n.startswith("nacos/")
    }
    template = dict(
        plan=a["plan"],
        owner=ctx.owner,
        incarnation=r["incarnation"],
        target=key(paths(r)),
        nacos=expected,
        databases={s: "" for s in r["services"] if s not in ("bff", "gateway")},
        ledger="",
        switchStopped=False,
        compatible=False,
        backup="",
        operator="",
        reference="",
        expiresUnix=0,
    )
    if p.is_file():
        e = read(p)
        for n in ("plan", "owner", "incarnation", "target", "nacos"):
            need(e.get(n) == template[n], "外部核验回执与计划或目标不符 " + n)
        need(
            set(e["databases"]) == set(template["databases"])
            and all(isinstance(v, str) and v for v in e["databases"].values())
            and e["ledger"] in ("PREPARE", "REQUIRED")
            and e["compatible"] is True
            and all(isinstance(e.get(k), str) and e[k].strip() for k in ("backup", "operator", "reference")),
            "外部基线、备份或兼容性核验不完整",
        )
        if a["kind"] == "rollback":
            need(e["ledger"] != "REQUIRED" or e["switchStopped"] is True, "REQUIRED 账本须先协调 stop-switch")
        if prior and prior.get("external", {}).get("ledger") == "REQUIRED":
            need(e["ledger"] == "REQUIRED", "账本状态倒退")
        need(isinstance(e.get("expiresUnix"), int) and time.time() < e["expiresUnix"], "外部核验回执已过期")
        if a.get("receipt"):
            stable = (
                "plan",
                "owner",
                "incarnation",
                "target",
                "nacos",
                "databases",
                "ledger",
                "compatible",
                "backup",
            )
            need(all(a["receipt"][k] == e[k] for k in stable), "同一计划外部状态已变化，请核对现场")
        a["receipt"] = e
        journal(a, a["phase"])
    if not a.get("receipt") or a["receipt"]["expiresUnix"] <= time.time():
        write(RELEASES / a["id"] / "external.example.json", template)
        raise Pending(
            "pending-external",
            plan=a["plan"],
            record=a["id"],
            requires="external.example.json",
            next="核验数据库位点、配置回读、账本及备份后用 --evidence 重跑原命令",
        )


def proceed(a):
    d = RELEASES / a["id"]
    r = read(d / "record.json")
    prior = record(a["baseline"]) if a["baseline"] else None
    live = current()
    if live and live["id"] == a["id"]:
        journal(a, "completed")
        PENDING.unlink()
        return a["id"]
    need((live["id"] if live else "") == a["baseline"], "已验证基线发生变化")
    candidate = {k: v for k, v in r.items() if k != "external"}
    need(
        a["candidate"] == key(candidate)
        and a["compose"] == filehash(d / "compose.json")
        and a["targets"] == filehash(d / "targets.json"),
        "未结部署记录或编排发生变化",
    )
    actual = observe()
    scope = a["selected"]
    retiring = "audit" in a["before"] and "audit" not in r["services"]
    managed = set(scope) | ({"audit"} if retiring else set())
    if retiring and ("audit" in actual or "audit" not in a["changed"]):
        need(container_ids(actual).get("audit") == a["before"]["audit"], "待停用审计容器已变化")
    drift(prior, actual, managed)
    need(
        all(container_ids(actual).get(s) == v for s, v in a["before"].items() if s not in managed),
        "范围外容器身份或启动时间已变化",
    )
    for s in scope:
        if s not in a["changed"]:
            need(container_ids(actual).get(s) == a["before"].get(s), "替换前现场已变化 " + s)
        elif s in actual:
            old = prior and prior["services"].get(s)
            need(
                live_matches(r["services"][s], actual[s]) or (old and live_matches(old, actual[s])),
                "未结计划的容器身份不明",
            )
    validate_assets(r, scope)
    host("compose", a["id"], "config")
    port_preflight(r)
    if r.get("maintenanceProtocol"):
        need(a.get("components", {}) == component_hashes(d, r), "中间件编排变化")
        host("network", "create")

        def pending(attempt, kind, plan):
            journal(attempt, "pending-" + kind)
            raise Pending(
                "pending-external",
                record=r["id"],
                action=kind,
                plan=plan["id"],
                steps=plan["steps"],
                next=f"查看 {kind}-plan.json 后执行 ./deploy.sh {kind} apply --plan {plan['id']}",
            )

        result = change_plan.process(ctx, a, r, prior, ARTIFACTS, d, host, authorize, pending)
        if result is not None:
            return result
        a.pop("maintenance", None)
    if a.get("bootstrapReady") and ctx.op == "install" and prior is None:
        host("network", "create")
        ensure_images(r, ["auth"])
        outcome = host("ledger", r["id"])
        need(outcome in ("ok", "skip"), outcome)
    external(a, r, prior)
    host("network", "create")
    host("connect", json.dumps(paths(r)))
    ensure_images(r, scope)
    for s in ORDER:
        if s not in scope:
            continue
        row = r["services"][s]
        if not (live_matches(row, actual.get(s)) and actual[s]["status"] == "running"):
            if s not in a["changed"]:
                a["changed"].append(s)
            journal(a, "replacing")
            host("compose", a["id"], "up", "ingot-" + s)
        if s == "audit":
            # 等接收端就绪后再替换事件来源。
            deadline = time.monotonic() + ctx.timeout
            while True:
                live_audit = observe().get(s)
                if live_matches(row, live_audit) and live_audit["health"] == "healthy":
                    break
                if time.monotonic() >= deadline:
                    journal(a, "failed-health")
                    raise Invalid("健康检查超时 audit")
                time.sleep(ctx.interval)
    journal(a, "verifying")
    deadline = time.monotonic() + ctx.timeout
    streak = 0
    while True:
        actual = observe()
        drift(prior, actual, managed)
        need(
            all(container_ids(actual).get(s) == v for s, v in a["before"].items() if s not in managed),
            "范围外容器已变化",
        )
        missing = [
            s
            for s, row in r["services"].items()
            if not live_matches(row, actual.get(s)) or actual[s]["health"] != "healthy"
        ]
        streak = 0 if missing else streak + 1
        if streak >= ctx.count:
            break
        if time.monotonic() >= deadline:
            journal(a, "failed-health")
            raise Invalid("健康检查超时 " + ",".join(missing))
        time.sleep(min(ctx.interval, max(0, deadline - time.monotonic())))
    if retiring and "audit" in actual:
        need(container_ids(actual)["audit"] == a["before"]["audit"], "待停用审计容器已变化")
        if "audit" not in a["changed"]:
            a["changed"].append("audit")
        journal(a, "retiring-audit")
        host("retire-audit", actual["audit"]["id"])
        del actual["audit"]
        need(container_ids(observe()) == container_ids(actual), "停用审计服务后现场已变化")
    checks = {"affected-calls", "gateway-routing"}
    if set(scope) & {"gateway", "bff", "auth", "iam", "security"}:
        checks |= SIGNIN
    if "audit" in managed:
        checks.add("audit-mode-and-delivery")
    if "auth" in scope:
        checks.add("auth-ledger-readiness")
    if "iam" in scope:
        checks.add("iam-mutation-readiness")
    if r["frontend"]:
        checks.add("frontend-proxy")
    ticket = dict(plan=a["plan"], record=a["id"], runtime=key(container_ids(actual)), checks=sorted(checks))
    a["verifiedLive"] = container_ids(actual)
    journal(a, "pending-acceptance")
    write(d / "acceptance.example.json", dict(ticket, operator="", reference=""))
    if not Path("/acceptance").is_file():
        raise Pending("pending-acceptance", **ticket, next="完成所列检查后以 --acceptance 重跑同一命令")
    accepted = read(Path("/acceptance"))
    need(
        all(accepted.get(k) == v for k, v in ticket.items())
        and accepted.get("operator")
        and accepted.get("reference"),
        "验收回执缺项或现场已变化",
    )
    r["external"] = a["receipt"]
    write(d / "record.json", r)
    need(time.time() < a["receipt"]["expiresUnix"], "外部核验回执已过期")
    write(
        d / "verified.json",
        dict(
            record=key(r),
            compose=filehash(d / "compose.json"),
            containers=container_ids(actual),
            accepted=accepted,
            time=time.time_ns(),
        ),
    )
    host("activate", a["id"])
    journal(a, "completed")
    PENDING.unlink()
    return a["id"]


def history():
    return sorted(
        (record(p.parent.name) for p in RELEASES.glob("deploy-*/verified.json")),
        key=lambda r: read(RELEASES / r["id"] / "verified.json")["time"],
        reverse=True,
    )


def authorize(plan, action):
    need(ctx.plan == plan, "计划已过期，请重新预览")
    if Path("/approval").is_file():
        proof = read(Path("/approval"))
        need(
            proof.get("plan") == plan
            and proof.get("action") == action
            and proof.get("owner") == ctx.owner
            and proof.get("operator")
            and proof.get("reference")
            and time.time() < proof.get("expiresUnix", 0),
            "缺少有效的计划授权",
        )
    else:
        host("confirm", plan)
        proof = dict(plan=plan, action=action, owner=ctx.owner, reference="interactive")
        if action.endswith("-apply"):
            proof["backup"] = host("backup", action)
            proof["exclusiveWindow"] = True
    write(STATE / "authorizations" / (plan + ".json"), proof)
    return proof


def retain_field(service, target, latest):
    """回退应用时，继续挂载已可能产生新密文的最新密钥环。"""
    from runtime_env import read_env

    revision = latest.get("fieldRevision")
    if not revision:
        return
    mounts = field_mounts(target)
    need(len(mounts) == 1, "回退目标不支持字段密钥挂载 " + service)
    name = field_name(service)
    folder = REVISIONS / revision
    expected = latest["inputs"][name]
    history = stored_field(folder, service, expected)
    runtime = REVISIONS / target["config"] / "runtime"
    env = {**read_env(runtime / "common.env"), **read_env(runtime / f"{service}.env")}
    field_history(folder, service, ctx.env, env)
    for row in (target, latest):
        for k, v in row["historical"].items():
            if k.startswith("field/"):
                need(history.get(k) == v, "回退所需字段密钥缺失或已替换")
    target["historical"].update(history)
    target["inputs"][name] = expected
    target["fieldRevision"] = revision
    mounts[0].update(field_bind(ctx.root, revision, service))
    sign_service(service, target)


def rollback(prior, active):
    need(prior, "没有已验证版本可回退")
    if ctx.plan and active and active["kind"] == "rollback":
        need(ctx.plan == active["plan"] and not ctx.target and not ctx.service, "未结回退计划冲突")
        authorize(ctx.plan, "rollback")
        return proceed(active)
    actual = observe()
    if ctx.plan:
        need(not ctx.target and not ctx.service, "执行计划时不得覆盖服务或目标")
        need(re.fullmatch("plan-[a-f0-9]{24}", ctx.plan), "计划标识无效")
        saved = read(STATE / "plans" / (ctx.plan + ".json"))
        service, target = saved["service"], saved["to"]
    else:
        service, target = ctx.service, ctx.target
    need(not service or service in prior["services"], "未知服务")
    if active:
        need(active["kind"] != "rollback", "请续办未结回退计划")
    allowed = set(active["changed"]) if active else set()
    drift(prior, actual, allowed)
    if active:
        attempted = read(RELEASES / active["id"] / "record.json")
        need(active["candidate"] == key({k: v for k, v in attempted.items() if k != "external"}),
             "未结部署记录发生变化")
        need(
            all(
                s not in actual
                or (
                    (s in attempted["services"] and live_matches(attempted["services"][s], actual[s]))
                    or (s in prior["services"] and live_matches(prior["services"][s], actual[s]))
                )
                for s in allowed
            ),
            "失败现场尚未核实",
        )
        need(not service or allowed <= {service}, "失败范围需要联动恢复")
    if target:
        old = record(target)
    elif active:
        old = prior
    else:
        old = next(
            (
                h
                for h in history()
                if h["id"] != prior["id"]
                and (
                    not service
                    or (audit_mode(h) == audit_mode(prior) and service in h["services"]
                        and h["services"][service]["signature"] != prior["services"][service]["signature"])
                )
            ),
            None,
        )
    need(old, "缺少可用回退历史")
    r = copy.deepcopy(prior if service else old)
    if prior.get("maintenanceProtocol"):
        r["maintenanceProtocol"] = prior["maintenanceProtocol"]
        r["middleware"] = copy.deepcopy(prior.get("middleware", {}))
    if service:
        need(audit_mode(old) == audit_mode(prior) and service in old["services"], "切换审计模式需要整套恢复")
        need(old["frontend"] == prior["frontend"], "前端变化需整套恢复或提供联动计划")
        r["services"][service] = copy.deepcopy(old["services"][service])
    need(old["incarnation"] == prior["incarnation"], "历史账本实例不同")
    selected = [service] if service else sorted(r["services"])
    for s in selected:
        latest = attempted if s in allowed else prior
        if s in latest["services"]:
            retain_field(s, r["services"][s], latest["services"][s])
        if s in prior["services"]:
            preserve_keys(prior["services"][s], r["services"][s]["historical"])
    compatible(r["services"])
    validate_assets(r, selected)
    need(
        active
        or audit_mode(r) != audit_mode(prior)
        or r["frontend"] != prior["frontend"]
        or any(r["services"][s]["signature"] != prior["services"][s]["signature"] for s in selected),
        "目标已生效，无需恢复",
    )
    preview = dict(
        service=service,
        to=old["id"],
        baseline=prior["id"],
        owner=ctx.owner,
        actual=container_ids(actual),
        pending=active and active["id"],
        scope=selected,
        external=key(prior["external"]),
        target=key(r["services"]),
    )
    plan = "plan-" + key(preview)[:24]
    if not ctx.plan:
        write(STATE / "plans" / (plan + ".json"), preview)
        return dict(
            plan=plan,
            scope=selected,
            source=prior["id"],
            target=old["id"],
            owner=ctx.owner,
            impact="维护窗口内按范围重建",
            requires="外部兼容性和已验备份，恢复后业务复验",
        )
    authorize(plan, "rollback")
    if active:
        active["supersededBy"] = plan
        write(STATE / "attempts" / (active["id"] + ".json"), active)
    a = begin(r, prior, selected, actual, "rollback", plan, old["id"])
    return proceed(a)


def cleanup(prior, active):
    records = history()
    keep = {r["id"] for r in records[: ctx.retain + 1]}
    keep.update(p.name for p in (STATE / "keep").glob("deploy-*"))
    if prior:
        keep.add(prior["id"])
    if active:
        keep.update([active["id"], active["baseline"], active["source"]])
    remove = [r["id"] for r in records if r["id"] not in keep]
    # 失败记录、未结现场及显式标记均保留对应制品。配置版本可含历史密钥，保留独立备份策略。
    bundles = set()
    for p in RELEASES.glob("deploy-*/record.json"):
        if p.parent.name in remove:
            continue
        r = read(p)
        bundles.update(row["bundle"] for row in r["services"].values())
        bundles.update(v["bundle"] for v in r["frontend"].values())
        bundles.update(v["bundle"] for v in r.get("middleware", {}).values())
        bundles.add(r["tool"])
    bundles.add((STATE / "bootstrap").read_text().strip())
    unused = sorted(
        p.name for p in ARTIFACTS.iterdir() if re.fullmatch("[0-9a-f]{64}", p.name) and p.name not in bundles
    )
    plan = "clean-" + key([ctx.owner, remove, unused, sorted(keep)])[:24]
    if not ctx.plan:
        return dict(plan=plan, owner=ctx.owner, records=remove, artifacts=unused)
    authorize(plan, "cleanup")
    for rid in remove:
        shutil.rmtree(RELEASES / rid)
    for bundle in unused:
        shutil.rmtree(ARTIFACTS / bundle)
    return dict(removed=remove, artifacts=unused)


def ci_authorization(manifest, prior, active):
    proof = read(Path("/ci-approval"))
    expected = dict(environment=ctx.env, instance=ctx.instance, root=ctx.root, action=ctx.op,
                    sha256=ctx.bundle, scope=manifest["scope"], current=prior["id"] if prior else "none",
                    plan=active["plan"] if active else "new")
    need(all(proof.get(k) == v for k, v in expected.items()), "CI 审批与目标、制品、基线或计划不匹配")
    need(isinstance(proof.get("expiresUnix"), int) and proof["expiresUnix"] > time.time(), "CI 审批已过期")
    for field in ("requester", "approver", "reference"):
        value = proof.get(field)
        need(isinstance(value, str) and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.@-]{0,127}", value),
             "CI 审批身份或引用缺失")
    need(ctx.env != "prod" or proof["requester"] != proof["approver"], "PROD 需要独立审批")
    audit = {**expected, **{k: proof[k] for k in ("requester", "approver", "reference", "expiresUnix")}}
    write(STATE / "authorizations" / ("ci-" + key(audit) + ".json"), {**audit, "checkedUnix": int(time.time())})


def maintain_ledger(prior, active):
    chosen = read(RELEASES / active["id"] / "record.json") if active else prior
    need(chosen and chosen.get("id") and chosen.get("services", {}).get("auth"), "没有可维护的 Auth 部署记录")
    ensure_images(chosen, ["auth"])
    outcome = host("ledger", chosen["id"])
    need(outcome in ("ok", "skip"), outcome)
    return dict(record=chosen["id"], ledger=outcome)


def execute():
    prior = current()
    active = read(PENDING) if PENDING.exists() else None
    identity = STATE / "identity.json"
    if identity.exists():
        need(read(identity) == dict(owner=ctx.owner, name=ctx.instance, env=ctx.env), "安装根或实例身份不符")
    if ctx.op == "status":
        return dict(
            verified=prior and prior["id"],
            verifiedArtifact=prior and prior["tool"],
            versions={s: v["image"]["version"] for s, v in (prior or {}).get("services", {}).items()},
            actual=observe(),
            operation=active
            and {k: active[k] for k in ("id", "plan", "kind", "phase", "selected", "changed", "source")},
            frontend=(prior or {}).get("frontend", {}),
            maintenance=(active or {}).get("maintenance"),
            next=active and "核对现场后续办原计划或预览 rollback",
        )
    if ctx.op == "ledger-apply":
        return maintain_ledger(prior, active)
    if ctx.op.endswith("-apply"):
        need(active and ctx.plan and ctx.op in ("db-apply", "nacos-apply", "middleware-apply"), "缺少未结部署及明确计划")
        return proceed(active)
    if ctx.op == "rollback":
        return rollback(prior, active)
    if ctx.op == "cleanup":
        return cleanup(prior, active)
    if ctx.op in ("logs", "start", "stop", "restart"):
        need(prior, "没有已验证部署")
        need(not active or ctx.op == "logs", "存在未结操作，请先核对 status")
        selected = [ctx.service] if ctx.service else sorted(prior["services"])
        need(set(selected) <= set(prior["services"]), "未知服务")
        actual = observe()
        if ctx.op != "logs":
            drift(prior, actual, set(selected) if ctx.op == "start" else ())
            for s in selected:
                need(s not in actual or (s in prior["services"] and live_matches(prior["services"][s], actual[s])), "服务身份漂移")
            validate_assets(prior, selected)
            if ctx.op in ("start", "restart"):
                ensure_images(prior, selected)
                need(host("network", "inspect") == "owned", "实例网络缺失")
        host("compose", prior["id"], "up" if ctx.op == "start" else ctx.op, *["ingot-" + s for s in selected])
        actual = observe()
        if ctx.op in ("start", "restart"):
            deadline = time.monotonic() + ctx.timeout
            healthy = 0
            while True:
                healthy = (
                    healthy + 1
                    if all(
                        live_matches(prior["services"][s], actual.get(s)) and actual[s]["health"] == "healthy"
                        for s in selected
                    )
                    else 0
                )
                if healthy >= ctx.count:
                    break
                need(time.monotonic() < deadline, "维护后健康检查超时")
                time.sleep(min(ctx.interval, max(0, deadline - time.monotonic())))
                actual = observe()
        if ctx.op != "logs":
            write(STATE / "live.json", dict(record=prior["id"], containers=container_ids(actual)))
        return dict(services=selected, actual=actual)
    m = read(PKG / "manifest.json")
    validate_manifest(m)
    if ctx.ci:
        ci_authorization(m, prior, active)
    if ctx.op == "install":
        need(m["scope"] == "full", "首次安装需要对应审计模式的全量包")
        if prior and not active:
            need(prior["tool"] == ctx.bundle, "实例已安装，请使用 upgrade")
            drift(prior, observe())
            return prior["id"]
    if ctx.op == "upgrade" or (ctx.op == "check" and m["scope"] != "full"):
        need(prior, "更新包需要已验证的实例基线")
    if active and ctx.op != "check":
        need(active["kind"] == ctx.op and active["source"] == ctx.bundle, "存在冲突计划，请核对 status")
        host("pin", ctx.bundle)
        return proceed(active)
    actual = observe()
    drift(prior, actual)
    network = host("network", "inspect")
    if prior:
        need(network == "owned", "已安装网络缺失")
    selected = [row["service"] for row in m["services"]]
    r = candidate(m, prior, ctx.op != "check")
    port_preflight(r)
    if ctx.op == "check":
        checks = {}
        if network == "owned":
            if not r.get("middleware"):
                host("connect", json.dumps(paths(r)))
            if r.get("maintenanceProtocol"):
                for kind in ("db", "nacos"):
                    for service, row, req, bff in change_plan.requests(
                        kind, selected, r["services"], prior, lambda row: PKG, prior is None, prior is not None
                    ):
                        req["record"] = "check"
                        actual = change_plan.probe(host, kind, service, row, "check", req, bff)
                        checks[kind + "/" + service] = actual
        return dict(
            maintenance=checks,
            environment=ctx.env,
            scope=selected,
            network=network,
            baseline=prior and prior["id"],
            connectivity=("随包中间件就绪后复查连接" if r.get("middleware") else "已从实例网络验证")
            if network == "owned"
            else "待创建实例网络后验证",
            impact="维护窗口内按所列范围启动或替换服务",
            external="写入和切换前核对外部设施与业务验收回执",
        )
    retain_bundle()
    if not identity.exists():
        write(identity, dict(owner=ctx.owner, name=ctx.instance, env=ctx.env))
    plan = (
        "plan-" + key([ctx.owner, ctx.op, ctx.bundle, prior and prior["id"], r, container_ids(actual)])[:24]
    )
    a = begin(r, prior, selected, actual, ctx.op, plan, ctx.bundle)
    host("pin", ctx.bundle)
    return proceed(a)


class Context:
    def __init__(self, args):
        self.ci = args[-1] == "ci"
        if self.ci:
            args = args[:-1]
        (
            self.op,
            self.root,
            self.env,
            self.instance,
            self.owner,
            self.bundle,
            self.tool,
            self.platform,
            flag,
            self.service,
            self.target,
            self.plan,
            t,
            i,
            n,
            r,
        ) = args
        self.input = flag == "true"
        self.timeout, self.interval, self.count, self.retain = map(int, (t, i, n, r))


if __name__ == "__main__":
    os.umask(0o077)
    ctx = Context(sys.argv[1:])
    sys.path.insert(0, "/release/services")
    try:
        need(
            not ctx.service or ctx.op in ("rollback", "start", "stop", "restart", "logs"), "--service 不适用于该操作"
        )
        need(not ctx.target or ctx.op == "rollback", "--to 只用于回退预览")
        need(
            not ctx.plan or ctx.op in ("rollback", "cleanup", "db-apply", "nacos-apply", "middleware-apply"),
            "--plan 只用于回退或清理",
        )
        lock = os.open(STATE, os.O_RDONLY)
        try:
            fcntl.flock(
                lock,
                (fcntl.LOCK_SH if ctx.op in ("check", "status", "logs") else fcntl.LOCK_EX) | fcntl.LOCK_NB,
            )
        except BlockingIOError:
            raise Invalid("实例正被其他操作占用 " + ctx.root) from None
        result = execute()
        host("report", json.dumps(dict(status="success", result=result), ensure_ascii=False))
    except Pending as exc:
        host("report", json.dumps(exc.result, ensure_ascii=False))
        sys.exit(3 if exc.result["status"] == "pending-external" else 4)
    except Exception as exc:
        message = str(exc) if isinstance(exc, Invalid) else "配置、权限或记录格式错误，请核对当前步骤"
        host("report", json.dumps(dict(status="failed", message=message), ensure_ascii=False))
        sys.exit(1)
