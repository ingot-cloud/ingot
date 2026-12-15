"""供独立离线准备使用。常规环境由 Setup 统一管理，禁止覆盖托管密钥。只写仓库外全新私有目录。"""
import argparse
import base64
import json
import os
from pathlib import Path
import re
import secrets

LENGTHS = {"AES256GCM": 32, "SM4GCM": 16}
ROOT = Path(__file__).resolve().parents[1]


def material(size):
    return base64.b64encode(secrets.token_bytes(size)).decode("ascii")


def prepare(directory, scope, suite, version="d1", previous=None):
    directory = Path(directory)
    if not directory.is_absolute() or directory.resolve().is_relative_to(ROOT):
        raise ValueError("请指定仓库外新建的绝对路径")
    if not re.fullmatch(r"(dev|test|prod):[A-Za-z0-9_-][A-Za-z0-9._-]{0,63}", scope):
        raise ValueError("请使用 环境:实例 标识")
    if suite not in LENGTHS or not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", version):
        raise ValueError("套件或版本不合法")
    rings = {}
    for domain in ("iam", "member"):
        if previous is None:
            ring = dict(domain=domain, scope=scope, indexId="i1", indexKey=material(32), active=version, keys={})
        else:
            source = Path(previous) / (domain + ".json")
            if not source.is_absolute() or source.is_symlink() or source.stat().st_mode & 0o077:
                raise ValueError("原密钥文件必须为私有文件")
            ring = json.loads(source.read_bytes())
            if (ring["domain"] != domain or ring["scope"] != scope or version in ring["keys"]
                    or ring["active"] not in ring["keys"] or len(ring["keys"]) >= 128):
                raise ValueError("原密钥归属、版本或容量不匹配")
        ring["keys"][version] = dict(suite=suite, key=material(LENGTHS[suite]))
        rings[domain] = ring
    directory.mkdir(mode=0o700)
    for domain, ring in rings.items():
        fd = os.open(directory / (domain + ".json"), os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "w") as output:
            json.dump(ring, output)
            output.flush()
            os.fsync(fd)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--directory", required=True)
    parser.add_argument("--scope", required=True)
    parser.add_argument("--suite", choices=tuple(LENGTHS), required=True)
    parser.add_argument("--version", default="d1")
    parser.add_argument("--previous", help="预装轮换版本，保留原活动版本、历史材料及索引密钥")
    try:
        prepare(**vars(parser.parse_args()))
    except (KeyError, ValueError, TypeError, OSError):
        parser.error("创建失败，请检查新目录、权限、环境、版本与原密钥环。禁止覆盖或使用不完整目录。")
