#!/usr/bin/env python3
"""用隔离 Git 工程和真实 Docker daemon 验证镜像任务；远端状态用本地文件注入，无外部推送。"""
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
PLUGIN = TESTS.parent
ROOT = PLUGIN.parents[1]


def sha(value):
    return hashlib.sha256(value).hexdigest()


def docker_fixture():
    """Docker 构建、inspect 和 save 透传；仅模拟远端标签与一次上传失败。"""
    args = sys.argv[1:]
    store = Path(os.environ["INGOT_TEST_REMOTE"])
    ref = args[-1]
    if args[:2] == ["image", "inspect"] and (os.getenv("INGOT_TEST_WRONG_ARCH") or os.getenv("INGOT_TEST_NO_CONFIG_DIGEST")):
        result = subprocess.run(["docker", *args], capture_output=True)
        if result.returncode:
            sys.stderr.buffer.write(result.stderr)
            return result.returncode
        image = json.loads(result.stdout)
        if os.getenv("INGOT_TEST_WRONG_ARCH"):
            image[0]["Architecture"] = "wrong"
        if os.getenv("INGOT_TEST_NO_CONFIG_DIGEST"):
            image[0].get("Descriptor", {}).get("annotations", {}).pop("config.digest", None)
        print(json.dumps(image))
        return 0
    if args[0] == "push":
        with (store / "pushes").open("a") as calls:
            calls.write(ref + "\n")
        if ref.split("/")[-1].split(":")[0] == os.getenv("INGOT_TEST_FAIL_PUSH"):
            return 1
        with tempfile.TemporaryFile() as saved:
            subprocess.run(["docker", "image", "save", ref], stdout=saved, check=True)
            saved.seek(0)
            with tarfile.open(fileobj=saved) as archive:
                descriptor, = json.load(archive.extractfile("manifest.json"))
                config = "sha256:" + sha(archive.extractfile(descriptor["Config"]).read())
        raw = json.dumps({"config": {"digest": config}}).encode()
        digest = "sha256:" + sha(raw)
        (store / sha(ref.encode())).write_text(digest)
        (store / digest.split(":")[1]).write_bytes(raw)
        return 0
    if args[:2] == ["buildx", "imagetools"]:
        if "--raw" in args:
            print((store / ref.split("@sha256:")[1]).read_text())
        else:
            tag = store / sha(ref.encode())
            if not tag.exists():
                print("ERROR: fixture: not found", file=sys.stderr)
                return 1
            print("Digest: " + tag.read_text())
        return 0
    if args[:2] == ["buildx", "build"]:
        with (store / "built").open("a") as calls:
            calls.write(args[args.index("-t") + 1] + "\n")
    os.execvp("docker", ["docker", *args])


