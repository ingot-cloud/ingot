#!/usr/bin/env python3
"""按独立 SHA-256 检查实际交付归档；可用合成凭据验证受保护交付。"""
import argparse
import hashlib
import io
import json
from pathlib import Path, PurePosixPath
import subprocess
import tarfile
import tempfile


def checksum(stream):
    h = hashlib.sha256()
    while chunk := stream.read(1024 * 1024):
        h.update(chunk)
    return h.hexdigest()


def local_tool(row):
    """用本机不可变 ID 运行工具，交接口令前独立核对导出配置。"""
    expected = row["imageId"]
    local_id = expected
    if subprocess.run(["docker", "image", "inspect", expected], capture_output=True).returncode:
        ref = row.get("repoDigest") or row["reference"]
        local_id = subprocess.check_output(["docker", "image", "inspect", "--format", "{{.Id}}", ref], text=True).strip()
    with tempfile.TemporaryFile() as saved:
        subprocess.run(["docker", "image", "save", local_id], stdout=saved, check=True)
        saved.seek(0)
        with tarfile.open(fileobj=saved) as archive:
            image, = json.load(archive.extractfile("manifest.json"))
            if "sha256:" + checksum(archive.extractfile(image["Config"])) != expected:
                raise ValueError("本机工具配置摘要与交付包不符")
    return local_id


