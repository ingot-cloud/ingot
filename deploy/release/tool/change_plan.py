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


def requests(kind, selected, services, prior, package, fresh):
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
            fresh=fresh,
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
        actions = []
        for item in doc.values():
            if "reason" in item:
                return False
            rows = item.get("steps") or []
            if not rows:
                return False
            for row in rows:
                action = row[1] if isinstance(row, (list, tuple)) and len(row) > 1 else None
                if action not in ("initialize", "migrate"):
                    return False
                actions.append(action)
        return "initialize" in actions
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
    bootstrap = os.environ.get("INGOT_BOOTSTRAP") == "1" and prior is None and getattr(ctx, "op", "") == "install"

    def inspect(kind):
        doc, inputs, observed = {}, {}, {}
        if kind == "middleware":
            for name in ordered(r.get("middleware", {})):
                state = host("component-status", r["id"], name)
                need(state in ("missing", "stopped", "unchanged", "changed"), "无法识别中间件现场")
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
            ):
                req["record"] = r["id"]
                actual = probe(host, kind, s, row, r["id"], req, bff)
                inputs[s] = (row, req, bff)
                observed[s] = actual["target"]
                if "reason" in actual:
                    proof = folder / (kind + "-" + s + "-external.json")
                    if proof.is_file() and valid_external(
                        read(proof), actual["target"], req["expected"], kind
                    ):
                        continue
                if actual["steps"]:
                    doc[s] = actual
        return doc, inputs, observed

    if bootstrap:
        for kind in ("middleware", "db", "nacos"):
            preview, _, _ = inspect(kind)
            if preview and not automatic(kind, preview):
                bootstrap = False
                break
    for kind in ("middleware", "db", "nacos"):
        doc, inputs, observed = inspect(kind)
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
            if bootstrap and automatic(kind, doc):
                old = plan
            else:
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
        if bootstrap and not applying and automatic(kind, doc):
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
                        plan=ctx.plan,
                        authorization=approval["reference"],
                    )
                    verified = probe(host, kind, s, row, r["id"], req, bff)
                    need(not verified["steps"], "写入后仍有未验证步骤 " + s)
            write(
                folder / (kind + "-" + s + "-verified.json"),
                dict(plan=ctx.plan, target=s, result="verified", timeUnix=int(time.time())),
            )
        if bootstrap and not applying:
            continue
        return dict(plan=ctx.plan, action=kind, result="verified")
    return None