def exercise(temp):
    checkout, remote, output, envs = (temp / part for part in ("repo", "remote", "output", "envs"))
    checkout.mkdir()
    remote.mkdir()
    shim = temp / "docker-fixture"
    shutil.copyfile(__file__, shim)
    shim.chmod(0o755)
    # 临时检出仅继承本机工具定位信息，CI 变量及业务秘密不传给子进程。
    inherited = ("PATH", "HOME", "TMPDIR", "LANG", "JAVA_HOME", "GRADLE_USER_HOME", "DOCKER_HOST",
                 "DOCKER_CONTEXT", "DOCKER_CONFIG", "SystemRoot", "USERPROFILE", "TEMP", "TMP")
    env = {key: os.environ[key] for key in inherited if key in os.environ}
    env["PATH"] = os.pathsep.join(dict.fromkeys(os.get_exec_path(env)))
    env["INGOT_TEST_REMOTE"] = str(remote)

    def put(name, value):
        path = checkout / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(value)

    def git(*args):
        return subprocess.check_output(["git", *args], cwd=checkout, env=env, text=True).strip()

    def gradle(*args, fails=None, custom=None):
        result = subprocess.run([str(ROOT / "gradlew"), "--offline", "--console=plain", "--parallel",
                                 *([] if any(a.startswith("--max-workers=") for a in args) else ["--max-workers=2"]),
                                 "-p", str(checkout), *args], cwd=checkout, env=env | (custom or {}),
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        if (fails is None and result.returncode) or (fails is not None and (not result.returncode or fails not in result.stdout)):
            raise AssertionError(result.stdout[-3800:])
        return result.stdout

    def record(batch, service, environment="test"):
        base = output / ".work" / environment / batch
        return json.loads(next(base.glob("*/" + service + "/*/image.json")).read_text())

    def calls(name):
        path = remote / name
        return path.read_text().splitlines() if path.exists() else []

    put("settings.gradle", f"pluginManagement {{ includeBuild({str(PLUGIN)!r}); repositories {{ mavenCentral(); gradlePluginPortal() }} }}\nrootProject.name='fixture'\ninclude 'gateway', 'iam'\n")
    put("build.gradle", f"plugins {{ id 'com.ingot.plugin.assemble' apply false }}\napply from: {str(ROOT / 'config/module-version.gradle')!r}\n")
    put(".gitignore", ".gradle/\n**/build/\noutput/\nlocal.gradle\n")
    put("gradle.properties", f"MODULE_VERSION=2.0.1\ningot.dockerCmd={shim}\norg.gradle.jvmargs=-Xmx384m -XX:ActiveProcessorCount=4\n")
    put("gateway/gradle.properties", "MODULE_VERSION=2.1.0\n")
    namespace = "localhost:1"
    # local.gradle 只指向环境根目录和发布输出。发布选项写在各环境自己的 env.gradle。
    prefs = "ingotLocal { environmentRoot = " + repr(str(envs)) + "; releaseOutput = " + repr(str(output)) + " }"
    put("local.gradle", prefs)
    options = dict(test="ingotEnvironment { release { platform = 'linux/amd64'; platforms { gateway = 'linux/arm64' } } }",
                   prod="ingotEnvironment { release { platforms { iam = 'linux/amd64' } } }")
    for name, text in options.items():
        (envs / name).mkdir(parents=True)
        (envs / name / "env.gradle").write_text(text)
    for service in ("gateway", "iam"):
        extra = "docker { env('prod') { platform = 'linux/arm64' } }" if service == "iam" else ""
        put(service + "/build.gradle", "plugins { id 'java'; id 'com.ingot.plugin.assemble' }\n"
            f"apply from: {str(ROOT / 'config/docker-assemble.gradle')!r}\n"
            f"ingotAssemble {{ serviceName='{service}'; {extra} }}\n"
            "if (hasProperty('fixtureModulePlatform')) ingotAssemble.docker.platform = property('fixtureModulePlatform')\n"
            "if (hasProperty('fixtureJarVersion')) tasks.named('jar') { archiveVersion.set('7.0.0') }\n"
            "if (hasProperty('omitFixtureJar')) tasks.named('jar') { outputs.upToDateWhen { false }; "
            "doLast { archiveFile.get().asFile.delete() } }\n")
        put(service + "/src/main/resources/application.properties", "fixture=ok\n")
        for profile in ("dev", "test", "prod"):
            put(f"{service}/src/main/docker/{profile}/Dockerfile",
                f'FROM scratch\nCOPY *.jar /app/app.jar\nENV JAVA_OPTS="-Dspring.profiles.active={profile}"\n')
    git("init", "-q")
    git("add", ".")
    git("-c", "user.name=fixture", "-c", "user.email=fixture@localhost", "-c", "commit.gpgSign=false", "commit", "-qm", "fixture")
    commit = git("rev-parse", "HEAD")
    git("tag", "v2.0.1")
    token = uuid.uuid4().hex[:12]

    def run(task, batch=None, *args, **kwargs):
        options = [task, "-PingotRegistry=" + namespace]
        if not any(arg.startswith("-PingotImmutableTags=") for arg in args):
            options.append("-PingotImmutableTags=true")
        options.extend(args)
        if batch:
            options.append("-PingotBuildId=" + token + batch)
        return gradle(*options, **kwargs)

    try:
        run("ingotSaveProd", "prod", "-PingotPlatform=linux/arm64",
            custom={"CI_COMMIT_TAG": "v2.0.1", "INGOT_TEST_NO_CONFIG_DIGEST": "1"})
        prod = record(token + "prod", "iam", "prod")
        assert prod["actualPlatform"] == "linux/amd64" and prod["plan"]["commit"] == commit and not prod["plan"]["dirty"]
        gateway = record(token + "prod", "gateway", "prod")
        assert gateway["plan"]["rootVersion"] == "2.0.1" and gateway["plan"]["serviceVersion"] == "2.1.0"
        assert gateway["plan"]["tag"] == "2.1.0-prod-arm64-" + token + "prod"
        assert prod["tar"] == "ingot-iam.tar" and "/ingot/iam:" in prod["plan"]["reference"]
        with tarfile.open(next((output/".work/prod"/(token+"prod")).glob("*/iam/*/*.tar"))) as archive:
            descriptor, = json.load(archive.extractfile("manifest.json"))
            assert prod["imageId"] == "sha256:" + sha(archive.extractfile(descriptor["Config"]).read())
        built = calls("built")
        run("ingotSaveProd", "prod", "-PingotPlatform=linux/arm64")
        assert built == calls("built") and prod == record(token + "prod", "iam", "prod")
        run("ingotBuildProd", "prod", "-PingotPlatform.iam=linux/arm64", fails="构建编号已由不同来源")
        run("ingotBuildProd", "tag", custom={"CI_COMMIT_TAG":"v7.0.0"}, fails="CI_COMMIT_TAG")
        ranking = run(":iam:dockerBuildDev", "rank", "-PfixtureModulePlatform=linux/arm64", "-PingotPlatform=linux/amd64", "--dry-run")
        assert "iam dev linux/arm64（模块默认）" in ranking
        changed_version = run("ingotBuildTest", "versions", "-PMODULE_VERSION=2.0.2", "--dry-run")
        assert "/ingot/iam:2.0.2-test-" in changed_version and "/ingot/gateway:2.1.0-test-" in changed_version
        run(":gateway:dockerBuildTest", "version-mismatch", "-PfixtureJarVersion", fails="JAR 归档版本与服务版本不符")
        run("ingotBuildTest", "mixed")
        run("ingotBuildTest", "swapped", "-PingotPlatform.gateway=linux/amd64", "-PingotPlatform.iam=linux/arm64")
        signatures = [json.loads((output/".work/test"/(token + key)/"plan.json").read_text())["platformId"]
                      for key in ("mixed", "swapped")]
        assert signatures[0].startswith("mixed-") and signatures[0] != signatures[1]
        run(":gateway:dockerBuildTest", "mixed", fails="构建编号已由不同来源")
        root = run("ingotBuildDev", "dev", "-PingotServices=gateway", "-PingotPlatform=linux/arm64")
        assert ":iam:jar" not in root
        first = calls("built")
        run(":gateway:dockerBuildDev", "dev", "-PingotPlatform=linux/arm64")
        assert first == calls("built") and "-dev-arm64-" in record(token + "dev", "gateway", "dev")["plan"]["tag"]
        run(":gateway:dockerBuildTest", None)
        run(":gateway:dockerBuildTest", None)
        assert calls("built")[-1] != calls("built")[-2]
        for services in ("gateway,", "unknown", "iam,iam", ""):
            run("ingotBuildTest", "invalid", "-PingotServices=" + services, fails="ingotServices")
        skipped = run("ingotBuildTest", "none", "-PingotServices=none")
        assert ":gateway:jar" not in skipped and ":iam:jar" not in skipped
        assert not (output / ".work/test" / (token + "none")).exists()
        run(":gateway:dockerBuildTest", "invalid", "-PingotServices=iam", fails="范围冲突")
        run("ingotBuildTest", "invalid", "-PingotPlatform.gateway=", fails="仅支持")
        run("ingotBuildTest", "invalid", "-PingotPlatform.typo=linux/arm64", fails="未知服务")
        run("ingotBuildTest", "../invalid", fails="单段标识")
        run("ingotBuildTest", "mixed", custom={"INGOT_TEST_WRONG_ARCH":"1"}, fails="实际镜像平台")
        recipe = checkout / "gateway/src/main/docker/test/Dockerfile"
        original = recipe.read_text()
        recipe.write_text(original.replace("profiles.active=test", "profiles.active=prod"))
        run(":gateway:dockerBuildTest", "profile", fails="Spring profile")
        recipe.write_text(original)
        put("gateway/build/libs/old.jar", "stale")
        run(":gateway:dockerBuildTest", "missing", "-PomitFixtureJar", fails="缺少当前模块的 JAR")
        if os.name == "posix":
            import fcntl
            for path in [checkout/".gradle/ingot-images.lock", output/".work/test"/(token + "mixed")/"batch.lock"]:
                with path.open("r+") as lock:
                    fcntl.lockf(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    run("ingotBuildTest", "mixed", fails="另一个镜像构建")
        run(":gateway:dockerBuildTest", "excluded", "-x", ":gateway:jar", fails="不能排除")
        put("local.gradle", prefs + "\nthrow new RuntimeException('NEVER_EXECUTE')\n")
        run("ingotBuildTest", "invalid", fails="字面量")
        put("local.gradle", "ingotRelease { output { directory = " + repr(str(output)) + " } }")
        run("ingotBuildTest", "invalid", fails="ingotRelease 已停用")
        put("local.gradle", prefs)
        selected = envs / "test/env.gradle"
        selected.write_text(options["test"] + "\nthrow new RuntimeException('NEVER_EXECUTE')\n")
        run("ingotBuildTest", "invalid", fails="字面量")
        selected.write_text(options["test"].replace("platform =", "plateform ="))
        run("ingotBuildTest", "invalid", fails="未定义字段")
        selected.write_text(options["test"])
        run("ingotBuildTest", "invalid", "-PingotEnvDir=" + str(envs / "test"), fails="ingotEnvRoot")
        # 单次参数换到没有 env.gradle 的环境根目录时全部使用缺省值。
        fallback = run("ingotBuildTest", "defaults", "-PingotEnvRoot=" + str(temp / "empty"), "--dry-run")
        assert "gateway test linux/amd64（公共默认）" in fallback and "使用缺省值" in fallback
        run("ingotPushTest", "unprotected", "-PingotImmutableTags=false", fails="不可变保护")
        assert not (output / ".work/test" / (token + "unprotected") / "plan.json").exists()
        recipe.write_text(original + "\n# unstaged\n")
        run("ingotBuildProd", "dirty", fails="干净")
        recipe.write_text(original)
        put("untracked.txt", "dirty")
        run("ingotBuildProd", "dirty", fails="干净")
        git("add", "untracked.txt")
        run("ingotBuildProd", "dirty", fails="干净")
        put("iam/src/main/resources/application.properties", "password=INGOT_SECRET_CANARY_fixture\n")
        built = calls("pushes")
        reason = run("ingotPushTest", "secret", "--continue", fails="敏感")
        assert "INGOT_SECRET_CANARY_fixture" not in reason and built == calls("pushes")
        assert record(token + "secret", "iam")["plan"]["dirty"]
        put("iam/src/main/resources/application.properties", "fixture=ok\n")
        run("ingotBuildTest", "secret", fails="装配输入不同")
        # 部分完成的状态可逐项复核；失败后新的调用只上传缺项。
        run("ingotPushTest", "online", "--max-workers=1",
            custom={"INGOT_TEST_FAIL_PUSH":"iam", "INGOT_TEST_NO_CONFIG_DIGEST":"1"}, fails="推送镜像")
        assert record(token + "online", "gateway")["pushStatus"] == "verified"
        assert record(token + "online", "iam")["pushStatus"] == "started"
        first = calls("built")
        run("ingotPushTest", "online")
        assert first == calls("built")
        assert sum("/gateway:" in ref for ref in calls("pushes")) == 1
        result = record(token + "online", "iam")
        assert "@sha256:" in result["repoDigest"]
        (remote / sha(result["plan"]["reference"].encode())).write_text("sha256:" + "a"*64)
        first = calls("pushes")
        run("ingotPushTest", "online", fails="仓库摘要")
        assert first == calls("pushes")
        tar = next((output/".work/prod"/(token+"prod")).glob("*/iam/*/*.tar"))
        with tar.open("ab") as stream:
            stream.write(b"corruption")
        git("reset", "-q", "HEAD", "--", "untracked.txt")
        (checkout/"untracked.txt").unlink()
        run("ingotSaveProd", "prod", "-PingotPlatform=linux/arm64", fails="已有 TAR 无法核实")
        image = record(token + "mixed", "gateway")["plan"]["reference"]
        other = record(token + "swapped", "gateway")["plan"]["reference"]
        subprocess.run(["docker", "tag", other, image], check=True)
        run("ingotBuildTest", "mixed", fails="本地镜像 ID")
        print("PASS clean PROD, independent versions, mixed platforms, scopes, batch IDs, retries, dirty source, secret barrier, partial push, tampering")
    finally:
        for ref in set(calls("built")):
            subprocess.run(["docker", "image", "rm", ref], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


if __name__ == "__main__":
    if Path(sys.argv[0]).name == "docker-fixture":
        sys.exit(docker_fixture())
    with tempfile.TemporaryDirectory(prefix="ingot-images-") as tmp:
        exercise(Path(tmp).resolve())