def verify(args):
    with args.archive.open("rb") as stream:
        assert checksum(stream) == args.sha256
    index, data = {}, {}
    stem = args.archive.name.removesuffix(".tar.gz")
    with tarfile.open(args.archive, "r|gz") as archive:
        for entry in archive:
            path = PurePosixPath(entry.name)
            assert path.parts[0] == stem and entry.isfile() and ".." not in path.parts
            name = "/".join(path.parts[1:])
            assert "field-keys" not in path.parts
            assert name not in index
            stream = archive.extractfile(entry)
            if name.startswith("references/") or name in {"manifest.json", "tools.tsv", "release.tsv", "SHA256SUMS", "provenance/application-manifest.json",
                        "provenance/application-SHA256SUMS", "services/file-topology.example.json",
                        "databases/init/sequence.json", "protected/environment.tar.age", "nacos/requirements.json", "frontend/web.json"}:
                data[name] = stream.read()
                digest = hashlib.sha256(data[name]).hexdigest()
            else:
                digest = checksum(stream)
            index[name] = dict(size=entry.size, sha256=digest)
    assert json.loads(args.archive.with_name("result.json").read_text())["files"] == index
    del index["SHA256SUMS"]
    assert data["SHA256SUMS"].decode() == "".join(f"{item['sha256']}  {n}\n" for n, item in sorted(index.items()))
    del index["manifest.json"]
    m = json.loads(data["manifest.json"])
    assert index == m["files"]
    services = [row["service"] for row in m["services"]]
    assert services == sorted(set(services))
    assert bool([n for n in index if n.startswith("databases/init/")]) == (m["scope"] == "full")
    all_services = {"auth", "bff", "file", "gateway", "iam", "member", "security"}
    mode = m.get("auditMode", "LOCAL")
    assert mode in ("LOCAL", "OFF", "CENTRAL")
    if mode == "CENTRAL":
        all_services.add("audit")
    assert set(services) <= all_services
    assert (set(services) == all_services) == (m["scope"] == "full")
    if services:
        requirements = json.loads(data["nacos/requirements.json"])
        assert requirements.get("auditMode", "LOCAL") == mode
        assert ("auditDatasource" in requirements) == ("audit" in services)
        imports = requirements["imports"]
        assert set(imports) == set(services)
        if "file" in services:
            assert "in-service-file.yml" in imports["file"]
    if m["scope"] == "full":
        assert len({n for names in imports.values() for n in names}) == 14
        assert "databases/init/sequence.json" in index
        topology = json.loads(data["services/file-topology.example.json"])
        assert set(topology["images"]) == set(topology["pools"]) == all_services
        assert set(json.loads(data["databases/init/sequence.json"])["databases"]) == all_services - {"bff", "gateway"}
        for name in all_services - {"bff", "gateway"}:
            assert f"databases/init/{name}.sql" in index
            assert f"databases/contracts/{name}.json" in index
    for name in ("services/run-audit.sh", "services/runtime-templates/audit.env.template", "databases/contracts/audit.json"):
        assert (name in index) == ("audit" in services)
    assert ("databases/init/audit.sql" in index) == (m["scope"] == "full" and mode == "CENTRAL")
    if "file" in services:
        assert "databases/contracts/file.json" in index
        for name in ("run-file.sh", "runtime-templates/file.env.template", "file_pool.py",
                     "file_topology.py", "file-topology.example.json", "FILE-CENTER.md"):
            assert f"services/{name}" in index
    if "frontend/web.json" in data:
        web = json.loads(data["frontend/web.json"])
        prefix = "frontend/nginx/"
        nginx = {n[len(prefix):]: v["sha256"] for n, v in index.items() if n.startswith(prefix)}
        tree = "".join(f"{name}\0{digest}\n" for name, digest in sorted(nginx.items()))
        assert hashlib.sha256(tree.encode()).hexdigest() == web["nginx"]
        entry = {"file-entry.js", "file.h1.conf"}
        tools = {"tools/render_file_pool.py", "tools/site_profile.py"}
        if entry.intersection(nginx) or tools.intersection(nginx):
            assert entry.union({"file.locations.conf", "file.private.conf.template", "edge.inc"}) <= nginx.keys()
        if tools.intersection(nginx):
            assert tools <= nginx.keys()
    image_rows = m["services"] + m["tools"]
    if services:
        assert {t["platform"] for t in m["tools"]} == {s["platform"] for s in m["services"]}
    else:
        # 只含中间件或前端的包不带服务，工具镜像只有目标平台一种。
        assert m["scope"] == "components" and len(m["tools"]) == 1
        assert any(c["state"] == "included" for c in m["components"].values())
    tsv = ["\t".join([t["platform"],t["imageId"],t.get("repoDigest") or t["reference"],
                      t.get("file","-"),t.get("sha256","-")]) for t in m["tools"]]
    assert data["tools.tsv"].decode().splitlines() == tsv
    def release_tsv(manifest):
        mode = manifest["environmentMaterial"].get("mode", "external")
        return f"{manifest['environment']}\t{mode}\t{manifest['scope']}\n".encode()
    if "release.tsv" in index:
        assert data["release.tsv"] == release_tsv(m)
    if m["transport"] == "offline":
        assert all(index[r["file"]]["sha256"] == r["sha256"] for r in image_rows)
    else:
        assert all("@sha256:" in r["repoDigest"] and "file" not in r for r in image_rows)
        assert not any(n.endswith(".tar") for n in index)
        for row in image_rows:
            raw = data[row["manifest"]]
            assert row["repoDigest"].endswith("@sha256:" + hashlib.sha256(raw).hexdigest())
            assert json.loads(raw)["config"]["digest"] == row["imageId"]
    if m["kind"] == "delivery":
        assert args.application_sha256 and m["applicationSha256"] == args.application_sha256
        original = json.loads(data["provenance/application-manifest.json"])
        assert original["services"] == m["services"] and original["tools"] == m["tools"]
        assert original["commit"] == m["commit"] and original["buildId"] == m["buildId"]
        assert index["provenance/application-manifest.json"]["sha256"] == m["applicationManifestSha256"]
        for name, item in original["files"].items():
            if name == "release.tsv":
                assert hashlib.sha256(release_tsv(original)).hexdigest() == item["sha256"]
            elif name != "README.md":
                assert index[name] == item
    if args.credential:
        info = m["environmentMaterial"]
        cipher = data[info["file"]]
        assert hashlib.sha256(cipher).hexdigest() == info["sha256"]
        assert ("recipientFingerprint" in info) == (info["mode"] == "PUBLIC_KEY")
        decrypted = subprocess.run([args.helper, "decrypt", info["mode"], args.credential],
                                   input=cipher, stdout=subprocess.PIPE, check=True)
        if args.tool_decrypt:
            image = local_tool(next(t for t in m["tools"] if t["platform"] == args.tool_decrypt))
            container = subprocess.run(["docker","run","--rm","--pull=never","--read-only","--network","none","-i",
                "--entrypoint","ingot-age","-v",str(args.credential.resolve())+":/credential:ro",image,
                "decrypt",info["mode"],"/credential"], input=cipher, capture_output=True, check=True)
            assert container.stdout == decrypted.stdout
        imports = json.loads(data["nacos/requirements.json"])
        fields = sorted(set(services) & {"iam", "member"})
        assert info.get("fieldKeys", []) == fields
        assert not fields or all(t["versions"]["fieldKeys"] == 1 for t in m["tools"])
        required = {"compose.env", "runtime/common.env", *(f"field-keys/{s}.json" for s in fields)}
        for service in services:
            required.add(f"runtime/{service}.env")
            required.update(f"nacos/{imports['group']}/{item}" for item in imports["imports"][service])
        with tarfile.open(fileobj=io.BytesIO(decrypted.stdout)) as private:
            assert len(private.getnames()) == len(required) + 1
            for service in fields:
                entry = private.getmember(f"field-keys/{service}.json")
                assert entry.isfile() and entry.mode == 0o600
                assert json.load(private.extractfile(entry))["domain"] == service
            assert set(private.getnames()) == required | {"manifest.json"}
            record = json.load(private.extractfile("manifest.json"))
            assert record["applicationSha256"] == args.application_sha256 and record["services"] == services
            assert record["environment"] == m["environment"] and record["configVersion"] == info["configVersion"]
            assert record["customer"] == m["customer"] and record["batch"] == m["batch"]
            assert record["buildId"] == m["buildId"] and record["applicationVersion"] == m["version"] and record["instance"]
            assert record["files"] == {n: checksum(private.extractfile(n)) for n in required}
    print(f"PASS {m['kind']} {m['mode']} {m['scope']} {m['platformId']} {args.sha256}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("archive", type=Path)
    parser.add_argument("sha256")
    parser.add_argument("--application-sha256")
    parser.add_argument("--helper", default="ingot-age")
    parser.add_argument("--credential", type=Path)
    parser.add_argument("--tool-decrypt", choices=["linux/amd64","linux/arm64"])
    verify(parser.parse_args())
