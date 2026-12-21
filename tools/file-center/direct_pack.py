"""直连 B 分组复核。只导出脱敏复核结果，不把该组结果提升为 P3 结论。"""

import argparse
import hashlib
import json
import math
import re
from pathlib import Path

from direct_campaign import CACHES, VERSION, matrix, stability, supplemental
from direct_counts import cold, verify_requests, verify_totals
from direct_isolation import verify
from direct_slo import baselines, paired, require


def validate_window(spec, row, cache, pages):
    require(
        row.get("iamFile", False) is False and row.get("authFile", False) is False,
        "诊断专池不能作为共享版证据",
    )
    start, end = row["window"]
    require(
        math.isclose(end - start, spec.seconds, abs_tol=0.00001)
        and (row["scenario"], row["linked"]) == (spec.mode, spec.linked)
        and row["linked"] is spec.linked
        and not row["errors"]
        and row["stoppedEarly"] is False,
        "窗口、场景或健康性不符",
    )
    slots = row["verifiedBySlot"]
    if spec.mode in ("warm", "pair", "large", "mix"):
        require(
            len(slots) == 5
            and all(type(n) is int and n >= 1 for n in slots)
            and row["bytesPerFile"] == 64 * 1024**2
            and row["speedMiBps"] == 8
            and row["staggered"] is True
            and row["streamSamples"]["5"] > 0
            and 39 <= row["downloadMiBps"] <= 41,
            "五路下载或稳态带宽不符",
        )
    else:
        require(slots == [] and not row["downloadMiBps"], "额外下载")
    counts = spec.counts(sum(slots))
    require(
        row["results"] == {k: ({"200": v} if v else {}) for k, v in counts.items()},
        "负载有缺失、额外调用或拒绝",
    )
    verify_totals(row["metrics"], counts, "warm" if spec.mode == "warm" else cache)
    verify_requests(row["requests"], counts, pages)


def descriptor(manifest, cache):
    deployment = manifest["deployment"]
    require(
        deployment in ("standard", "enhanced")
        and manifest["version"] == VERSION
        and manifest["cacheMiB"] == CACHES[cache]
        and manifest["cache"] == cache
        and manifest["protocol"] == "HTTP/1.1"
        and manifest["storage"] == "MINIO"
        and manifest["context"] is False
        and type(manifest["linked"]) is bool,
        "版本、协议、开关或存储错误",
    )
    hashes = manifest["sha256"]
    require(
        set(hashes)
        == {"artifacts", "budget", "config", "fixtures", "identity", "policy", "load", "background"}
        and all(re.fullmatch("[a-f0-9]{64}", s) for s in hashes.values()),
        "缺少冻结指纹",
    )
    pages = manifest["pages"]
    require(
        len(pages) == len(set(pages)) == 4 and all(re.fullmatch("[a-f0-9]{64}", s) for s in pages),
        "缺少四页可见集摘要",
    )
    return hashlib.sha256(json.dumps(manifest, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def group(directory, cache, linked):
    manifest = json.loads((directory / "manifest.json").read_text())
    frozen = descriptor(manifest, cache)
    require(manifest["linked"] is linked, "联动与固定引用组不能合并")
    cold(json.loads((directory / "cold.json").read_text()))
    before, after = [json.loads((directory / f"{part}.json").read_text()) for part in ("before", "after")]
    require(before["topology"] == manifest["topology"] == after["topology"], "CPU 分区与冻结清单不符")
    samples = [json.loads(line) for line in (directory / "baseline.jsonl").read_text().splitlines()]
    base = baselines(samples, deployment=manifest["deployment"])
    windows = []
    for spec, sample in zip(stability(linked), samples):
        require(sample["fingerprint"] == frozen, "基线与压力制品不一致")
        validate_window(spec, sample, cache, manifest["pages"])
        windows.append({k: sample[k] for k in ("window", "affinity", "profile")})
    summaries = {}
    for label, plan in (
        ("main", matrix(linked)),
        ("pair1", supplemental(linked)[0]),
        ("pair2", supplemental(linked)[1]),
    ):
        with (directory / (label + ".jsonl")).open() as stream:
            timings = []
            for i, line in enumerate(stream):
                row = json.loads(line)
                require(
                    i < len(plan) and row["fingerprint"] == frozen and row["seq"] == i, "制品漂移或窗口错序"
                )
                validate_window(plan[i], row, cache, manifest["pages"])
                windows.append({k: row[k] for k in ("window", "affinity", "profile")})
                timings.append({k: row[k] for k in ("seq", "seconds", "rate", "observations")})
            summaries[label] = paired(plan, timings, deployment=manifest["deployment"])
    verify(before, after, windows, manifest["deployment"])
    return {"fingerprint": frozen, "checks": summaries, "baseline": base}


def pack(root, linked):
    reports = {}
    previous = None
    for cache in CACHES:
        folder = root / cache
        current = json.loads((folder / "manifest.json").read_text())
        common = {k: v for k, v in current.items() if k not in ("cache", "cacheMiB")}
        require(previous is None or previous == common, "两种缓存预算之外的冻结输入不一致")
        previous = common
        reports[cache] = group(folder, cache, linked)
    hot = json.loads((root / "hot/after.json").read_text())
    low = json.loads((root / "low/before.json").read_text())
    require(hot["time"] <= low["time"], "缓存组时序错误")
    for key, node in hot["services"].items():
        require(
            (node["instance"] != low["services"][key]["instance"]) == (key == "file"),
            "更换缓存档时只能重启 File",
        )
    return {"version": VERSION, "scope": "V3-timing-and-counts-only", "linked": linked, "reports": reports}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    parser.add_argument("target", type=Path)
    parser.add_argument("--linked", action="store_true")
    args = parser.parse_args()
    output = pack(args.root, args.linked)
    with args.target.open("x") as stream:
        print(json.dumps(output, separators=(",", ":")), file=stream)
    if not all(
        r["baseline"]["stable"] and c["timingPassed"]
        for r in output["reports"].values()
        for c in r["checks"].values()
    ):
        raise SystemExit(1)
