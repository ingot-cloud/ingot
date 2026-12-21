"""从同一实验目录提取隔离证据，重新计算两组指纹。输出仍须复核后才能共享。"""
import hashlib
import json
import sys
from pathlib import Path

from accept_isolated import validate_resources
from db_waits import summarize


def fingerprints(root):
    # 只允许缓存预算变化。用同一组本地身份、目录和内容反算两份原始指纹。
    manifest = json.loads((root / "campaign.json").read_text())
    with (root / "synthetic.pdf").open("rb") as pdf:
        digest = hashlib.file_digest(pdf, "sha256").digest()
    fixture = ((root / "avatars.json").read_bytes() + digest + (root / "public.png").read_bytes()
               + (root / "public-path").read_bytes().strip() + (root / "directory.json").read_bytes()
               + (root / "tenant-client.json").read_bytes() + (root / "platform-client.json").read_bytes())
    return {name: hashlib.sha256(json.dumps(dict(manifest, cache=name, cacheMiB=budget),
                                             sort_keys=True).encode() + fixture).hexdigest()
            for name, budget in (("hot", 128), ("low", 1))}


def pack(root, destination):
    resources = {}
    output = {}
    for name, fingerprint in fingerprints(root).items():
        def read(suffix):
            return (root / (name + suffix)).read_text()

        group = {key: json.loads(read("-" + key + ".json")) for key in ("cold", "before", "after")}
        if group["cold"]["profile"]["fingerprint"] != fingerprint:
            raise ValueError("两组必须使用同一套身份、拓扑、目录和内容")
        resources[name] = group
        waits = list(map(json.loads, read("-waits.jsonl").splitlines()))
        for suffix in (".jsonl", "-repeat.jsonl"):
            lines = []
            for row in map(json.loads, read(suffix).splitlines()):
                if row["profile"] != group["cold"]["profile"]:
                    raise ValueError("窗口指纹与冷读不一致")
                row.pop("samples")
                row["dbWaits"] = summarize(waits, *row["window"])
                validate_resources(row)
                lines.append(json.dumps(row, separators=(",", ":"), allow_nan=False))
            output[name + suffix] = "\n".join(lines) + "\n"
    output["resources.json"] = json.dumps(resources, indent=2, allow_nan=False) + "\n"
    destination.mkdir(mode=0o700)
    for filename, content in output.items():
        (destination / filename).write_text(content)


if __name__ == "__main__":
    pack(Path(sys.argv[1]), Path(sys.argv[2]))
