"""核对已解包的发布清单与工具引导记录。"""
import hashlib
import json
from pathlib import Path
import subprocess
import sys

import yaml
import nacos_client


def verify(root):
    names = set()
    exact_files = set()
    for path in root.rglob("*"):
        name = path.relative_to(root).as_posix()
        if "field-keys" in path.relative_to(root).parts:
            raise ValueError("公开交付目录禁止包含字段密钥")
        if path.is_symlink() or not (path.is_file() or path.is_dir()) or name.casefold() in names:
            raise ValueError("文件名或类型错误")
        names.add(name.casefold())
        if path.is_file():
            exact_files.add(name)
    manifest = json.loads((root / "manifest.json").read_text())
    if exact_files != set(manifest["files"]) | {"SHA256SUMS", "manifest.json"}:
        raise ValueError("实际载荷与清单不符")
    if "release.tsv" in manifest["files"]:
        row = [
            manifest["environment"],
            manifest["environmentMaterial"].get("mode", "external"),
            manifest["scope"],
        ]
        if (root / "release.tsv").read_text() != "\t".join(row) + "\n":
            raise ValueError("环境引导信息不符")
    boot = (root / "tools.tsv").read_text().splitlines()
    expected = [
        "\t".join(
            (
                r["platform"],
                r["imageId"],
                r.get("repoDigest") or r["reference"],
                r.get("file", "-"),
                r.get("sha256", "-"),
            )
        )
        for r in manifest["tools"]
    ]
    if boot != expected:
        raise ValueError("工具记录不符")
    checks = {}
    for line in (root / "SHA256SUMS").read_text().splitlines():
        digest, name = line.split("  ", 1)
        if name in checks:
            raise ValueError("校验项重复")
        checks[name] = digest
    if set(checks) != set(manifest["files"]) | {"manifest.json"}:
        raise ValueError("校验项与发布清单不符")
    for name, item in manifest["files"].items():
        if checks.get(name) != item["sha256"] or (root / name).stat().st_size != item["size"]:
            raise ValueError("文件与清单不符")
    for file in root.rglob("*"):
        if file.is_symlink():
            raise ValueError("文件类型错误")
        if file.is_file() and file != root / "SHA256SUMS":
            with file.open("rb") as stream:
                if (
                    checks.pop(file.relative_to(root).as_posix(), "")
                    != hashlib.file_digest(stream, "sha256").hexdigest()
                ):
                    raise ValueError("文件摘要错误")
    if checks:
        raise ValueError("缺少文件")


if __name__ == "__main__":
    try:
        if sys.argv[1:] == ["versions"]:
            import instance, materials, maintenance, bcrypt, pymysql

            print(
                json.dumps(
                    dict(
                        targetProtocol=2,
                        fieldKeys=1,
                        bcrypt=bcrypt.__version__,
                        pymysql=pymysql.VERSION_STRING,
                        python=sys.version.split()[0],
                        yaml=yaml.__version__,
                        openssl=subprocess.check_output(["openssl", "version"], text=True).strip(),
                        mysql=subprocess.check_output(["mysql", "--version"], text=True).strip(),
                        age="filippo.io/age v1.2.1",
                        nacos="OpenAPI 3",
                    )
                )
            )
        else:
            verify(Path(sys.argv[1]))
    except Exception:
        sys.exit("部署工具核验失败，请核对清单及载荷")
