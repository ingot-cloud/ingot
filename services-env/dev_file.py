"""生成单机 DEV 专用 File 材料或启动本机双向认证代理。不连接数据库或发布 Nacos。"""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import tempfile

HOME = Path.home() / ".ingot" / "file-dev"
SERVICES = ("auth", "iam", "member", "file")
WEB = Path(__file__).resolve().parents[2] / "ingot-admin/deploy/nginx"


def run(*args, **kwargs):
    return subprocess.run(args, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, **kwargs).stdout


def prepare():
    if HOME.exists():
        raise SystemExit("材料目录已存在，拒绝覆盖。请复用原材料。")
    HOME.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=HOME.parent) as folder:
        root = Path(folder)
        edge = root / "edge"
        edge.mkdir()
        ca = root / "ca.key"
        run("openssl", "req", "-new", "-x509", "-nodes", "-newkey", "rsa:3072", "-days", "730",
            "-subj", "/CN=Ingot local file DEV", "-keyout", ca, "-out", edge / "ca.crt",
            "-addext", "basicConstraints=critical,CA:true")
        fingerprints = {}
        values = {"FC1_ENABLED": "true", "FC1_ISOLATION_ENABLED": "true", "FC1_BUSINESS_ENABLED": "true",
                  "FC1_MANAGEMENT_ENABLED": "true", "FC1_AUTH_ORIGIN": "https://127.0.0.1:5543",
                  "FC1_IAM_ORIGIN": "https://127.0.0.1:5546", "FC1_MEMBER_ORIGIN": "https://127.0.0.1:5547",
                  "FC1_FILE_ORIGIN": "http://127.0.0.1:5500", "FC1_BUCKET": "ingot-private",
                  "FC1_EDGE_SECRET": secrets.token_hex(32)}
        for name in ("FILE_ENTRY_AUTHORITY_HMAC_KEY", "FC1_IAM_INTENT_KEY", "FC1_MEMBER_INTENT_KEY",
                     "FC1_IAM_EVENT_KEY", "FC1_MEMBER_EVENT_KEY", "FC1_IAM_REQUEST_KEY", "FC1_MEMBER_REQUEST_KEY",
                     "FC1_IAM_ARTIFACT_KEY", "FC1_IAM_RESOLVE_KEY"):
            values[name] = base64.b64encode(secrets.token_bytes(32)).decode()
        for role in (*SERVICES, "client", "server", "private", "web"):
            dest = root / role if role in SERVICES or role == "web" else edge
            dest.mkdir(exist_ok=True)
            key, cert = dest / (role + ".key"), dest / (role + ".crt")
            names = {"web": "DNS:tenant.localhost,DNS:platform.localhost",
                     "server": "DNS:fc1-private", "file": "DNS:ingot-file,IP:127.0.0.1"}
            san = names.get(role, "IP:127.0.0.1")
            (root / "ext").write_text("basicConstraints=CA:FALSE\nsubjectAltName=" + san + "\n")
            run("openssl", "req", "-new", "-nodes", "-newkey", "rsa:2048", "-subj", "/CN=" + role,
                "-keyout", key, "-out", root / "tmp.csr")
            run("openssl", "x509", "-req", "-in", root / "tmp.csr", "-CA", edge / "ca.crt", "-CAkey", ca,
                "-set_serial", str(secrets.randbits(127)), "-days", "365", "-extfile", root / "ext", "-out", cert)
            fingerprints[role] = hashlib.sha256(run("openssl", "x509", "-in", cert, "-outform", "DER")).hexdigest()
            if role not in SERVICES:
                continue
            password = secrets.token_hex(24)
            env = {**os.environ, "STORE_PASSWORD": password}
            run("openssl", "pkcs12", "-export", "-inkey", key, "-in", cert, "-certfile", edge / "ca.crt",
                "-out", dest / "server.p12", "-passout", "env:STORE_PASSWORD", env=env)
            run("keytool", "-importcert", "-noprompt", "-alias", "fc-dev", "-file", edge / "ca.crt",
                "-storetype", "PKCS12", "-keystore", dest / "trust.p12", "-storepass:env", "STORE_PASSWORD", env=env)
            key.unlink()
            prefix = role.upper() + "__FC1_"
            values[prefix + "KEY_STORE"] = str(HOME / role / "server.p12")
            values[prefix + "TRUST_STORE"] = str(HOME / role / "trust.p12")
            values[prefix + "STORE_PASSWORD"] = password
        for role in SERVICES:
            values[role.upper() + "__FC1_PEER_SHA256"] = fingerprints["private" if role == "file" else "file"]
        values["FC1_IAM_PEER_SHA256"] = fingerprints["iam"]
        values["FC1_MEMBER_PEER_SHA256"] = fingerprints["member"]
        (edge / "proof.inc").write_text('proxy_set_header X-FC-Edge "' + values["FC1_EDGE_SECRET"] + '";\n')
        for path in (ca, root / "ext", root / "tmp.csr"):
            path.unlink()
        (root / "overrides.gradle").write_text("".join(f"        {k} = '{v}'\n" for k, v in values.items()))
        root.rename(HOME)
    print("已生成私有材料。将 overrides.gradle 的内容加入 services-env/env.gradle 的 overrides 分组后运行 ingotSetupDev。")


