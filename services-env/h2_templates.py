"""仓库初装模板的公开检查与离线同根续签。无初装、换根、站点或推送入口。"""
import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import sys
import tempfile
import time

from cryptography.hazmat.primitives.serialization import load_der_private_key

from lifecycle import DAY, atomic, digest, encode, lock, private, public, require, unb64

NACOS = Path(__file__).resolve().parents[1] / "nacos"
HOME = Path.home() / ".ingot"
ENVS = ("dev", "test", "prod")
sys.path.insert(0, str(NACOS.parent / "deploy/services"))
from preflight import _b64url_decode, _sign_jws, load_yaml, manifest_issues


def read_template(env):
    require(env in ENVS)
    group = NACOS / (env.upper() + "_GROUP")
    path = group / "in-security-crypto.yml"
    auth = group / "in-service-auth.yml"
    require(path.resolve() == path and auth.resolve() == auth and path.stat().st_nlink == 1)
    ledger = load_yaml(auth.read_bytes(), auth.name)["ingot"]["security"]["ledger"]
    require(ledger["incarnation"] == "REPLACE_WITH_INITIALIZED_LEDGER_INCARNATION")
    text = path.read_text(encoding="utf-8")
    hybrid = load_yaml(text, path.name)["ingot"]["security"]["crypto"]["hybrid"]
    kid = "k-h2-" + env
    require(hybrid["active-kid"] == kid and list(hybrid["key-pairs"]) == [kid])
    pair = hybrid["key-pairs"][kid]
    require(pair["private-key"] == "${CRYPTO_HYBRID_PRIVATE_KEY_H2}" and pair["suite"] == "RSA_AES256GCM")
    require(len(hybrid["trusted-roots"]) == len(set(hybrid["trusted-roots"])) == 2
            and len(hybrid["key-set"].split("\n")) == 2)
    return path, text, hybrid


def payload(hybrid):
    return json.loads(_b64url_decode(hybrid["key-set"].split(".")[1]))


def checkpoint(env, hybrid):
    doc = payload(hybrid)
    kid = hybrid["active-kid"]
    pair = hybrid["key-pairs"][kid]
    return {"scope": "template:" + env, "generation": doc["generation"], "active": kid,
            "issued": doc["issuedAt"], "expires": doc["expiresAt"], "renew": doc["issuedAt"] + 14 * DAY,
            "roots": hybrid["trusted-roots"], "manifest": hybrid["key-set"],
            "bindings": {kid: digest([pair["suite"], pair["public-key"]])}}


def sign(hybrid, keys, now):
    require([public(key) for key in keys] == hybrid["trusted-roots"])
    doc = payload(hybrid)
    require(doc["issuedAt"] <= now and 1 <= doc["generation"] < 2**53 - 1)
    issues = manifest_issues("h2", hybrid)
    if issues:
        # 只有已登记的过期来源可补签。仍由 preflight 校验两条签名和全部绑定。
        require(issues == ["h2: key-set time window is not acceptable"]
                and 0 <= doc["issuedAt"] <= doc["notBefore"] < doc["expiresAt"] <= now
                and doc["expiresAt"] - doc["notBefore"] <= 30 * DAY)
    doc.update(generation=doc["generation"] + 1, issuedAt=now, notBefore=now, expiresAt=now + 30 * DAY)
    body = encode(doc)
    wire = "\n".join(_sign_jws(key, body) for key in keys)
    updated = {**hybrid, "key-set": wire}
    require(not manifest_issues("h2", updated))
    return updated


def publish(path, text, old, new):
    # 只改公开清单。拒绝格式漂移、并发编辑及未通过严格验签的输出。
    original = json.dumps(old["key-set"])
    require(text.count(original) == 1)
    result = text.replace(original, json.dumps(new["key-set"]))
    expected = load_yaml(text, path.name)
    expected["ingot"]["security"]["crypto"]["hybrid"]["key-set"] = new["key-set"]
    require(expected["ingot"]["security"]["crypto"]["hybrid"] == new
            and load_yaml(result, path.name) == expected and not manifest_issues("h2", new))
    fd, name = tempfile.mkstemp(dir=path.parent)
    temp = Path(name)
    try:
        with os.fdopen(fd, "wb") as stream:
            stream.write(result.encode())
            stream.flush()
            os.fsync(stream.fileno())
        require(path.resolve() == path and path.read_text(encoding="utf-8") == text)
        temp.chmod(path.stat().st_mode & 0o777)
        os.replace(temp, path)
    finally:
        temp.unlink(missing_ok=True)


def due(state, now):
    return now >= state["renew"] or now + 7 * DAY >= state["expires"]


def protected(path):
    require(path.resolve() == path and path.stat().st_uid == os.geteuid() and not path.stat().st_mode & 0o077)
    require(path.is_dir() or (path.is_file() and path.stat().st_nlink == 1))


def renew(env):
    require(env in ENVS)
    store = HOME / "h2-template-checkpoints" / env
    roots = HOME / "h2-template-issuer" / env / "roots.json"
    record = store / "record.json"
    for path in (HOME, store.parent, store, roots.parent.parent, roots.parent, store / "issuer.lock"):
        protected(path)
    with lock(store / "issuer.lock"):
        protected(record)
        protected(roots)
        path, text, old = read_template(env)
        saved = json.loads(private(record))
        current = checkpoint(env, old)
        keys = [load_der_private_key(unb64(raw), password=None) for raw in json.loads(private(roots))]
        require([public(key) for key in keys] == old["trusted-roots"] == saved["roots"])
        now = int(time.time())
        if saved["manifest"] != current["manifest"]:
            # 检查点先于公开文件落盘。只允许从直接前驱补交已签清单，禁止重签或降代。
            require(saved["previous"] == digest(current) and saved["generation"] == current["generation"] + 1)
            new = {**old, "key-set": saved["manifest"]}
            require(checkpoint(env, new) == {k: saved[k] for k in current})
        else:
            require(current == {k: saved[k] for k in current} and now >= current["issued"])
            if not due(current, now):
                require(not manifest_issues("h2", old))
                return current
            new = sign(old, keys, now)
            atomic(record, dict(checkpoint(env, new), previous=digest(current)))
        publish(path, text, old, new)
        return checkpoint(env, new)


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("status", "renew"))
    parser.add_argument("--env", choices=ENVS)
    args = parser.parse_args()
    if args.action == "renew" and not args.env:
        parser.error("续签须逐组指定 --env")
    for env in [args.env] if args.env else ENVS:
        if args.action == "renew":
            renew(env)
        _, _, hybrid = read_template(env)
        require(not manifest_issues("h2", hybrid))
        state = checkpoint(env, hybrid)
        print(env, "generation", state["generation"], "due", due(state, int(time.time())),
              *[key + "=" + datetime.fromtimestamp(state[key], timezone.utc).isoformat()
                for key in ("renew", "expires")])


if __name__ == "__main__":
    try:
        main()
    except Exception:
        sys.exit("模板检查或续签失败，请核对初装标记、权限、签名、时钟和独立签发记录。")
