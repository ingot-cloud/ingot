"""把逐库、逐配置的现场差异和授权绑定到一个部署记录。"""
import json
import os
import time
from materials import need, read, write, key
from components import ordered


def probe(host, kind, service, row, record, req, bff):
    reply = json.loads(
        host(
            "maintenance",
            kind,
            service,
            row["bundle"],
            row["config"],
            record,
            bff,
            ",".join(req["imports"]),
            json.dumps(req, separators=(",", ":")),
        )
    )
    if "result" in reply:
        return reply["result"]
    if not req["apply"] and reply.get("unavailable"):
        return dict(target=req["identity"], steps={"external": req["expected"]}, reason=reply["error"])
    need(False, service + " " + reply.get("error", "外部工具未返回结果"))


def requests(kind, selected, services, prior, package, fresh, upgrade=False):
    seen = set()
    for service in sorted(selected):
        row = services[service]
        archive = package(row)
        spec = read(archive / "nacos/requirements.json")
        group = spec["group"]
        req = dict(
            kind=kind,
            service=service,
            imports=spec["imports"][service],
            group=group,
            fresh=fresh or (upgrade and kind == "db" and service == "audit" and prior is not None
                            and service not in prior["services"] and set(selected) == set(services)),
            apply=False,
        )
        bff = "-"
        if kind == "db":
            address = row["targets"].get(service + "/mysql")
            if not address:
                continue
            contract = "databases/contracts/" + service + ".json"
            manifest = read(archive / "manifest.json")["files"]
            need(contract in manifest, "缺少数据结构核验契约 " + service)
            expected = {contract: manifest[contract]["sha256"], **row["migrations"]}
            sequence = archive / "databases/init/sequence.json"
            if sequence.is_file():
                files = read(sequence)["databases"][service]
                expected["initial-v1"] = key([(n, manifest[n]["sha256"]) for n in files])
            req.update(address=address, identity=address, expected=expected)
            if service == "auth":
                bff = services["bff"]["config"]
        else:
            items = {}
            identity = row.get("nacosTarget")
            need(identity, "旧部署缺少 Nacos 目标记录，请用完整配置重新接入")
            for name in req["imports"]:
                path = f"nacos/{group}/{name}"
                address = (tuple(identity), path)
                if address in seen:
                    continue
                seen.add(address)
                previous = (prior or {}).get("services", {}).get(service, {})
                items[name] = dict(
                    hash=row["inputs"][path],
                    previous=previous.get("inputs", {}).get(path),
                    unselected=any(
                        path in v["inputs"] and v.get("nacosTarget", identity) == identity
                        for s, v in services.items()
                        if s not in selected
                    ),
                )
            if not items:
                continue
            req.update(
                items=items,
                identity=identity,
                expected={n: dict(sha256=v["hash"], type="yaml") for n, v in items.items()},
            )
        yield service, row, req, bff


def valid_external(proof, target, expected, kind):
    return (
        isinstance(proof, dict)
        and proof.get("target") == target
        and proof.get("verified") == expected
        and all(
            isinstance(proof.get(k), str) and proof[k].strip() for k in ("executor", "readback", "backup")
        )
        and (kind != "db" or (proof.get("serverUuid") and proof.get("schemaHistory")))
        and isinstance(proof.get("expiresUnix"), int)
        and proof["expiresUnix"] > time.time()
    )


def automatic(kind, doc):
    """全新实例才可以不经逐项审批直接执行。已有数据、登记或外部执行都退回原流程。"""
    if kind == "middleware":
        return bool(doc) and all(item.get("state") == "missing" for item in doc.values())
    if kind == "db":
        # 增量仅能跟随同库的本次初装，另一库的 initialize 不能授权存量库迁移。
        for item in doc.values():
            rows = item.get("steps")
            if "reason" in item or not isinstance(rows, list) or not rows:
                return False
            if any(not isinstance(row, (list, tuple)) or len(row) != 3 for row in rows):
                return False
            if tuple(rows[0][:2]) != ("initial-v1", "initialize") or any(row[1] != "migrate" for row in rows[1:]):
                return False
        return bool(doc)
    if kind == "nacos":
        found = False
        for item in doc.values():
            if "reason" in item:
                return False
            steps = item.get("steps") or {}
            if not isinstance(steps, dict) or not steps:
                return False
            for diff in steps.values():
                if not isinstance(diff, dict) or diff.get("before") is not None:
                    return False
                found = True
        return found
    return False


