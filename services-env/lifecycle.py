"""受控准备机上的签发器。独立检查点提交后，才允许投递只含公开元数据的短期策略。"""
import base64
import copy
import hashlib
import json
import os
from pathlib import Path
import re
import sys
import tempfile
import time
from contextlib import contextmanager

from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey, Ed25519PublicKey
from cryptography.hazmat.primitives.serialization import load_der_public_key, Encoding, PublicFormat

LEASE = 60
DAY = 86400
OPS = {"rotate", "revoke", "retire", "destroy", "restore", "reset"}
REVIEW = {"restore", "reset", "destroy"}
SUITES = {"field": {"AES256GCM", "SM4GCM"}, "fieldindex": {"HMAC-SHA256"},
          "jwt": {"RS256"}, "ledger": {"AES256GCM-1"}, "hmac": {"HS256-v1", "HS256-v2"},
          "h2": {"RSA_AES256GCM", "SM2_SM4GCM"}, "external": {"issuer"}, "index": {"HMAC-SHA256"}}
TERMINAL = {"complete", "superseded"}
ID = re.compile(r"[A-Za-z0-9_-][A-Za-z0-9._-]{0,63}")


def require(condition):
    if not condition:
        raise ValueError("策略、授权、修订或回执不符合约束")


def identifier(value):
    require(isinstance(value, str) and ID.fullmatch(value))
    return value


def encode(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()


def b64(data):
    return base64.b64encode(data).decode()


def unb64(value):
    return base64.b64decode(value, validate=True)


def digest(value):
    return hashlib.sha256(encode(value)).hexdigest()


def public(key):
    return b64(key.public_key().public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo))


def signed(key, body):
    raw = encode(body)
    return {"payload": b64(raw), "signature": b64(key.sign(raw))}


def verify(anchor, envelope):
    key = load_der_public_key(unb64(anchor))
    require(isinstance(key, Ed25519PublicKey))
    data = unb64(envelope["payload"])
    key.verify(unb64(envelope["signature"]), data)
    return json.loads(data)


