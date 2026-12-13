#!/usr/bin/env python3
"""用可信 TEST 在线标准包验证 REUSE 输入、来源和整批推送前置检查。"""
import argparse
import base64
import hashlib
import io
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tarfile
import tempfile

ROOT = Path(__file__).resolve().parents[3]


def exercise(base, trusted, tmp):
    assert hashlib.sha256(base.read_bytes()).hexdigest() == trusted
    env = os.environ.copy()
    env["PATH"] = os.pathsep.join(dict.fromkeys(os.get_exec_path(env)))
    invoked = tmp / "invoked"
    docker = tmp / "forbid-docker"
    docker.write_text('#!/bin/sh\ntouch "$P3_DOCKER_MARK"\nexit 1\n')
    docker.chmod(0o700)
    env["P3_DOCKER_MARK"] = str(invoked)

    def gradle(task, *args, failure=None):
        result = subprocess.run([ROOT / "gradlew", "--offline", task, "-PingotOutputDir=" + str(tmp / "out"),
                                 "-Pingot.dockerCmd=" + str(docker), *args], env=env, cwd=ROOT,
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        assert not invoked.exists(), "意外触发 Docker"
        if (failure is None and result.returncode) or (failure and (not result.returncode or failure not in result.stdout)):
            raise AssertionError(result.stdout[-2500:])

    def reuse(path, digest):
        return ["-PingotDeliveryMode=REUSE", "-PingotBasePackage=" + str(path), "-PingotBasePackageSha256=" + digest]

    with tarfile.open(base) as archive:
        members = {e.name:archive.extractfile(e).read() for e in archive}
    prefix = base.name.removesuffix(".tar.gz") + "/"
    m = json.loads(members[prefix + "manifest.json"])
    assert m["kind"] == "standard" and m["transport"] == "online" and m["environment"] == "test"
    args = reuse(base, trusted)
    for customer in ["one","two"]:
        gradle("ingotDeliverTest", *args, "-PingotCustomer=" + customer, "-PingotDeliveryBatch=a")
        result = json.loads(next((tmp / "out").glob(f"**/deliveries/{customer}/a/result.json")).read_text())
        subprocess.run([sys.executable, Path(__file__).with_name("verify-package.py"), result["archive"], result["sha256"],
                        "--application-sha256", trusted], check=True)
    gradle("ingotDeliverProd", *args, failure="环境、来源或交付方式不符")
    gradle("ingotDeliverTest", *args, "-PingotServices=auth", failure="范围或平台映射不符")

    def altered(change):
        files = members.copy()
        change(files)
        target = tmp / "altered.tar.gz"
        with tarfile.open(target, "w:gz") as archive:
            for name, data in files.items():
                entry = tarfile.TarInfo(name)
                entry.size = len(data)
                archive.addfile(entry, io.BytesIO(data))
        return target

    tampered = altered(lambda f: f.update({prefix+"README.md": b"changed"}))
    gradle("ingotDeliverTest", *reuse(tampered, trusted), failure="整包摘要不匹配")
    gradle("ingotDeliverTest", *reuse(tampered, hashlib.sha256(tampered.read_bytes()).hexdigest()), failure="大小或摘要不符")
    extra = altered(lambda f: f.update({prefix+"surplus": b"extra"}))
    gradle("ingotDeliverTest", *reuse(extra, hashlib.sha256(extra.read_bytes()).hexdigest()), failure="实际文件集合")
    invalid = altered(lambda f: f.update({prefix+"../surplus": b"extra"}))
    gradle("ingotDeliverTest", *reuse(invalid, hashlib.sha256(invalid.read_bytes()).hexdigest()), failure="非法文件名")
    def swap_image_id(files):
        declared = json.loads(files[prefix+"manifest.json"])
        declared["services"][0]["imageId"] = "sha256:" + "1"*64
        files[prefix+"manifest.json"] = json.dumps(declared).encode()
        files[prefix+"SHA256SUMS"] = "".join(
            f"{hashlib.sha256(body).hexdigest()}  {path[len(prefix):]}\n"
            for path, body in sorted(files.items()) if path != prefix + "SHA256SUMS").encode()

    inconsistent = altered(swap_image_id)
    gradle("ingotDeliverTest", *reuse(inconsistent, hashlib.sha256(inconsistent.read_bytes()).hexdigest()), failure="仓库 manifest")
    gradle("ingotDeliverTest", *args, "-PingotIncludeEnvironment=false","-PingotEncryptionMode=PUBLIC_KEY", failure="需要启用")
    gradle("ingotDeliverTest", *args, "-PingotIncludeEnvironment=true", "-PingotPassphraseFile=one",
           "-PingotRecipientFile=two", failure="凭据与加密方式冲突")
    dist = tmp / "dist"
    dist.mkdir()
    (dist / "index.html").write_text("<html>INGOT_SECRET_CANARY_FIXTURE</html>")
    # A locally selected frontend is scanned before the first Docker operation on an ONLINE build.
    proxy = tmp / "proxy"
    proxy.mkdir()
    for n in ("nginx-domains.conf","nginx-ip.conf","application.locations.conf","application.security.conf","README.md"):
        (proxy / n).write_text("# fixture\n")
    gradle("ingotDeliverTest", *args, "-PingotServices=none", failure="REUSE 不能指定空服务范围")
    frontend = ["-PingotTenantDist=" + str(dist), "-PingotTenantVersion=1.0", "-PingotProxyDir=" + str(proxy)]
    gradle("ingotDeliverTest", *args, *frontend, failure="frontendTrust")
    policy = tmp / "policy.json"
    roots = re.findall(r"^ +- (MFkwEwYH[^ ]+?==)$",
                       (ROOT / "nacos/TEST_GROUP/in-security-crypto.yml").read_text(), re.M)
    policy.write_text(json.dumps(dict(environment="test", minimumGeneration=3, roots=roots[:1])))
    frontend.append("-PingotFrontendTrust=" + str(policy))
    gradle("ingotDeliverTest", "-PingotDeliveryMode=ONLINE", "-PingotRegistry=localhost:1", "-PingotImmutableTags=true",
           "-PingotServices=gateway", "-PingotMiddleware=redis", *frontend, failure="发现敏感材料")
    (dist / "index.html").write_text('<script src="app.js"></script>')
    script = dist / "app.js"
    generated = subprocess.check_output([sys.executable, ROOT / "deploy/release/frontend-trust.py", policy], text=True)
    marker = generated.splitlines()[0]
    foreign = base64.urlsafe_b64encode(base64.b64decode(roots[1])).decode().rstrip("=")
    for content, reason in [
        ("// missing", "缺少唯一"),
        (marker.replace(":test:", ":prod:"), "最低世代或根不匹配"),
        (marker.replace(":3:", ":2:"), "最低世代或根不匹配"),
        (marker + foreign, "未授权的 h2 根"),
        (marker + "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEH", "私钥材料"),
    ]:
        script.write_text(content)
        gradle("ingotDeliverTest", *args, *frontend, failure=reason)
    script.write_text(marker)
    settings = dist / "test.properties"
    # 长配置键应在线性时间内完成检查，同时保留对带前缀赋值的拒绝。
    settings.write_text("app." + "word_" * 80 + "setting=value")
    gradle("ingotDeliverTest", *args, *frontend, "-PingotCustomer=frontend", "-PingotDeliveryBatch=checked")
    result = json.loads(next((tmp / "out").glob("**/deliveries/frontend/checked/result.json")).read_text())
    with tarfile.open(result["archive"]) as archive:
        doc = json.load(archive.extractfile(Path(result["archive"]).name[:-7] + "/manifest.json"))
        assert doc["components"]["tenant"]["h2"] == dict(environment="test", minimumGeneration=3,
            rootSpkiSha256=[hashlib.sha256(base64.b64decode(roots[0])).hexdigest()])
    settings.write_text("app." + "word-" * 80 + "private_key=fixture")
    gradle("ingotDeliverTest", *args, *frontend, failure="发现敏感材料")
    print("PASS 两客户复用、来源、凭据、h2 前端、配置扫描及首次 Docker 操作前阻断")


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("archive", type=Path)
    p.add_argument("trusted_sha256")
    a = p.parse_args()
    with tempfile.TemporaryDirectory(prefix="ingot-reuse-") as work:
        exercise(a.archive.resolve(), a.trusted_sha256, Path(work).resolve())
