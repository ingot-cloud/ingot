#!/usr/bin/env python3
"""在隔离检出中构建真实双平台工具镜像和小型服务，验证 PROD 离线与 REUSE。"""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import tempfile
import uuid

TESTS = Path(__file__).resolve().parent
ROOT = TESTS.parents[2]


def exercise(work):
    repo, output = work / "repo", work / "output"
    repo.mkdir()

    def put(name, value):
        path = repo / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(value)

    def copy(name):
        path = repo / name
        path.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(ROOT / name, path)

    env = {k: os.environ[k] for k in ("PATH","HOME","TMPDIR","LANG","JAVA_HOME","GRADLE_USER_HOME",
           "DOCKER_HOST","DOCKER_CONTEXT","DOCKER_CONFIG") if k in os.environ}
    env["PATH"] = os.pathsep.join(dict.fromkeys(os.get_exec_path(env)))
    plugins = [ROOT / "ingot-plugin" / ("ingot-" + p + "-plugin") for p in ("assemble","release")]
    put("settings.gradle", "pluginManagement { " + "; ".join(f"includeBuild({str(p)!r})" for p in plugins)
        + " ; repositories { mavenCentral(); gradlePluginPortal() } }; rootProject.name='release-fixture'; include 'gateway', 'iam'\n")
    put("build.gradle", "plugins { id 'com.ingot.plugin.assemble' apply false; id 'com.ingot.plugin.release' }\n"
        + f"apply from: {str(ROOT/'config/module-version.gradle')!r}\n")
    put("gradle.properties", "MODULE_VERSION=2.0.1\norg.gradle.jvmargs=-Xmx512m -XX:ActiveProcessorCount=4\n")
    put(".gitignore", "**/build/\n.gradle/\n")
    put("gateway/gradle.properties", "MODULE_VERSION=2.1.0\n")
    for s in ("gateway","iam"):
        put(s + "/build.gradle", "plugins { id 'java'; id 'com.ingot.plugin.assemble' }\n"
            + f"apply from: {str(ROOT/'config/docker-assemble.gradle')!r}\ningotAssemble {{ serviceName='{s}' }}\n")
        put(s + "/src/main/docker/prod/Dockerfile", 'FROM scratch\nCOPY *.jar /app/app.jar\nENV JAVA_OPTS="-Dspring.profiles.active=prod"\n')
        module = ROOT / "ingot-service" / ("ingot-" + s)
        if s == "iam":
            module /= "ingot-iam-provider"
        put(s + "/src/main/resources/application-prod.yml", (module / "src/main/resources/application-prod.yml").read_text())
    for path in (ROOT / "deploy/release").rglob("*"):
        if path.is_file() and "__pycache__" not in path.parts:
            copy(path.relative_to(ROOT))
    for name in ("README.md","SAME-ORIGIN-LOGIN.md","services-env/README.md","preflight.py","runtime_env.py",
                 "standalone-deploy.sh","swarm-deploy.sh","ingot-net.sh","ingot-overlay.sh","run-gateway.sh","run-iam.sh",
                 "docker-compose.yml","docker-compose.standalone.yml"):
        copy("deploy/services/" + name)
    for pattern in ("databases/auth/README.md","deploy/services/env-templates/*.template","nacos/PROD_GROUP/*.yml","databases/iam/migrations/039*.sql"):
        for path in ROOT.glob(pattern):
            copy(path.relative_to(ROOT))
    for cmd in (["git","init","-q"], ["git","add","."], ["git","-c","user.name=fixture","-c","user.email=fixture@localhost",
                "-c","commit.gpgSign=false","commit","-qm","fixture"]):
        subprocess.run(cmd, cwd=repo, env=env, check=True)
    batch = "p3mix-" + uuid.uuid4().hex[:10]
    common = ["-PingotRegistry=localhost:1", "-PingotOutputDir=" + str(output)]

    def run(*args, failure=None):
        p = subprocess.run([ROOT / "gradlew","--offline","--max-workers=2","-p",repo,*common,*args],
                           cwd=repo, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        if (failure is None and p.returncode) or (failure and (not p.returncode or failure not in p.stdout)):
            raise AssertionError(p.stdout[-3000:])
        return p.stdout

    try:
        run("ingotPackageProd", "-PingotBuildId=" + batch, "-PingotPlatform.gateway=linux/arm64", "-PingotPlatform.iam=linux/amd64")
        result = json.loads(next(output.glob("prod/**/standard/result.json")).read_text())
        base = Path(result["archive"])
        mapping = "gateway=linux/arm64\niam=linux/amd64"
        assert "mixed-" + hashlib.sha256(mapping.encode()).hexdigest()[:16] in base.name
        subprocess.run([sys.executable, TESTS / "verify-package.py", base, result["sha256"]], check=True)
        with tarfile.open(base) as package:
            manifest = json.load(package.extractfile(base.name.removesuffix(".tar.gz") + "/manifest.json"))
        # 同一混合包在两种候选工具下都必须先拒绝不兼容的整套计划。
        for tool in manifest["tools"]:
            script = """
import json,sys
from types import SimpleNamespace
sys.path.insert(0,"/opt/ingot")
import instance
manifest=json.load(sys.stdin)
instance.ctx=SimpleNamespace(env="prod",platform=sys.argv[1],tool=sys.argv[2])
try: instance.validate_manifest(manifest)
except instance.Invalid as exc:
    assert "不能原生运行" in str(exc)
else: sys.exit("mixed host plan unexpectedly accepted")
"""
            subprocess.run(["docker","run","--rm","--pull=never","--read-only","--network","none","-i",
                            "--platform",tool["platform"],"--entrypoint","python3",tool["imageId"],
                            "-B","-c",script,tool["platform"],tool["imageId"]],
                           input=json.dumps(manifest),text=True,check=True)
        args = ["-PingotDeliveryMode=REUSE","-PingotBasePackage=" + str(base),"-PingotBasePackageSha256=" + result["sha256"]]
        graph = run("ingotDeliverProd", *args, "--dry-run")
        assert all(t not in graph for t in ("dockerBuildProd","dockerPushProd","dockerSaveProd","ingotPublishProd","ingotPackageProd"))
        run("ingotDeliverProd", *args, "-PingotCustomer=demo", "-PingotDeliveryBatch=mixed")
        delivered = json.loads(next(output.glob("prod/**/deliveries/demo/mixed/result.json")).read_text())
        subprocess.run([sys.executable, TESTS / "verify-package.py", delivered["archive"], delivered["sha256"],
                        "--application-sha256", result["sha256"]], check=True)
        run("ingotDeliverProd", *args, "-PingotPlatform.gateway=linux/amd64", failure="平台冲突")
        run(":gateway:ingotDeliverGatewayProd", *args, failure="范围或平台映射不符")
        run("ingotDeliverProd", *args[:-1], failure="成对提供")
        run("ingotDeliverProd", *args[:-1], "-PingotBasePackageSha256=" + "0"*64, failure="摘要不匹配")
        run("ingotDeliverProd", *args[1:], failure="仅 REUSE")
        run("ingotDeliverProd", "-PingotDeliveryMode=", failure="须为")
        run("ingotPublishProd", "--dry-run","-PingotImmutableTags=true","-x",":iam:dockerPushProd",failure="镜像依赖不完整")
        print("PASS 双平台工具、独立服务版本、来源复用、任务图、范围/平台/摘要冲突")
    finally:
        for sub in (output / ".work").glob("**/*.json"):
            record = json.loads(sub.read_text())
            ref = record.get("plan", {}).get("reference") or record.get("reference")
            if ref and ref.startswith("localhost:1/") and ref.endswith("-" + batch):
                subprocess.run(["docker", "image", "rm", ref], env=env, capture_output=True)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="ingot-mixed-") as tmp:
        exercise(Path(tmp).resolve())