def atomic(path, data):
    fd, name = tempfile.mkstemp(dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as stream:
            stream.write(encode(data))
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(name, path)
        if os.name == "posix":
            directory = os.open(path.parent, os.O_RDONLY)
            try:
                os.fsync(directory)
            finally:
                os.close(directory)
    finally:
        Path(name).unlink(missing_ok=True)


def private(path):
    if os.name == "posix":
        require(not path.is_symlink() and path.stat().st_uid == os.geteuid() and not path.stat().st_mode & 0o077)
    return path.read_bytes()


@contextmanager
def lock(path):
    with path.open("a+b") as stream:
        if os.name == "nt":
            import msvcrt
            msvcrt.locking(stream.fileno(), msvcrt.LK_LOCK, 1)
        else:
            import fcntl
            fcntl.flock(stream, fcntl.LOCK_EX)
        yield


def kind(purpose):
    return identifier(purpose).split("-", 1)[0] if purpose.startswith(("external-", "hmac-", "field-", "fieldindex-")) else identifier(purpose)


def validate_rule(name, item, suites):
    group = kind(name)
    require(item["suite"] in suites[group])
    identifier(item["active"])
    if group in {"field", "fieldindex"}:
        require(re.fullmatch(r"[A-Za-z0-9_-]{1,64}", item["active"]))
    if group == "hmac":
        require((item["active"] == "v1") == (item["suite"] == "HS256-v1"))
    nodes = item["nodes"]
    require(nodes and len(set(nodes)) == len(nodes))
    for node in nodes:
        identifier(node)


def initial(site, suites):
    rules = {}
    for name, item in site["rules"].items():
        validate_rule(name, item, suites)
        require(set(item["nodes"]) <= set(site["keys"]))
        rules[name] = {"generation": item.get("generation", 0), "active": item["active"], "suite": item["suite"], "history": {},
                       "used": {item["active"]: item["suite"]}, "blocked": [], "retired": [], "destroyed": []}
    require(rules)
    return {"scope": site["scope"], "site": digest(site), "revision": 0, "rules": rules,
            "operations": {}, "audit": [], "issued": 0}


def authorization(site, request, role):
    actor = identifier(request["actor"])
    require(actor in site[role])
    body = verify(site["keys"][actor], request["signed"])
    require(body["scope"] == site["scope"] and body["actor"] == actor)
    return body


def plan(site, state, request, now, suites):
    body = authorization(site, request, "operators")
    op, name, action = identifier(body["id"]), identifier(body["purpose"]), body["action"]
    require(action in OPS and set(body) <= {"id", "scope", "purpose", "actor", "action", "revision",
            "old", "new", "suite", "until", "limit", "expires", "evidence", "generation", "targetInstance"})
    if action in {"restore", "reset"}:
        require(identifier(body["targetInstance"]) != site["instance"])
    else:
        require("targetInstance" not in body)
    identifier(body["evidence"])
    if op in state["operations"]:
        require(state["operations"][op]["plan"] == body)
        return op
    require(type(body["revision"]) is int and body["revision"] == state["revision"] and now < body["expires"])
    if action in REVIEW:
        review = request["review"]
        require(review["actor"] != body["actor"] and review["actor"] in site["reviewers"])
        require(verify(site["keys"][review["actor"]], review["signed"]) == body)
    old = identifier(body["old"])
    rule = state["rules"][name]
    group = kind(name)
    require(body["suite"] in suites[group])
    if action == "rotate":
        require(not ({"until", "limit", "generation"} & set(body)) - {
            "hmac": {"until"}, "ledger": {"limit"}, "h2": {"until", "generation"}}.get(group, set()))
        new = identifier(body["new"])
        require(group not in {"index", "fieldindex"} and (old == rule["active"] or group == "jwt")
                and old != new and new not in rule["used"] and new not in rule["blocked"])
        if group in {"hmac", "field"}:
            require(re.fullmatch(r"[A-Za-z0-9_-]{1,64}", new))
        if group == "hmac":
            require(body["suite"] == "HS256-v2" and new != "v1" and now < body["until"] <= body["expires"])
        if group == "ledger":
            require(type(body["limit"]) is int and 0 < body["limit"] <= site["batchMax"])
        if group == "h2":
            require(type(body["generation"]) is int and body["generation"] > rule.get("generation", site["rules"][name]["generation"]))
            require(now < body["until"] <= now + 30 * DAY + 300)
    elif action == "revoke":
        require(old in rule["used"] or group == "jwt")
        require(old not in rule["blocked"])
    elif action in {"retire", "destroy"}:
        require(old != rule["active"] and old in rule["used"] and old not in rule["destroyed"])
        require((old in rule["retired"]) == (action == "destroy"))
        require(now >= rule["history"].get(old, 0) or old in rule["blocked"])
    else:
        require(old == rule["active"])
    if action != "rotate":
        require(not {"new", "until", "limit", "generation"} & set(body))
        require(rule["used"].get(old, rule["suite"]) == body["suite"])
    for record in state["operations"].values():
        if record["phase"] in {"planned", "prepare"} or (record["phase"] == "confirm" and record["plan"]["purpose"] == name):
            require(action == "revoke" or (record["phase"] in {"planned", "prepare"} and now >= record["plan"]["expires"]))
            record["phase"] = "superseded"
    state["operations"][op] = {"plan": body, "phase": "planned", "receipts": {},
                               "reviewer": request.get("review", {}).get("actor") if action in REVIEW else None}
    return op


def required(site, record):
    body, phase = record["plan"], record["phase"]
    if phase not in {"prepare", "confirm"}:
        return []
    return sorted(set(site["rules"][body["purpose"]]["nodes"]) - set(record["receipts"].get(phase, {})))


def required_checks(body, phase):
    """向导和验收端共用检查项，避免提示少于实际要求。"""
    action = body["action"]
    needed = {"preinstalled", "readable"} if phase == "prepare" else {"business"}
    if action == "revoke":
        needed.add("rejected")
    if action in {"retire", "destroy"}:
        needed.update({"online-zero", "backup-zero", "pending-zero", "audit-clear", "corrupt-zero"})
    if action in {"restore", "reset"}:
        needed.update({"checkpoint", "impact", "incarnation"})
    if kind(body["purpose"]) == "external" and phase == "confirm":
        needed.update({"issuer", "old-disabled", "sessions-closed"})
    return needed


def receipt(site, state, record, request, now):
    phase, body = record["phase"], record["plan"]
    node = identifier(request["actor"])
    witness = request.get("witness")
    if witness is not None:
        require(witness in site["reviewers"] and witness != node)
    proof = verify(site["keys"][witness or node], request["signed"])
    require(phase in {"prepare", "confirm"} and node in site["rules"][body["purpose"]]["nodes"])
    require(proof["actor"] == node and proof["plan"] == digest(body) and proof["phase"] == phase
            and proof["revision"] == state["revision"] and record["since"] <= proof["time"] <= now
            and now - proof["time"] < LEASE)
    checks = set(proof["checks"])
    action = body["action"]
    if checks == {"isolated"}:
        require(phase == "confirm" and action == "revoke" and request.get("witness") in site["reviewers"])
        require(witness != body["actor"])
    else:
        require(witness is None)
        require(required_checks(body, phase) <= checks)
    log = record["receipts"].setdefault(phase, {})
    item = {"ref": identifier(proof["ref"]), "time": proof["time"], "isolated": checks == {"isolated"},
            "proof": digest(request)}
    require(node not in log or log[node] == item)
    log[node] = item


def activate(site, state, record, now):
    body = record["plan"]
    action, old, name = body["action"], body["old"], body["purpose"]
    rule = state["rules"][name]
    require(body["revision"] == state["revision"] and now < body["expires"])
    if action == "rotate":
        if kind(name) == "hmac":
            require(now < body["until"])
        rule["used"].setdefault(old, rule["suite"])
        rule["history"][old] = body.get("until", 0)
        rule["previous"] = old
        rule["active"], rule["suite"] = body["new"], body["suite"]
        rule["used"][body["new"]] = body["suite"]
        if name == "h2":
            rule["generation"] = body["generation"]
        if name == "ledger":
            rule["limit"] = body["limit"]
    elif action == "revoke":
        rule["blocked"].append(old)
    elif action in {"retire", "destroy"}:
        rule["retired" if action == "retire" else "destroyed"].append(old)
        rule["history"].pop(old, None)
    state["revision"] += 1
    record.update(phase="confirm", since=now, revision=state["revision"])


def transition(site, state, command, request, now, suites=SUITES):
    if command == "plan":
        return plan(site, state, request, now, suites)
    op = identifier(request["id"])
    record = state["operations"][op]
    body = record["plan"]
    action = body["action"]
    expected = {"destroy": "retire", "reset": "restore"}.get(action, action)
    require(command in {expected, "resume"} and record["phase"] != "superseded")
    if record["phase"] == "complete":
        require(not request.get("receipts"))
        return op
    if record["phase"] == "planned":
        require(command == expected and now < body["expires"])
        if action == "revoke":
            activate(site, state, record, now)
        else:
            record.update(phase="prepare", since=now)
    for item in request.get("receipts", []):
        receipt(site, state, record, item, now)
    if not required(site, record):
        if record["phase"] == "prepare":
            activate(site, state, record, now)
        else:
            record.update(phase="complete", completed=now)
    return op


def authority(home, checkpoint, env):
    require(home.resolve() != checkpoint.resolve() and home.is_dir() and checkpoint.is_dir())
    site = json.loads(private(home / "site.json"))
    require(site["scope"] == env + ":" + identifier(site["instance"]))
    key = Ed25519PrivateKey.from_private_bytes(private(home / "policy.key"))
    require(public(key) == site["anchor"] and public(key) not in site["keys"].values())
    require(len(set(site["keys"].values())) == len(site["keys"]))
    return site, key


def snapshot(home, checkpoint, site, now):
    """按原子提交的独立检查点读取只读状态，不刷新租约。"""
    seal = verify(site["anchor"], json.loads((checkpoint / "latest.json").read_bytes()))
    require(seal["scope"] == site["scope"])
    state = json.loads(private(home / ("state-" + seal["state"] + ".json")))
    require(digest(state) == seal["state"] and state["site"] == digest(site)
            and now >= seal["issued"] and state["revision"] == seal["revision"])
    return seal, state


def execute(home, checkpoint, env, command, request, now=None):
    """检查点目录独立于准备机备份。内容寻址的签名状态先落盘，检查点即唯一提交点。"""
    site, key = authority(home, checkpoint, env)
    pointer = checkpoint / "latest.json"
    with lock(checkpoint / "writer.lock"):
        now = int(time.time()) if now is None else now
        if command == "bootstrap":
            require(not pointer.exists() and not any(home.glob("state-*.json")))
            state = initial(site, SUITES)
        else:
            seal, state = snapshot(home, checkpoint, site, now)
        before = digest(state)
        if command not in {"bootstrap", "status", "publish"}:
            op = transition(site, state, command, request, now)
            if before != digest(state):
                state["audit"].append({"time": now, "operation": op, "command": command,
                                       "phase": state["operations"][op]["phase"], "previous": before,
                                       "request": digest(request)})
        if command != "status":
            if command != "publish":
                state["issued"] = now
            version = digest(state)
            maintenance = [{"id": item["plan"]["id"], "action": item["plan"]["action"],
                            "target": item["plan"]["targetInstance"]} for item in state["operations"].values()
                           if item["plan"]["action"] in {"restore", "reset"} and item["phase"] == "confirm"
                           and item["plan"]["expires"] > now]
            policy = {"scope": site["scope"], "revision": state["revision"], "issued": now,
                      "expires": now + LEASE, "rules": state["rules"], "state": version, "maintenance": maintenance}
            # 平台只能登记意图。独立签名及站点准备完成后才交付与该意图绑定的授权。
            policy["jwtApprovals"] = [
                {"requestId": body["evidence"], "action": body["action"], "kid": body["old"],
                 "targetKid": body.get("new"), "expires": body["expires"], "instance": site["instance"]}
                for item in state["operations"].values() for body in [item["plan"]]
                if body["purpose"] == "jwt" and body["action"] in {"rotate", "revoke"}
                and item["phase"] == "confirm" and body["expires"] > now
                and re.fullmatch(r"[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}", body["evidence"])]
            envelope = signed(key, policy)
            if command != "publish":
                atomic(home / ("state-" + version + ".json"), state)
            atomic(pointer, signed(key, {"scope": site["scope"], "revision": state["revision"],
                                         "state": version, "issued": now, "policy": digest(policy)}))
            atomic(home / "policy.json", envelope)
        return {"scope": site["scope"], "revision": state["revision"], "issued": seal["issued"] if command == "status" else now,
                "operations": {name: {"phase": record["phase"], "missing": required(site, record),
                                "revision": record.get("revision"), "plan": digest(record["plan"])}
                               for name, record in state["operations"].items()},
                "externalJwks": site.get("externalJwks", "unknown")}


def main():
    command, env = sys.argv[1:]
    require(command in {"bootstrap", "publish", "status", "plan", "resume", "rotate", "retire", "restore", "revoke"}
            and env in {"dev", "test", "prod"})
    home = Path(os.environ["INGOT_SECRETS_HOME"])
    checkpoint = Path(os.environ["INGOT_SECRETS_CHECKPOINT"])
    request = {} if command in {"bootstrap", "status", "publish"} else json.loads(
        private(Path(os.environ["INGOT_SECRETS_REQUEST"])))
    print(json.dumps(execute(home, checkpoint, env, command, request), sort_keys=True))


if __name__ == "__main__":
    try:
        main()
    except Exception:
        sys.exit("签发未完成，请核对受控目录、检查点、操作授权及节点回执。")
