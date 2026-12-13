"""站内策略投递和离线 h2 签发。运行节点只挂载公开目录，不挂载签发目录。"""
import base64
import json
from pathlib import Path
import re
import sys
import time

from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.serialization import load_der_private_key

from lifecycle import (DAY, LEASE, atomic, digest, encode, identifier, lock, private, public,
                       require, unb64, verify)

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deploy/services"))
from preflight import KEY_FORMATS, _sign_jws, manifest_issues


def trusted(site, envelope, seal, now):
    policy = verify(site["anchor"], envelope)
    pin = verify(site["anchor"], seal)
    require(policy["scope"] == pin["scope"] == site["scope"] and pin["state"] == policy["state"]
            and digest(policy) == pin["policy"] and policy["revision"] == pin["revision"]
            and policy["issued"] <= now < policy["expires"] == policy["issued"] + LEASE)
    return policy


def deliver(site, envelope, seal, node, folder, now):
    """续签及紧急通知独立于镜像上线，活动版本被拦截时仍向现有节点投递。"""
    policy = trusted(site, envelope, seal, now)
    require(identifier(node) in site["deploy"] and folder.is_absolute() and folder.is_dir() and not folder.is_symlink())
    with lock(folder / "delivery.lock"):
        previous = folder / "latest.json"
        if previous.exists():
            old = verify(site["anchor"], json.loads(previous.read_bytes()))
            require(old["scope"] == site["scope"] and old["revision"] <= policy["revision"]
                    and old["issued"] <= policy["issued"])
        atomic(previous, seal)
        atomic(folder / "policy.json", envelope)


def project(site, envelope, seal, node, current, folder, now, *, publish=True):
    """只输出受管服务的 Compose / Swarm 覆盖项，站点清单固定镜像摘要与可读套件。"""
    policy = trusted(site, envelope, seal, now)
    service = site["deploy"][identifier(node)]
    require(re.fullmatch(r"[\w./:-]+@sha256:[a-f0-9]{64}", current) and current in service["images"])
    abilities = service["images"][current]
    require("policy-v1" in abilities)
    for purpose, rule in policy["rules"].items():
        if node not in site["rules"][purpose]["nodes"]:
            continue
        require(rule["active"] not in rule["blocked"] or purpose == "jwt")
        for version in [rule["active"], *rule["history"]]:
            if version not in rule["blocked"] and version not in rule["retired"]:
                require(purpose + "/" + rule["used"][version] in abilities)
    require(folder.is_absolute() and folder.is_dir() and not folder.is_symlink())
    target = "/run/ingot-policy"
    directory = str(folder)
    environment = {"INGOT_TRUST_SCOPE": site["scope"], "INGOT_TRUST_ANCHOR": site["anchor"],
                   "INGOT_TRUST_FILE": target + "/policy.json", "INGOT_TRUST_CHECKPOINT": target + "/latest.json"}
    if publish:
        deliver(site, envelope, seal, node, folder, now)
    return {"services": {identifier(service["name"]): {"image": current, "environment": environment,
            "volumes": [{"type": "bind", "source": directory, "target": target, "read_only": True}]}}}


