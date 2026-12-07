#!/usr/bin/env python3
"""用真实 Docker 验证包内引导。仅模拟首次 inspect 未找到，保留机器已有镜像。"""
import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import subprocess
import tarfile
import tempfile


def exercise(archive, trusted, work):
    with archive.open("rb") as stream:
        assert hashlib.file_digest(stream, "sha256").hexdigest() == trusted
    unpack = work / "release"
    unpack.mkdir()
    with tarfile.open(archive, "r|gz") as package:
        for member in package:
            path = PurePosixPath(member.name)
            assert member.isfile() and not path.is_absolute() and ".." not in path.parts
            target = unpack / path
            target.parent.mkdir(parents=True, exist_ok=True)
            with target.open("xb") as dest:
                shutil.copyfileobj(package.extractfile(member), dest)
            target.chmod(0o700 if target.suffix == ".sh" else 0o600)
    root, = unpack.iterdir()
    manifest = json.loads((root / "manifest.json").read_text())
    offline = manifest["transport"] == "offline"
    if not offline:
        assert all(row["repoDigest"].startswith(("127.0.0.1:", "localhost:")) for row in manifest["tools"])
    bin_dir = work / "bin"
    bin_dir.mkdir()
    shim = bin_dir / "docker"
    shim.write_text("""#!/bin/sh
if [ "$1 $2" = 'image inspect' ] && [ ! -e "$P3_FIRST" ]; then
    touch "$P3_FIRST"
    exit 1
fi
echo "$1" >> "$P3_CALLS"
exec "$P3_REAL_DOCKER" "$@"
""")
    shim.chmod(0o700)
    seen, calls = work / "seen", work / "calls"
    env = os.environ.copy()
    env.update(P3_REAL_DOCKER=shutil.which("docker"), P3_FIRST=str(seen), P3_CALLS=str(calls))
    env["PATH"] = os.pathsep.join([str(bin_dir), *dict.fromkeys(os.get_exec_path(env))])

    def run(action, ok):
        args = ["bash", "deploy.sh", action]
        if manifest.get("phase") in ("P4", "P5"):
            args += ["--install-dir", str(work / "new-instance")]
        result = subprocess.run(args, cwd=root, env=env, capture_output=True, text=True)
        if (result.returncode == 0) != ok:
            raise AssertionError(result.stderr[-500:])

    run("check", False)
    before = calls.read_text().splitlines() if calls.exists() else []
    assert set(before) <= {"info"}
    seen.unlink()
    run("prepare-tools", True)
    ops = calls.read_text().splitlines()
    assert ("load" in ops) == offline and ("pull" in ops) != offline and "run" in ops
    run("check", manifest.get("phase") not in ("P4", "P5"))  # P4 独立 check 还需匹配的配置输入。
    calls.unlink()
    with (root / "README.md").open("a") as doc:
        doc.write("fixture change")
    run("prepare-tools", False)
    assert not calls.exists()
    print("PASS bootstrap", manifest["transport"], "check / prepare / damaged payload")


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("archive", type=Path)
    p.add_argument("trusted_sha256")
    a = p.parse_args()
    with tempfile.TemporaryDirectory(prefix="ingot-bootstrap-") as temp:
        exercise(a.archive.resolve(), a.trusted_sha256, Path(temp).resolve())
