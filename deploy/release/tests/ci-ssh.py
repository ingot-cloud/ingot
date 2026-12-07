"""在回环 OpenSSH、独立 Docker 项目及合成业务容器中执行 CI 交接和续办。"""
import argparse
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "ci"))
from handoff import publish, stage, write
from ssh_job import deploy, Invalid

source = importlib.util.spec_from_file_location("target_smoke", Path(__file__).with_name("target-smoke.py"))
smoke = importlib.util.module_from_spec(source)
source.loader.exec_module(smoke)
run = smoke.run


def exercise(work, config, host):
    lab = work / "target host"
    lab.mkdir()
    f = smoke.Fixture(lab, config, host)
    ops = lab / "authority"
    tools = lab / "trusted"
    spool = lab / "receipt"
    scratch = lab / "tmp"
    client = work / "runner/test/fixture"
    for d in (ops, tools, spool, scratch, client):
        d.mkdir(parents=True, mode=0o700)
    shutil.copyfile(smoke.DEPLOY / "receive.sh", tools / "receive.sh")
    shutil.copyfile(smoke.DEPLOY / "ci/target.sh", tools / "target.sh")
    (ops / "target.tsv").write_text(f"fixture\ttest\t{f.name}\t{f.root}\t{spool}\n")
    run("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", client / "identity")
    pub = (client / "identity.pub").read_text().strip()
    (lab / "authorized_keys").write_text(
        f"restrict,command=\"env TMPDIR='{scratch}' bash '{tools}/target.sh' '{ops}'\" {pub}\n"
    )
    server = f.name + "-ssh"
    try:
        f.setup()
        _, archive, digest = f.pack(smoke.NAMES, 1)
        build = archive.name[:-7]
        result = work / "result.json"
        # Only the service image and approved receipts in this smoke test are synthetic.
        shutil.copyfile(archive, work / archive.name)
        write(
            result,
            dict(
                archive=archive.name,
                kind="standard",
                environment="test",
                buildId=build,
                batch=None,
                sha256=digest,
                size=archive.stat().st_size,
            ),
        )
        chain = stage(
            result,
            work / "transfer",
            work / "proofs",
            "ci-1-1-1",
            "test",
            "standard",
            build,
            "full",
            "issuer",
            {},
        )
        publish(work / "transfer", work / "proofs", work / "store", "test", "ci-1-1")
        (work / "output").mkdir()
        write(work / "output/ci-archived.json", {k: chain[k] for k in ("producer", "key", "sha256")})
        setup = """
set -eu
groupadd -fo -g "$2" fixturegroup
useradd -o -u "$1" -g "$2" -G 0 -m -s /bin/bash fixture
passwd -d fixture >/dev/null
install -m 644 "$3/authorized_keys" /etc/ssh/fixture_keys
ssh-keygen -q -t ed25519 -N "" -f /run/fixture_host
exec /usr/sbin/sshd -D -e -h /run/fixture_host -p 2222 -o PasswordAuthentication=no -o PermitRootLogin=no -o UsePAM=no -o AuthorizedKeysFile=/etc/ssh/fixture_keys -o StrictModes=yes -o AllowUsers=fixture
"""
        run(
            "docker",
            "run",
            "-d",
            "--name",
            server,
            "-p",
            "127.0.0.1::2222",
            "-v",
            f"{lab}:{lab}",
            "-v",
            f"{config}:{config}:ro",
            "-v",
            "/var/run/docker.sock:/var/run/docker.sock",
            "--entrypoint",
            "bash",
            host,
            "-c",
            setup,
            "fixture",
            os.getuid(),
            os.getgid(),
            lab,
        )
        port = int(run("docker", "port", server, "2222/tcp").rsplit(":", 1)[1])

        def ssh_args(cmd):
            return [
                "ssh",
                "-F",
                "/dev/null",
                "-T",
                "-i",
                str(client / "identity"),
                "-p",
                str(port),
                "-o",
                "IdentitiesOnly=yes",
                "-o",
                "BatchMode=yes",
                "-o",
                "StrictHostKeyChecking=yes",
                "-o",
                "GlobalKnownHostsFile=/dev/null",
                "-o",
                "UserKnownHostsFile=" + str(client / "known_hosts"),
                "fixture@127.0.0.1",
                cmd,
            ]

        def ssh(cmd, data=None):
            return subprocess.run(ssh_args(cmd), input=data, capture_output=True, timeout=300)

        write(client / "target.json", dict(host="127.0.0.1", user="fixture", port=port))
        # Read the test host public key through the local fixture controller.
        for _ in range(30):
            keyfile = subprocess.run(
                ["docker", "exec", server, "cat", "/run/fixture_host.pub"], capture_output=True, text=True
            )
            if keyfile.returncode == 0:
                break
            time.sleep(1)
        key = keyfile.stdout.strip()
        assert key.startswith("ssh-ed25519 ")
        known = client / "known_hosts"
        known.write_text(f"[127.0.0.1]:{port} {key}\n")
        e = dict(
            INGOT_ENV="test",
            INGOT_ENABLE_SSH="true",
            INGOT_TARGET="fixture",
            INGOT_DEPLOY_ACTION="install",
            INGOT_TARGET_DIR=str(work / "runner"),
            INGOT_STORE_DIR=str(work / "store"),
            INGOT_PROOF_DIR=str(work / "proofs"),
            CI_PROJECT_ID="1",
            CI_PIPELINE_ID="1",
            GITLAB_USER_LOGIN="operator",
            INGOT_TICKET="change01",
        )
        for _ in range(30):
            if ssh("ingot status fixture test").returncode == 0:
                break
            time.sleep(1)
        else:
            raise RuntimeError("fixture SSH unavailable")
        old = known.read_bytes()
        known.write_bytes(b"")
        assert ssh("ingot status fixture test").returncode != 0
        known.write_bytes(old)
        suffix = f"fixture test install {digest} operator change01"
        assert ssh("ingot probe " + suffix).returncode != 0
        ticket = ops / "approvals/operator/change01.tsv"
        ticket.parent.mkdir(parents=True)
        grant = dict(
            environment="test",
            instance=f.name,
            root=str(f.root),
            action="install",
            scope="full",
            sha256=digest,
            current="none",
            plan="new",
            requester="operator",
            approver="reviewer",
            reference="fixture-change",
            expiresUnix=int(time.time()) + 3600,
        )

        def issue(proof):
            fields = (
                "environment",
                "instance",
                "root",
                "action",
                "scope",
                "sha256",
                "current",
                "plan",
                "requester",
                "approver",
                "expiresUnix",
                "reference",
            )
            ticket.write_text("\t".join(str(proof[k]) for k in fields) + "\n")

        inventory = ops / "target.tsv"
        test_inventory = inventory.read_text()
        inventory.write_text(test_inventory.replace("\ttest\t", "\tprod\t"))
        prod_probe = "ingot probe " + suffix.replace(" test ", " prod ")
        issue(dict(grant, environment="prod", approver="operator"))
        assert ssh(prod_probe).returncode != 0
        issue(dict(grant, environment="prod"))
        assert ssh(prod_probe).stdout.strip() == b"missing"
        assert ssh("ingot probe " + suffix).returncode != 0
        inventory.write_text(test_inventory)
        issue(grant)
        assert ssh("ingot receive " + suffix, b"partial upload").returncode != 0
        assert ssh("ingot probe " + suffix).stdout.strip() == b"missing"
        cwd = Path.cwd()
        os.chdir(work)
        try:
            report = {}
            assert deploy(e, report) == "pending-external"
            rid, plan = report["record"], report["plan"]
            assert ssh("ingot probe " + suffix).stdout.strip() == b"stored"
            for invalid in (
                dict(plan="new"),
                dict(plan=plan, expiresUnix=1),
                dict(plan=plan, scope="update-iam"),
            ):
                issue({**grant, **invalid})
                try:
                    deploy(e, {})
                except Invalid:
                    pass
                else:
                    raise AssertionError("stale deployment authorization accepted")
            issue(dict(grant, plan=plan))
            folder = f.root / "releases" / rid
            shutil.copyfile(f.evidence(dict(record=rid)), ticket.with_suffix(".evidence.json"))
            # 在实际替换过程中断开客户端。服务端可能继续，也可能停在原计划。
            with subprocess.Popen(
                ssh_args("ingot apply " + suffix),
                stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            ) as channel:
                try:
                    until = time.monotonic() + 180
                    while time.monotonic() < until and channel.poll() is None:
                        pending = json.loads((f.root / "state/pending.json").read_text())
                        if pending["phase"] in ("replacing", "verifying"):
                            break
                        time.sleep(0.1)
                    else:
                        raise AssertionError("deployment did not reach the interruption point")
                finally:
                    channel.kill()
            for _ in range(90):
                query = ssh("ingot status fixture test")
                if query.returncode == 0:
                    view = json.loads(query.stdout.splitlines()[-1])["result"]
                    assert view["verified"] is None and view["operation"]["plan"] == plan
                    break
                time.sleep(1)
            else:
                raise AssertionError("interrupted deployment did not release instance lock")
            assert deploy(e, {}) == "pending-acceptance"
            accepted = json.loads((folder / "acceptance.example.json").read_text())
            write(
                ticket.with_suffix(".acceptance.json"),
                dict(accepted, operator="fixture", reference="synthetic-business"),
            )
            assert deploy(e, {}) == "verified"
            status = {}
            assert (
                deploy(dict(e, INGOT_DEPLOY_ACTION="status"), status) == "observed"
                and status["verified"] == rid
                and status["verifiedArtifact"] == digest
                and set(status["services"]) == set(smoke.NAMES)
                and all(
                    row == {"status": "running", "health": "healthy"} for row in status["services"].values()
                )
            )
            print(
                "PASS pinned SSH, wrong host key, missing grant, interrupted upload, scoped approval, "
                "PROD review, lost SSH during replacement, D08/D09 pending, same-record resume and verified status",
                rid,
                digest,
                flush=True,
            )
        finally:
            os.chdir(cwd)
    finally:
        subprocess.run(["docker", "rm", "-f", server], capture_output=True)
        f.close()


if __name__ == "__main__":
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("config", type=Path)
    args.add_argument("linux_sshd_docker_image")
    a = args.parse_args()
    os.umask(0o077)
    with tempfile.TemporaryDirectory() as temp:
        exercise(Path(temp).resolve(), a.config.resolve(), a.linux_sshd_docker_image)
