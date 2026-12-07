"""CI 作业间以发布结果和独立凭据核验制品，在受控文件存储原子归档。"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sys
import tarfile
import tempfile


class Invalid(ValueError):
    pass


def require(ok, message):
    if not ok:
        raise Invalid(message)


def segment(s):
    require(isinstance(s, str) and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,127}", s), "制品标识无效")
    return s


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def write(path, doc):
    path.write_text(json.dumps(doc, sort_keys=True, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def plain(path):
    require(path.is_file() and not path.is_symlink(), "缺少普通文件 " + path.name)
    return path


def manifest(archive):
    # 流读清单，归档内容不会写入文件系统。
    with tarfile.open(archive, "r|gz") as tar:
        for member in tar:
            if member.name == archive.name[:-7] + "/manifest.json":
                require(member.isfile() and member.size <= 32 * 1024 * 1024, "发布清单类型或大小异常")
                return json.load(tar.extractfile(member))
    raise Invalid("归档缺少发布清单")


def store_once(path, source):
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=path.parent) as tmp:
        candidate = Path(tmp) / "proof.json"
        write(candidate, source)
        try:
            os.link(candidate, path)
        except FileExistsError:
            require(read(plain(path)) == source, "同一作业已有不同的发布凭据")


def stage(result, dest, proofs, producer, env, kind, build_id, scope, actor, frontend):
    info = read(plain(result))
    name = Path(info["archive"]).name
    require(re.fullmatch(r"ingot-[A-Za-z0-9_.-]+\.tar\.gz", name), "非法归档名称")
    archive = plain(result.parent / name)
    require(archive.stat().st_size == info["size"] and sha(archive) == info["sha256"], "构建归档不完整")
    m = manifest(archive)
    require(
        m["environment"] == info["environment"] == env
        and m["kind"] == info["kind"] == kind
        and m["buildId"] == info["buildId"] == build_id
        and m["scope"] == scope
        and m.get("batch") == info.get("batch"),
        "归档与本次发布选择不符",
    )
    parts = [env, m["version"], build_id, m["platformId"], m["transport"], scope]
    parts += ["deliveries", m["customer"], m["batch"]] if kind == "delivery" else ["standard"]
    key = "/".join(segment(x) for x in parts)
    require(m["transport"] in ("online", "offline"), "未知交付方式")
    # 归档结果使用相对文件名，方便在另一 Runner 上读取，也避免交接构建机私有路径。
    info["archive"] = name
    dest.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=dest.parent) as tmp:
        tree = Path(tmp) / "handoff"
        tree.mkdir()
        try:
            os.link(archive, tree / name)
        except OSError:
            shutil.copyfile(archive, tree / name)
        write(tree / "result.json", info)
        release = dict(
            schema=1,
            producer=segment(producer),
            actor=actor,
            key=key,
            archive=name,
            size=info["size"],
            sha256=info["sha256"],
            resultSha256=sha(tree / "result.json"),
            buildId=build_id,
            environment=env,
            scope=scope,
            kind=kind,
            transport=m["transport"],
            platform=m["platformId"],
            commit=m["commit"],
            createdAt=m["createdAt"],
            services={s["service"]: s["version"] for s in m["services"]},
            frontend=frontend,
            applicationSha256=m.get("applicationSha256"),
            batch=m.get("batch"),
        )
        write(tree / "release.json", release)
        store_once(proofs / env / (producer + ".json"), release)
        require(not dest.exists(), "交接目录已存在")
        tree.rename(dest)
    return release


def verified(folder, proof):
    r = read(plain(folder / "release.json"))
    require(r == proof, "发布记录与独立凭据不符")
    require(
        isinstance(r["archive"], str)
        and Path(r["archive"]).name == r["archive"]
        and r["archive"].endswith(".tar.gz"),
        "归档文件名无效",
    )
    archive = plain(folder / r["archive"])
    require(sha(plain(folder / "result.json")) == r["resultSha256"], "结果清单不匹配")
    require(archive.stat().st_size == r["size"] and sha(archive) == r["sha256"], "归档长度或摘要不符")
    return archive


def publish(folder, proofs, store, env, pipeline):
    msg = read(plain(folder / "release.json"))
    producer = segment(msg["producer"])
    require(re.fullmatch(re.escape(pipeline) + r"-[0-9]+", producer), "来源作业不属于本次流水线")
    proof = read(plain(proofs / env / (producer + ".json")))
    require(proof["environment"] == env, "来源环境不符")
    source = verified(folder, proof)
    dest = store.joinpath(*(segment(x) for x in proof["key"].split("/")))
    dest.parent.mkdir(parents=True, exist_ok=True)
    # 同一逻辑标识不同内容一律保留原件。临时目录与目标位于同一文件系统。
    with tempfile.TemporaryDirectory(dir=dest.parent) as tmp:
        tree = Path(tmp) / "release"
        if not dest.exists():
            tree.mkdir()
            for f in (source, folder / "result.json", folder / "release.json"):
                shutil.copyfile(f, tree / f.name)
            verified(tree, proof)
            try:
                tree.rename(dest)
            except OSError:
                if not dest.is_dir():
                    raise
        verified(dest, proof)
    return proof


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("transfer", type=Path)
    p.add_argument("proofs", type=Path)
    p.add_argument("store", type=Path)
    p.add_argument("environment", choices=("test", "prod"))
    p.add_argument("pipeline", help="ci-项目ID-流水线ID")
    a = p.parse_args()
    r = publish(a.transfer, a.proofs, a.store, a.environment, a.pipeline)
    print(
        json.dumps(
            dict(
                status="archived", producer=r["producer"], key=r["key"], sha256=r["sha256"], size=r["size"]
            )
        )
    )


if __name__ == "__main__":
    os.umask(0o077)
    try:
        main()
    except (OSError, ValueError, KeyError, tarfile.TarError) as exc:
        sys.exit(str(exc) if isinstance(exc, Invalid) else "无法按发布凭据核验或归档，请保留原作业制品并检查存储")
