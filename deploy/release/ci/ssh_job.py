"""用固定主机身份和目标机受控审批执行可选 SSH 部署作业。"""
import json
import os
from pathlib import Path
import re
import subprocess
import sys

from handoff import Invalid, plain, read, require, segment, verified, write


def deploy(e, report):
    target = segment(e["INGOT_TARGET"])
    env = e["INGOT_ENV"]
    require(env in ("prod", "test") and e["INGOT_ENABLE_SSH"] == "true", "未启用目标环境部署")
    require(env != "prod" or e.get("CI_COMMIT_REF_PROTECTED") == "true", "PROD 需要受控来源")
    directory = Path(e.get("INGOT_TARGET_DIR", "/etc/ingot-ci/targets")) / env / target
    settings = read(plain(directory / "target.json"))
    host, user, port = settings["host"], settings["user"], settings["port"]
    require(
        re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9.-]*", host)
        and re.fullmatch(r"[a-z_][a-z0-9_-]*", user)
        and type(port) is int
        and 1 <= port <= 65535,
        "受控 SSH 目标无效",
    )
    ssh = [
        "ssh",
        "-F",
        "/dev/null",
        "-T",
        "-p",
        str(port),
        "-i",
        str(plain(directory / "identity")),
        "-o",
        "IdentitiesOnly=yes",
        "-o",
        "IdentityAgent=none",
        "-o",
        "BatchMode=yes",
        "-o",
        "StrictHostKeyChecking=yes",
        "-o",
        "GlobalKnownHostsFile=/dev/null",
        "-o",
        "UserKnownHostsFile=" + str(plain(directory / "known_hosts")),
        "-o",
        "ConnectTimeout=15",
        "-o",
        "ClearAllForwardings=yes",
        "-o",
        "ForwardAgent=no",
        user + "@" + host,
    ]
    op = e["INGOT_DEPLOY_ACTION"]
    require(op in ("install", "upgrade", "status"), "未知部署操作")
    report.update(target=target, environment=env, action=op)

    def call(command, stream=None, allowed=(0,)):
        proc = subprocess.run(
            [*ssh, "ingot " + command],
            stdin=stream or subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        require(proc.returncode in allowed, "SSH 操作未完成，请核对主机身份、目标端授权及现场状态")
        return proc.stdout.strip(), proc.returncode

    def observe():
        status = json.loads(call(f"status {target} {env}")[0].splitlines()[-1])
        require(status["status"] == "success", "目标机状态读取失败")
        actual = status["result"]
        active = actual.get("operation") or {}
        report.update(
            verified=actual.get("verified"),
            record=active.get("id"),
            plan=active.get("plan"),
            operationPhase=active.get("phase"),
        )
        report["verifiedArtifact"] = actual.get("verifiedArtifact")
        report["services"] = {
            name: {field: row[field] for field in ("status", "health")}
            for name, row in actual.get("actual", {}).items()
        }
        return active

    report["phase"] = "status"
    active = observe()
    if op == "status":
        return "observed"
    actor = e["GITLAB_USER_LOGIN"]
    require(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.@-]{0,127}", actor), "发起用户标识无效")
    ticket = segment(e["INGOT_TICKET"])
    archived = read(plain(Path("output/ci-archived.json")))
    producer = segment(archived["producer"])
    pipeline = "ci-" + e["CI_PROJECT_ID"] + "-" + e["CI_PIPELINE_ID"]
    require(re.fullmatch(re.escape(pipeline) + r"-[0-9]+", producer), "归档来自其他流水线")
    proof = read(plain(Path(e["INGOT_PROOF_DIR"]) / env / (producer + ".json")))
    require(
        proof["environment"] == env
        and archived["sha256"] == proof["sha256"]
        and archived["key"] == proof["key"],
        "归档与可信记录不匹配",
    )
    folder = Path(e["INGOT_STORE_DIR"]).joinpath(*(segment(x) for x in proof["key"].split("/")))
    archive = verified(folder, proof)
    digest = proof["sha256"]
    report.update(sha256=digest, requester=actor, ticket=ticket, scope=proof["scope"])
    require(not active or (active.get("source") == digest and active["kind"] == op), "已有其他待办，请核实原计划")
    args = f"{target} {env} {op} {digest} {actor} {ticket}"
    report["phase"] = "transfer"
    stored, _ = call("probe " + args)
    require(stored in ("missing", "stored"), "目标机未确认接收状态")
    if stored == "missing":
        with archive.open("rb") as stream:
            require(call("receive " + args, stream)[0] == "stored", "目标机未确认归档摘要")
    report["phase"] = "deployment"
    result, code = call("apply " + args, allowed=(0, 3, 4))
    report["deploymentExitCode"] = code
    last = json.loads(result.splitlines()[-1])
    require(
        last.get("status") == {0: "success", 3: "pending-external", 4: "pending-acceptance"}[code],
        "部署返回码与状态不匹配",
    )
    record = last.get("record") or last.get("result")
    plan = last.get("plan") or active.get("plan")
    report["phase"] = "verify-status"
    pending = observe()
    if code == 0:
        require(
            not pending and report["verified"] == record and report["verifiedArtifact"] == digest,
            "部署后已验记录或制品摘要与本次作业不符",
        )
    else:
        require(
            pending.get("id") == record and pending.get("plan") == plan and pending.get("source") == digest,
            "目标机待办记录与本次作业不符",
        )
    report.update(
        record=record,
        plan=plan,
        maintenance=last.get("action"),
        checks=last.get("checks"),
    )
    return {0: "verified", 3: "pending-external", 4: "pending-acceptance"}[code]


if __name__ == "__main__":
    from datetime import datetime, timezone

    os.umask(0o077)
    report = dict(phase="authorization", status="failed", job=os.environ.get("CI_JOB_ID"))
    try:
        report["status"] = deploy(os.environ, report)
    except (ValueError, OSError, KeyError, IndexError) as exc:
        print(str(exc) if isinstance(exc, Invalid) else "部署作业未完成，请核对当前阶段", file=sys.stderr)
    finally:
        report["time"] = datetime.now(timezone.utc).isoformat()
        out = Path("output/ci-deployment.json")
        out.parent.mkdir(exist_ok=True)
        write(out, report)
        print(json.dumps(report))
    sys.exit(
        {"verified": 0, "observed": 0, "pending-external": 3, "pending-acceptance": 4}.get(
            report["status"], 1
        )
    )