def sign_manifest(policy, pairs, roots, previous, now, clients, compromised=False):
    """独立签发端持有 P-256 私钥和不随部署还原的前次记录。仅返回公开清单与下一次检查点。"""
    rule = policy["rules"]["h2"]
    active = rule["active"]
    require(active not in rule["blocked"] and policy["issued"] <= now < policy["expires"])
    keys = [load_der_private_key(unb64(raw), password=None) for raw in roots]
    require(all(isinstance(key, ec.EllipticCurvePrivateKey) and isinstance(key.curve, ec.SECP256R1) for key in keys))
    pubs = [public(key) for key in keys]
    require(1 <= len(set(pubs)) == len(keys) <= 2)
    old = previous["roots"]
    generation = max(previous["generation"] + 1, rule.get("generation", 1))
    require(generation < 2**53 and previous["scope"] == policy["scope"] and now >= previous["issued"])
    dual = previous.get("dual")
    if compromised:
        require(len(keys) == 1 and not set(pubs) & set(old) and previous["active"] in rule["blocked"]
                and active != previous["active"] and clients["minimum"] >= generation)
        dual = None
    elif pubs != old:
        if len(old) == 1:
            require(clients["dualReady"] and len(pubs) == 2 and pubs[0] == old[0])
            dual = now
        else:
            require(pubs == old[1:] and dual is not None and now >= dual + 30 * DAY and clients["oldExited"])
            dual = None
    if previous["active"] != active and previous["active"] not in rule["blocked"]:
        require(rule["history"].get(previous["active"]) == previous["expires"] + 300)
    allowed = {active} | {kid for kid, end in rule["history"].items() if end > now and kid not in rule["blocked"]}
    require(set(pairs) == allowed)
    items = []
    bindings = previous.get("bindings", {}).copy()
    for kid, pair in sorted(pairs.items()):
        suite = rule["used"][identifier(kid)]
        require(suite == pair["suite"] and suite in KEY_FORMATS)
        pub = pair["public-key"]
        require(bindings.setdefault(kid, digest([suite, pub])) == digest([suite, pub]))
        items.append({"kid": kid, "suite": suite, "keyFormat": KEY_FORMATS[suite],
                      "publicKey": base64.urlsafe_b64encode(unb64(pub)).decode().rstrip("="),
                      "status": "active" if kid == active else "accept"})
    expires = now + 30 * DAY
    payload = encode({"version": 1, "purpose": "transport-crypto", "audience": "shared",
                      "generation": generation, "issuedAt": now, "notBefore": now, "expiresAt": expires,
                      "activeKid": active, "keys": items})
    wire = "\n".join(_sign_jws(key, payload) for key in keys)
    hybrid = {"active-kid": active, "key-set": wire, "key-pairs": pairs, "trusted-roots": pubs}
    require(not manifest_issues("h2", hybrid))
    return wire, {"scope": policy["scope"], "generation": generation, "active": active, "issued": now,
                  "expires": expires, "renew": now + 14 * DAY, "roots": pubs, "dual": dual, "bindings": bindings}


def renew_manifest(config, env, scheduled):
    """独立签发机单轮续签。仅允许同一根、活动版本及已有公钥绑定。"""
    require(config["operation"] == "manifest" and not config.get("compromised"))
    require(not scheduled or config.get("autoRenew") is True)
    site = json.loads(private(Path(config["site"])))
    require(site["scope"] == env + ":" + identifier(site["instance"]))
    target = Path(config["record"])
    with lock(target.with_suffix(".lock")):
        previous = json.loads(private(target))
        now = int(time.time())
        policy = trusted(site, json.loads(Path(config["policy"]).read_bytes()),
                         json.loads(Path(config["checkpoint"]).read_bytes()), now)
        rule = policy["rules"]["h2"]
        require(previous["scope"] == policy["scope"] and previous["active"] == rule["active"]
                and rule["active"] not in rule["blocked"])
        if scheduled and now < previous["issued"] + 14 * DAY and previous["expires"] > now + 7 * DAY:
            return None
        roots = json.loads(private(Path(config["roots"])))
        pairs = config["pairs"]
        require(all(kid in previous["bindings"] for kid in pairs))
        wire, state = sign_manifest(policy, pairs, roots, previous, now, config["clients"])
        require(state["roots"] == previous["roots"])
        atomic(target, dict(state, manifest=wire))
        return state


def main():
    config = json.loads(private(Path(sys.argv[1])))
    site = json.loads(private(Path(config["site"])))
    envelope = json.loads(Path(config["policy"]).read_bytes())
    seal = json.loads(Path(config["checkpoint"]).read_bytes())
    now = int(time.time())
    if config["operation"] == "deliver":
        deliver(site, envelope, seal, config["node"], Path(config["folder"]), now)
    elif config["operation"] == "project":
        overlay = project(site, envelope, seal, config["node"], config["image"], Path(config["folder"]), now)
        atomic(Path(config["output"]), overlay)
    else:
        require(config["operation"] == "manifest")
        target = Path(config["record"])
        with lock(target.with_suffix(".lock")):
            previous = json.loads(private(target))
            roots = json.loads(private(Path(config["roots"])))
            wire, state = sign_manifest(trusted(site, envelope, seal, now), config["pairs"], roots,
                                        previous, now, config["clients"], config.get("compromised", False))
            atomic(target, dict(state, manifest=wire))
        print(wire)


if __name__ == "__main__":
    try:
        main()
    except Exception:
        sys.exit("投递或清单签发未完成，请核对镜像能力、独立检查点、密钥绑定和客户端窗口。")
