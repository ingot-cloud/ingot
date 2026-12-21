"""仅对 V3-HOST 已完成的本机双专池记录试算两套候选值，不签发验收结论。"""

import argparse
import gzip
import hashlib
import json
from collections import Counter
from pathlib import Path
from statistics import median

from assess_pilot import audit
from direct_campaign import matrix, supplemental
from direct_slo import (
    BUSINESS,
    CLOCKS,
    LIMITS,
    MS,
    exceeds,
    paired,
    percentile,
    require,
)

SERIES = {
    "hot": ("hot", False, "hotpair"),
    "low": ("low", False, "lowpair"),
    "hotlinkagain": ("hot", True, "hotlinkagainpair"),
    "lowlinkagain": ("low", True, "lowlinkagainretrypair"),
}


def review(rows, cache, linked, repeat):
    plan = supplemental(linked)[repeat - 1] if repeat else matrix(linked)
    require(len(rows) == len(plan), "缺少原始窗口")
    for i, (row, spec) in enumerate(zip(rows, plan, strict=True)):
        require(
            row.get("iamFile") is True and row.get("authFile") is True, "仅限双专池记录"
        )
        audit(i, spec, row, cache)
    checks = paired(plan, rows, confidence=False)["checks"]
    points = []
    unstable = set()
    for c in checks:
        if any(v["band"] == "unstable" for v in c["stability"].values()):
            unstable.add(c["index"])
        for side in c["baselines"]:
            for j, endpoint in enumerate(BUSINESS):
                for clock, col in CLOCKS.items():
                    b, p = (
                        percentile([s[col] for s in rows[k]["observations"][j::2]])
                        for k in (side, c["index"])
                    )
                    points.append((c["index"], side, endpoint + "." + clock, b, p))

    result = {
        "windows": len(rows),
        "pressure": len(checks),
        "peakNs": {
            key: {
                "baseline": max(b for *_, k, b, p in points if k == key),
                "pressure": max(p for *_, k, b, p in points if k == key),
                "increase": max(p - b for *_, k, b, p in points if k == key),
            }
            for key in sorted({pt[2] for pt in points})
        },
        "comparisons": len(points),
        "unstable": sorted(unstable),
    }
    for name, limits in {"original": None, **LIMITS}.items():
        over = [
            (i, side, key, b, p)
            for i, side, key, b, p in points
            if (exceeds(b, p, limits) if limits else 10 * (p - b) > b)
        ]
        windows = {i for i, *_ in over}
        result[name] = {
            "excess": len(over),
            "windows": sorted(windows),
            "stableWithExcess": len(windows - unstable),
            "byMetric": dict(Counter(pt[2] for pt in over)),
            "overAbsoluteCap": sum(max(b, p) > limits[0] * MS for *_, b, p in points)
            if limits
            else None,
        }
    return result, points


def totals(rows, points):
    """主矩阵和独立补测分开累计，不拼窗。"""
    return {
        "windows": sum(r["windows"] for r in rows),
        "pressure": sum(r["pressure"] for r in rows),
        "comparisons": sum(r["comparisons"] for r in rows),
        "unstable": sum(len(r["unstable"]) for r in rows),
        "byMetricNs": {
            key: {
                "baselineMedian": median(b for *_, k, b, _p in points if k == key),
                "pressureMedian": median(p for *_, k, _b, p in points if k == key),
                "pressureMax": max(p for *_, k, _b, p in points if k == key),
                "increaseP95": percentile(
                    [p - b for *_, k, b, p in points if k == key]
                ),
                "increaseMax": max(p - b for *_, k, b, p in points if k == key),
            }
            for key in sorted({pt[2] for pt in points})
        },
        **{
            key: {
                "excess": sum(r[key]["excess"] for r in rows),
                "windowsWithExcess": sum(len(r[key]["windows"]) for r in rows),
                "stableWithExcess": sum(r[key]["stableWithExcess"] for r in rows),
            }
            for key in ("original", *LIMITS)
        },
    }


def run(root):
    hashes = {
        parts[1]: parts[0]
        for parts in (
            line.split() for line in (root / "SHA256SUMS").read_text().splitlines()
        )
    }

    def verified(name):
        data = (root / name).read_bytes()
        require(hashlib.sha256(data).hexdigest() == hashes[name], "源材料摘要不符")
        return data

    summary = json.loads(verified("summary.json"))
    groups = {}
    main_points, supplemental_points = [], []
    for base, (cache, linked, prefix) in SERIES.items():
        for repeat in (None, 1, 2):
            tag = prefix + str(repeat) if repeat else base
            raw = gzip.decompress(verified(tag + ".jsonl.gz"))
            result, points = review(
                [json.loads(line) for line in raw.splitlines()], cache, linked, repeat
            )
            prior = summary[tag]
            require(
                prior["complete"]
                and not prior["errors"]
                and prior["cache"] == cache
                and prior["linked"] is linked
                and prior["repeat"] == repeat
                and prior["excess"] == result["original"]["excess"]
                and prior["windowsWithExcess"] == len(result["original"]["windows"]),
                "原判定不符",
            )
            groups[tag] = result
            (supplemental_points if repeat else main_points).extend(points)
    return {
        "scope": "proposal-only",
        "source": "enhanced-local",
        "limits": {
            name: {"capMs": cap, "ratePct": rate, "floorMs": floor}
            for name, (cap, rate, floor) in LIMITS.items()
        },
        "summarySha256": hashes["summary.json"],
        "main": totals([groups[tag] for tag in SERIES], main_points),
        "supplemental": totals(
            [r for tag, r in groups.items() if tag not in SERIES], supplemental_points
        ),
        "groups": groups,
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    print(json.dumps(run(parser.parse_args().archive), indent=2, ensure_ascii=False))