def process(ctx, a, r, prior, artifacts, folder, host, authorize, pending):
    bootstrap = os.environ.get("INGOT_BOOTSTRAP") == "1" and prior is None and ctx.op == a["kind"] == "install" and not a.get("manualMaintenance")

    def installed_here(name):
        receipt = folder / ("middleware-" + name + "-verified.json")
        return receipt.is_file() and read(receipt).get("bootstrap") is True

    def inspect(kind):
        nonlocal bootstrap
        doc, inputs, observed = {}, {}, {}
        if kind == "middleware":
            for name in ordered(r.get("middleware", {})):
                state = host("component-status", r["id"], name)
                need(state in ("missing", "retained", "stopped", "unchanged", "changed"), "无法识别中间件现场")
                if bootstrap and state == "unchanged" and not installed_here(name):
                    # 已有组件不能被当作本次中断后的续办。
                    bootstrap = False
                if state != "unchanged":
                    doc[name] = dict(
                        state=state,
                        bundle=r["middleware"][name]["bundle"],
                        fingerprint=host("component-fingerprint", r["id"], name),
                    )
        else:
            for s, row, req, bff in requests(
                kind,
                a["selected"],
                r["services"],
                prior,
                lambda row: artifacts / row["bundle"],
                a["kind"] == "install",
                a["kind"] == "upgrade",
            ):
                req["record"] = r["id"]
                if bootstrap and kind == "nacos":
                    req["bootstrap"] = True
                    req["newBundledNacos"] = installed_here("nacos") and installed_here("mysql")
                actual = probe(host, kind, s, row, r["id"], req, bff)
                inputs[s] = (row, req, bff)
                observed[s] = actual["target"]
                if bootstrap and kind == "db" and not actual["steps"] and not actual.get("installedHere"):
                    bootstrap = False
                if "reason" in actual:
                    proof = folder / (kind + "-" + s + "-external.json")
                    if proof.is_file() and valid_external(
                        read(proof), actual["target"], req["expected"], kind
                    ):
                        continue
                if actual["steps"]:
                    doc[s] = actual
        return doc, inputs, observed

    for kind in ("middleware", "db", "nacos"):
        # 新实例依赖随包组件。先启动缺失组件，再在任何业务库写入前核对全部库和配置。
        doc, inputs, observed = inspect(kind)
        if bootstrap and doc and not automatic(kind, doc):
            bootstrap = False
        if bootstrap and kind == "db" and doc:
            preview, _, _ = inspect("nacos")
            if preview and not automatic("nacos", preview):
                bootstrap = False
        file = folder / (kind + "-plan.json")
        old = read(file) if file.is_file() else None
        applying = ctx.op == kind + "-apply"
        if applying:
            need(old and old["id"] == ctx.plan, "外部计划错误或已失效")
            for s, target in observed.items():
                if s in old["steps"]:
                    need(old["steps"][s]["target"] == target, "现场目标已变化")
        if not doc:
            if applying:
                return dict(plan=ctx.plan, action=kind, result="verified")
            continue
        plan = dict(record=r["id"], owner=r["owner"], operation=kind, target=a["candidate"], steps=doc)
        plan["id"] = "plan-" + key(plan)[:24]
        if not applying:
            if old and old["id"] != plan["id"]:
                write(folder / (old["id"] + ".json"), old)
            write(file, plan)
            a["maintenance"] = dict(action=kind, plan=plan["id"], steps=doc)
            if bootstrap:
                old = plan
            else:
                a["manualMaintenance"] = True
                pending(a, kind, plan)
        for s, value in doc.items():
            approved = old["steps"].get(s)
            if approved == value:
                continue
            if (
                kind == "nacos"
                and approved
                and "reason" not in value
                and value["target"] == approved["target"]
            ):
                need(all(approved["steps"].get(n) == v for n, v in value["steps"].items()), "配置计划漂移")
            else:
                need(False, "现场已变化，请重跑原部署命令并重新审批")
        if bootstrap:
            approval = dict(
                plan=plan["id"],
                action=kind + "-apply",
                owner=r["owner"],
                operator="bootstrap",
                reference="bootstrap",
                backup="fresh-instance",
                exclusiveWindow=True,
            )
            write(folder / (kind + "-bootstrap.json"), approval)
        else:
            approval = authorize(ctx.plan, ctx.op)
        need(
            isinstance(approval.get("backup"), str)
            and approval["backup"].strip()
            and (kind != "nacos" or approval.get("exclusiveWindow") is True),
            "请登记已核实的备份和 Nacos 独占窗口",
        )
        for s, actual in doc.items():
            if kind == "middleware":
                row = r["middleware"][s]
                image = next(i for i in row["definition"]["images"] if i["platform"] == ctx.platform)
                host(
                    "image",
                    row["transport"],
                    image.get("repoDigest", image["reference"]),
                    image["imageId"],
                    image["platform"],
                    row["bundle"] + "/" + image.get("file", ""),
                    image.get("sha256", "-"),
                )
                host("component-up", r["id"], s, actual["fingerprint"])
                need(host("component-status", r["id"], s) == "unchanged", "中间件尚未就绪 " + s)
            else:
                row, req, bff = inputs[s]
                if "reason" in actual:
                    proof = approval.get("external", {}).get(s)
                    need(
                        valid_external(proof, actual["target"], req["expected"], kind),
                        "缺少步骤、制品与读回绑定的外部凭据 " + s,
                    )
                    write(folder / (kind + "-" + s + "-external.json"), dict(proof, plan=ctx.plan))
                else:
                    req.update(
                        apply=True,
                        approved=old["steps"][s],
                        plan=old["id"],
                        authorization=approval["reference"],
                    )
                    verified = probe(host, kind, s, row, r["id"], req, bff)
                    need(not verified["steps"], "写入后仍有未验证步骤 " + s)
            write(
                folder / (kind + "-" + s + "-verified.json"),
                dict(plan=old["id"], target=s, result="verified", bootstrap=bootstrap, timeUnix=int(time.time())),
            )
        if bootstrap and not applying:
            continue
        return dict(plan=ctx.plan, action=kind, result="verified")
    a["bootstrapReady"] = bootstrap
    return None