def trust():
    """仅从已核对的本地 DEV 输出提取公开根。不得向 Vite 提供运行密钥文件。"""
    dev = Path(__file__).resolve().parent / "dev"
    web = HOME / "web"
    if not web.is_dir():
        raise SystemExit("请先准备 DEV 材料。")
    material = json.loads((dev / "secrets.json").read_text())
    snapshot = "nacos/DEV_GROUP/in-security-crypto.yml"
    expected = json.loads((dev / ".manifest.json").read_text())["files"][snapshot]
    raw = (dev / snapshot).read_bytes()
    if material["env"] != "dev" or hashlib.sha256(raw).hexdigest() != expected:
        raise SystemExit("DEV 快照不匹配，请先执行 ingotCheckDev。")
    roots = material["h2_root_public"]
    signed = material["h2_wire"].splitlines()
    if (not 1 <= len(roots) <= 2 or len(set(roots)) != len(roots)
            or len(signed) != len(roots) or any(value.encode() not in raw for value in roots + signed)):
        raise SystemExit("公开根或签名清单与本机快照不匹配。")
    generation = json.loads(base64.urlsafe_b64decode(signed[0].split(".")[1] + "==="))["generation"]
    if type(generation) is not int or not 1 <= generation <= 9007199254740991:
        raise SystemExit("清单世代无效。")
    public = []
    for root in roots:
        der = base64.b64decode(root, validate=True)
        if len(der) != 91 or run("openssl", "pkey", "-pubin", "-inform", "DER", "-outform", "DER",
                                input=der) != der:
            raise SystemExit("DEV 公钥格式无效。")
        public.append(base64.urlsafe_b64encode(der).decode().rstrip("="))
    marker = ":".join(["ingot-h2-v1", "dev", str(generation), *public])
    with tempfile.NamedTemporaryFile("w", dir=web, delete=False) as out:
        out.write(marker + "\n")
    os.replace(out.name, web / "h2-public.txt")
    print("已为本机双站生成 DEV 公开信任材料，请重启开发服务器。")


def start():
    edge = HOME / "edge"
    if not (edge / "proof.inc").is_file():
        raise SystemExit("请先准备 DEV 材料。")
    for name in ("file.locations.conf", "edge.inc", "file-entry.js"):
        shutil.copyfile(WEB / name, edge / name)
    (edge / "file.h1.conf").write_text((WEB / "file.h1.conf").read_text().replace(
        "# FC1_SITE_APPS", "platform.localhost:5799 platform;\n    tenant.localhost:5798 tenant;"))
    private = (WEB / "file.private.conf.template").read_text()
    private = private.replace("@FILE_CONTROL@", "host.docker.internal:5544").replace("@FILE_DATA@", "host.docker.internal:5545")
    private = private.replace("@STORAGE_ORIGIN@", "http://dev_store").replace("@STORAGE_HOST@", "127.0.0.1:9000")
    (edge / "default.conf").write_text("""include /etc/nginx/fc1/file.h1.conf;
upstream fc1_private { server 127.0.0.1:9443; keepalive 16; }
upstream dev_store { server host.docker.internal:9000; }
server {
    listen 5590;
    server_name platform.localhost tenant.localhost;
    access_log off;
    error_log /dev/null crit;
    if ($fc_site_app = unknown) { return 421; }
    include /etc/nginx/fc1/file.locations.conf;
    location / { return 404; }
}
""" + private)
    (edge / "nginx.conf").write_text("""load_module modules/ngx_http_js_module.so;
worker_processes 2;
events { worker_connections 1024; }
http {
    access_log off;
    error_log /dev/null crit;
    include /etc/nginx/fc1/default.conf;
}
""")
    args = ["docker", "run", "--pull=never", "--entrypoint", "nginx",
            "-v", str(edge) + ":/etc/nginx/fc1:ro", "-v", str(edge / "nginx.conf") + ":/etc/nginx/nginx.conf:ro"]
    image = "nginx:stable-alpine"
    subprocess.run([*args, "--rm", image, "-t"], check=True)
    run(*args, "-d", "--restart", "unless-stopped", "--name", "ingot-dev-file-edge",
        "-p", "127.0.0.1:5590:5590", image, "-g", "daemon off;")
    print("本机文件入口已启动，监听 127.0.0.1:5590。")


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("operation", choices=["prepare", "trust", "start"])
    action = parser.parse_args().operation
    {"prepare": prepare, "trust": trust, "start": start}[action]()
