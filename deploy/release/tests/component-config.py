"""在 Linux、Bash、Docker Compose v2 上复验含 env_file 的组件计划和重建。"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import uuid

RELEASE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(RELEASE / "tool"))
from components import compose


def run(*args):
    return subprocess.check_output(list(map(str, args)), text=True).strip()


def verify_journal(root, tool_image):
    release = root / "journal"
    release.mkdir()
    declared = release / "middleware-redis.json"
    declared.write_text('{"services": {}}')
    probe = [
        "docker", "run", "--rm", "--pull=never", "--network", "none", "--read-only",
        "--user", f"{os.getuid()}:{os.getgid()}", "-v", f"{release}:/journal:ro",
        "--entrypoint", "python3", tool_image, "-B", "-c",
        "from pathlib import Path; import json, sys; sys.path.insert(0, '/opt/ingot'); "
        "from instance import component_hashes; "
        "print(json.dumps(component_hashes(Path('/journal'), {'middleware': {'redis': {}}})))",
    ]
    initial = json.loads(run(*probe))
    assert initial == {declared.name: hashlib.sha256(declared.read_bytes()).hexdigest()}
    (release / "middleware-plan.json").write_text('{"id": "approved"}')
    (release / "middleware-redis-verified.json").write_text('{"result": "verified"}')
    assert json.loads(run(*probe)) == initial
    declared.write_text('{"services": {"redis": {}}}')
    assert json.loads(run(*probe)) != initial
    print("PASS approval and verification records preserve the declared middleware fingerprint")


def verify_created_container(name, owner, image, host):
    service = "ingot-gateway"
    cid = run(
        "docker", "create", "--network", "none", "--pull=never", "--health-cmd", "true",
        "--label", "com.docker.compose.project=" + name + "-app",
        "--label", "com.docker.compose.service=" + service,
        "--label", "io.ingot.instance=" + owner, "--label", "io.ingot.revision=fixture",
        image, "sleep", "3600",
    )
    observe = [
        "docker", "run", "--rm", "--network", "none", "--pull=never",
        "-v", "/var/run/docker.sock:/var/run/docker.sock", "-v", f"{RELEASE}:/kit:ro",
        "--entrypoint", "bash", host, "-ec", 'source /kit/host-operations.sh; instance=$1; snapshot',
        "fixture", name,
    ]
    try:
        fields = run(*observe).split()
        assert len(fields) == 8 and fields[:2] == [service, cid]
        assert fields[3:5] == ["created", "none"]
        run("docker", "start", cid)
        assert run(*observe).split()[3] == "running"
        print("PASS deployment observes a created container with no health state and detects startup")
    finally:
        run("docker", "rm", "-f", cid)


def exercise(root, image, host):
    name = "p5-component-" + uuid.uuid4().hex[:12]
    owner = hashlib.sha256(name.encode()).hexdigest()
    record = "deploy-" + uuid.uuid4().hex[:24]
    ref = run("docker", "image", "inspect", "--format", "{{.Id}} {{.Os}}/{{.Architecture}}", image).split()
    definition = dict(compose="kit.json", version="fixture", images=[dict(imageId=ref[0], platform=ref[1])])
    (root / "kit.json").write_text(
        json.dumps(
            {
                "services": {
                    "redis": {
                        "image": image,
                        "command": ["sleep", "3600"],
                        "env_file": ["${INGOT_COMPONENT_ENV_FILE}"],
                        "volumes": ["fixture:/data"],
                    }
                }
            }
        )
    )
    doc = compose("redis", dict(definition=definition, bundle="0" * 64), root, str(root), name, owner, ref[1])
    release = root / "releases" / record
    release.mkdir(parents=True)
    (release / "middleware-redis.json").write_text(json.dumps(doc))
    env = root / "config/middleware/redis.env"
    env.parent.mkdir(parents=True)
    cmd = [
        "docker",
        "run",
        "--rm",
        "--network",
        "none",
        "--pull=never",
        "--user",
        f"{os.getuid()}:{os.getgid()}",
        "--group-add",
        "0",
        "--entrypoint",
        "bash",
        "-v",
        "/var/run/docker.sock:/var/run/docker.sock",
        "-v",
        f"{root}:{root}",
        "-v",
        f"{RELEASE}:/kit:ro",
        host,
        "-ec",
        "set -o pipefail; source /kit/host-operations.sh; source /kit/maintenance-host.sh; "
        "dest=$1; instance=$2; owner_id=$3; rec=$4; op=middleware-apply; timeout=20; "
        'component_action "$5" "$rec" redis "${6:-}"',
        "fixture",
        root,
        name,
        owner,
        record,
    ]
    run("docker", "network", "create", "--internal", "--label", "io.ingot.instance=" + owner, name + "-net")
    try:
        verify_created_container(name, owner, image, host)
        env.write_text("MODE=first\n")
        plan = run(*cmd, "component-fingerprint")
        run(*cmd, "component-up", plan)
        assert run(*cmd, "component-status") == "unchanged"
        expected = run(*cmd, "component-fingerprint")
        env.write_text("MODE=second\n")
        assert run(*cmd, "component-status") == "changed"
        assert subprocess.run([*cmd, "component-up", expected], capture_output=True).returncode != 0
        run(*cmd, "component-up", run(*cmd, "component-fingerprint"))
        assert run(*cmd, "component-status") == "unchanged"
        print("PASS env_file fingerprint, stale approval refusal and verified component replacement")
    finally:
        for cid in run("docker", "ps", "-aq", "--filter", "label=io.ingot.instance=" + owner).split():
            run("docker", "rm", "-f", cid)
        run("docker", "network", "rm", name + "-net")


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("linux_host_image")
    p.add_argument("--image", default="alpine:3.22")
    p.add_argument("--tool-image", help="使用此次发布的工具镜像复验组件审批续办")
    a = p.parse_args()
    os.umask(0o077)
    with tempfile.TemporaryDirectory() as work:
        exercise(Path(work).resolve(), a.image, a.linux_host_image)
        if a.tool_image:
            verify_journal(Path(work).resolve(), a.tool_image)
