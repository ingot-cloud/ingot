#!/usr/bin/env python3
"""隔离 Docker 项目上的目标机验收；业务容器及外部回执使用合成测试材料。"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
import time
import uuid

import yaml

ROOT = Path(__file__).resolve().parents[3]
DEPLOY = ROOT / "deploy/release"
NAMES = ["auth", "bff", "file", "gateway", "iam", "member", "security"]


def run(*args, **kw):
    return subprocess.check_output(list(map(str, args)), text=True, **kw).strip()


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def put(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(value if isinstance(value, str) else json.dumps(value, indent=2))
    path.chmod(0o600)


class Fixture:
    def __init__(self, base, config, host_image):
        self.base = base.resolve()
        self.config = config.resolve()
        self.host_image = host_image
        self.name = "p4-" + uuid.uuid4().hex[:10]
        self.root = self.base / "installed"
        self.tags = []
        self.owner = hashlib.sha256(f"{self.root}\ntest\n{self.name}\n".encode()).hexdigest()
        self.net = self.name + "-net"
        self.host = [
            "docker",
            "run",
            "--rm",
            "--user",
            f"{os.getuid()}:{os.getgid()}",
            "--group-add",
            "0",
            "-e",
            "HOME=/tmp",
            "-e",
            f"TMPDIR={self.base}",
            "-v",
            "/var/run/docker.sock:/var/run/docker.sock",
            "-v",
            f"{self.base}:{self.base}",
            "-v",
            f"{self.config}:{self.config}:ro",
            "--entrypoint",
            "bash",
            host_image,
        ]
        self.images = {}

    def image(self, tag, dockerfile, context):
        tagged = self.name + "/" + tag
        run("docker", "build", "--tag", tagged, "-f", dockerfile, context, stderr=subprocess.DEVNULL)
        self.tags.append(tagged)
        ident = run("docker", "image", "inspect", "--format", "{{.Id}}", tagged)
        tar = self.base / (tag + ".tar")
        run("docker", "save", "-o", tar, tagged)
        return dict(reference=tagged + ":latest", imageId=ident, platform=self.platform, sha256=sha(tar)), tar

    def setup(self):
        self.platform = run(
            "docker", "image", "inspect", "--format", "{{.Os}}/{{.Architecture}}", self.host_image
        )
        self.root.mkdir(mode=0o700)
        put(
            self.root / "deploy.env",
            f"INSTANCE_NAME={self.name}\nCONFIG_INPUT_DIR={self.config}\nHEALTH_TIMEOUT_SECONDS=12\nHEALTH_INTERVAL_SECONDS=1\nHEALTH_SUCCESS_COUNT=2\n",
        )
        self.tool, self.ttar = self.image("tool", DEPLOY / "tool/Dockerfile", DEPLOY / "tool")
        d = self.base / "app"
        d.mkdir()
        for n in (1, 2, 3):
            put(
                d / "Dockerfile",
                f'FROM alpine:3.22\nLABEL fixture.version="{n}" fixture.owner="{self.name}"\nCMD ["sleep","infinity"]\n',
            )
            self.images[n] = self.image(f"app{n}", d / "Dockerfile", d)
        run(
            "docker",
            "network",
            "create",
            "--internal",
            "--label",
            "io.ingot.instance=" + self.owner,
            self.net,
        )
        aliases = []
        for host in ("p4-fixture", "mysql-db", "redis", "minio"):
            aliases += ["--network-alias", host]
        run(
            "docker",
            "run",
            "-d",
            "--name",
            self.name + "-external",
            "--network",
            self.net,
            *aliases,
            "--entrypoint",
            "python3",
            self.tool["imageId"],
            "-c",
            "import socketserver,threading,time\nclass Handler(socketserver.BaseRequestHandler):\n def handle(self): pass\n"
            "for p in (3306,6379,8848,9000):\n s=socketserver.ThreadingTCPServer(('',p),Handler);threading.Thread(target=s.serve_forever,daemon=True).start()\ntime.sleep(3600)",
        )

    def pack(self, services, v, bad=False):
        stem = "ingot-fixture-" + uuid.uuid4().hex[:8]
        d = self.base / stem
        (d / "services").mkdir(parents=True)
        for n in ("deploy.sh", "host-operations.sh", "maintenance-host.sh", "installed.sh"):
            shutil.copyfile(DEPLOY / n, d / n if n == "deploy.sh" else d / "services" / n)
        for n in ("preflight.py", "runtime_env.py"):
            shutil.copyfile(ROOT / "deploy/services" / n, d / "services" / n)
        models = {}
        imports = {}
        for s in services:
            path = ROOT / "ingot-service" / ("ingot-" + s)
            if s not in ("gateway", "bff"):
                path /= "ingot-" + s + "-provider"
            prof = yaml.safe_load((path / "src/main/resources/application-test.yml").read_text())
            imports[s] = [
                x.split("nacos:")[1].replace("${spring.application.name}", "in-service-" + s)
                for x in prof["spring"]["config"]["import"]
            ]
            models["ingot-" + s] = dict(
                image="fixture",
                restart="no",
                healthcheck=dict(
                    test=["CMD", "false" if bad else "true"], interval="1s", timeout="1s", retries=2
                ),
            )
        put(d / "nacos/requirements.json", dict(group="TEST_GROUP", imports=imports))
        put(d / "services/docker-compose.standalone.yml", dict(services=models))
        (d / "images").mkdir()
        tool = dict(self.tool, file="images/ingot-deploy-tools.tar")
        os.link(self.ttar, d / tool["file"])
        rows = []
        for s in services:
            item, tar = self.images[v]
            row = dict(item, file=f"images/ingot-{s}.tar", service=s, version="2.0.0")
            os.link(tar, d / row["file"])
            rows.append(row)
        scope = "full" if set(services) == set(NAMES) else "update-" + "-".join(services)
        put(d / "release.tsv", f"test\texternal\t{scope}\n")
        put(
            d / "tools.tsv",
            "\t".join(tool[k] for k in ("platform", "imageId", "reference", "file", "sha256")) + "\n",
        )
        files = {
            p.relative_to(d).as_posix(): dict(size=p.stat().st_size, sha256=sha(p))
            for p in d.rglob("*")
            if p.is_file()
        }
        put(
            d / "manifest.json",
            dict(
                schema=1,
                kind="standard",
                version="2.0.0",
                buildId=stem,
                platformId=self.platform.split("/")[-1],
                createdAt="2026-12-06T00:00:00Z",
                commit="0" * 40,
                environment="test",
                profile="test",
                components={},
                services=rows,
                tools=[tool],
                scope=scope,
                transport="offline",
                environmentMaterial=dict(state="external"),
                compatibility={s: dict(sourceVersions=[]) for s in services},
                files=files,
            ),
        )
        put(
            d / "SHA256SUMS",
            "".join(f"{sha(p)}  {p.relative_to(d)}\n" for p in sorted(d.rglob("*")) if p.is_file()),
        )
        archive = self.base / (stem + ".tar.gz")
        with tarfile.open(archive, "w:gz", compresslevel=1) as t:
            for p in d.rglob("*"):
                if p.is_file():
                    info = t.gettarinfo(str(p), stem + "/" + p.relative_to(d).as_posix())
                    info.type = tarfile.REGTYPE
                    info.linkname = ""
                    info.size = p.stat().st_size
                    with p.open("rb") as stream:
                        t.addfile(info, stream)
        return d, archive, sha(archive)

    def invoke(self, op, package=None, *args, status="success"):
        source = package[0] if package else self.root
        cmd = [*self.host, source / "deploy.sh", op]
        if package:
            cmd += ["--install-dir", self.root, "--archive", package[1], "--sha256", package[2]]
        p = subprocess.run(list(map(str, [*cmd, *args])), text=True, capture_output=True, timeout=210)
        try:
            out = json.loads(p.stdout.strip().splitlines()[-1])
        except (ValueError, IndexError):
            if status == "failed" and p.returncode:
                return {}
            raise AssertionError((op, p.returncode, p.stderr[-600:], p.stdout[-500:]))
        if out["status"] != status:
            raise AssertionError((op, p.returncode, out))
        return out.get("result", out)

    def evidence(self, a):
        folder = self.root / "releases" / a["record"]
        proof = json.loads((folder / "external.example.json").read_text())
        proof.update(
            databases=dict.fromkeys(proof["databases"], "fixture-base"),
            ledger="PREPARE",
            compatible=True,
            operator="fixture",
            reference="isolated-test",
            backup="fixture-backup",
            expiresUnix=int(time.time()) + 600,
        )
        put(self.base / "evidence.json", proof)
        return self.base / "evidence.json"

    def complete(self, op, package=None, extra=()):
        a = self.invoke(op, package, *extra, status="pending-external")
        folder = self.root / "releases" / a["record"]
        if op == "install":
            compose = folder / "compose.json"
            original = compose.read_bytes()
            compose.write_bytes(original + b" ")
            denied = self.invoke(op, package, *extra, status="failed")
            assert "编排发生变化" in denied["message"]
            compose.write_bytes(original)
        args = [*extra, "--evidence", self.evidence(a)]
        self.invoke(op, package, *args, status="pending-acceptance")
        accepted = json.loads((folder / "acceptance.example.json").read_text())
        put(self.base / "accept.json", dict(accepted, operator="fixture", reference="synthetic-observation"))
        return self.invoke(op, package, *args, "--acceptance", self.base / "accept.json")

    def rollback(self, service=None):
        args = ["--service", service] if service else []
        preview = self.invoke("rollback", None, *args)
        p = self.base / "approval.json"
        put(
            p,
            dict(
                plan=preview["plan"],
                action="rollback",
                owner=self.owner,
                operator="fixture",
                reference="test",
                expiresUnix=int(time.time()) + 180,
            ),
        )
        return self.complete("rollback", extra=["--plan", preview["plan"], "--approval", p])

    def evict_fixture_image(self, version):
        row, _ = self.images[version]
        assert row["reference"].startswith(self.name + "/")
        run("docker", "image", "rm", row["reference"])
        assert subprocess.run(["docker", "image", "inspect", row["imageId"]], capture_output=True).returncode

    def exercise(self):
        self.setup()
        full = self.pack(NAMES, 1)
        self.invoke("check", full)
        self.invoke("check", full, "--identity", self.config / "compose.env", status="failed")
        self.invoke("check", full, "--config-dir", self.base / "missing", status="failed")
        assert not (self.root / "state").exists()
        self.evict_fixture_image(1)
        initial = self.complete("install", full)
        initial_live = self.invoke("status")["actual"]
        shutil.rmtree(full[0])
        full[1].unlink()
        gateway = self.pack(["gateway"], 2)
        altered = self.base / "altered"
        shutil.copytree(self.config, altered)
        with (altered / "runtime/common.env").open("a") as fp:
            fp.write("\n# fixture shared revision\n")
        denied = self.invoke("upgrade", gateway, "--config-dir", altered, status="failed")
        assert "共享配置" in denied["message"] and self.invoke("status")["actual"] == initial_live

        lock_code = (
            "import os,fcntl,time; fd=os.open('/state',os.O_RDONLY); "
            "fcntl.flock(fd,fcntl.LOCK_EX);open('/state/.fixture-lock','w').close();time.sleep(60)"
        )
        lock_id = run(
            "docker",
            "run",
            "-d",
            "--rm",
            "--network",
            "none",
            "--user",
            f"{os.getuid()}:{os.getgid()}",
            "-v",
            f"{self.root}/state:/state",
            "--entrypoint",
            "python3",
            self.tool["imageId"],
            "-c",
            lock_code,
        )
        try:
            for _ in range(50):
                if (self.root / "state/.fixture-lock").exists():
                    break
                time.sleep(0.1)
            denied = self.invoke("upgrade", gateway, status="failed")
            assert "占用" in denied["message"]
        finally:
            run("docker", "rm", "-f", lock_id)
        self.complete("upgrade", gateway)
        live = self.invoke("status")["actual"]
        assert all(initial_live[s] == live[s] for s in NAMES if s != "gateway")
        self.complete("upgrade", self.pack(["iam"], 3))
        after = self.invoke("status")["actual"]
        self.rollback("gateway")
        restored = self.invoke("status")["actual"]
        assert (
            restored["gateway"]["image"] == initial_live["gateway"]["image"]
            and restored["iam"] == after["iam"]
        )
        self.evict_fixture_image(2)
        shutil.rmtree(gateway[0])
        gateway[1].unlink()
        self.rollback()
        assert self.invoke("status")["actual"]["gateway"]["image"] == after["gateway"]["image"]
        self.invoke("stop", None, "--service", "gateway")
        self.invoke("start", None, "--service", "gateway")
        self.invoke("restart", None, "--service", "iam")
        self.invoke("logs", None, "--service", "gateway")
        # 预览后现场改变，旧授权必须在替换之前失效。
        plan = self.invoke("rollback", None, "--service", "gateway", "--to", initial)["plan"]
        approval = self.base / "approval.json"
        put(
            approval,
            dict(
                plan=plan,
                owner=self.owner,
                action="rollback",
                operator="fixture",
                reference="test",
                expiresUnix=int(time.time()) + 300,
            ),
        )
        self.invoke("restart", None, "--service", "gateway")
        self.invoke("rollback", None, "--plan", plan, "--approval", approval, status="failed")
        baseline = self.invoke("status")
        broken = self.pack(["gateway"], 3, bad=True)
        attempt = self.invoke("upgrade", broken, status="pending-external")
        evidence = self.evidence(attempt)
        proof = json.loads(evidence.read_text())
        put(evidence, dict(proof, expiresUnix=0))
        self.invoke("upgrade", broken, "--evidence", evidence, status="failed")
        assert self.invoke("status")["actual"] == baseline["actual"]
        put(evidence, proof)
        self.invoke("upgrade", broken, "--evidence", evidence, status="failed")
        failed = self.invoke("status")
        assert failed["verified"] == baseline["verified"] and failed["operation"]["phase"] == "failed-health"
        assert failed["actual"]["gateway"]["health"] == "unhealthy"
        assert all(failed["actual"][s] == baseline["actual"][s] for s in NAMES if s != "gateway")
        self.rollback("gateway")
        success = self.invoke("status")
        assert success["actual"]["gateway"]["image"] == baseline["actual"]["gateway"]["image"]
        assert success["actual"]["gateway"]["health"] == "healthy"
        pin = self.root / "state/keep" / initial
        put(pin, "retain")
        clean = self.invoke("cleanup")
        assert initial not in clean["records"]
        pin.unlink()
        clean = self.invoke("cleanup")
        assert initial in clean["records"]
        put(
            approval,
            dict(
                plan=clean["plan"],
                owner=self.owner,
                action="cleanup",
                operator="fixture",
                reference="test",
                expiresUnix=int(time.time()) + 300,
            ),
        )
        removed = self.invoke("cleanup", None, "--plan", clean["plan"], "--approval", approval)
        assert initial in removed["removed"] and not (self.root / "releases" / initial).exists()
        assert self.invoke("status")["verified"] == success["verified"]
        print(
            "PASS isolated Docker install, offline retention, selective upgrades, unchanged peers, service/full rollback, maintenance, stale plan, expired proof, concurrent lock, shared config, candidate integrity, unhealthy upgrade, explicit recovery and cleanup",
            flush=True,
        )

    def close(self):
        ids = run("docker", "ps", "-aq", "--filter", "label=io.ingot.instance=" + self.owner).split()
        for obj in [*ids, self.name + "-external"]:
            subprocess.run(["docker", "rm", "-f", obj], capture_output=True)
        subprocess.run(["docker", "network", "rm", self.net], capture_output=True)
        if self.tags:
            subprocess.run(["docker", "image", "rm", *self.tags], capture_output=True)


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("private_test_config", type=Path)
    p.add_argument("linux_host_image")
    p.add_argument("--work", type=Path)
    a = p.parse_args()
    with tempfile.TemporaryDirectory() as tmp:
        folder = a.work or Path(tmp)
        folder.mkdir(exist_ok=True)
        f = Fixture(folder, a.private_test_config, a.linux_host_image)
        try:
            f.exercise()
        finally:
            f.close()
