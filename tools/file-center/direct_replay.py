"""从本机双专池的压缩记录复算时延、计数、启动交接和 CPU，不出具正式环境结论。"""

import argparse
import gzip
import json
import re
from pathlib import Path
from statistics import median

from assess_pilot import assess
from direct_cold import CROSS_IAM
from direct_counts import cold
from direct_cpu import report as thread_report
from direct_gates import check_auth_split
from direct_host import report as host_report
from direct_slo import require


def totals(rows, result):
    checks = [] if result.get("baseline") else result.get("checks", [])
    comparisons = [
        (check["index"], baseline, key, value)
        for check in checks
        for baseline, side in zip(check["baselines"], check["sides"], strict=True)
        for key, value in side.items()
    ]
    out = {
        "scope": "diagnostic-only",
        "complete": result["complete"],
        "errors": result["errors"],
        "timingPassed": result.get("timingPassed", False),
        "windows": len(rows),
        "businessSamples": sum(len(r["observations"]) for r in rows),
        "fileSamples": sum(
            sum(1 for outcome in r["outcomes"] if outcome[0] != "linked") for r in rows
        ),
        "linkedSamples": sum(
            sum(1 for outcome in r["outcomes"] if outcome[0] == "linked") for r in rows
        ),
        "verifiedDownloads": sum(sum(r["verifiedBySlot"]) for r in rows),
    }
    if result.get("baseline") and "stable" in result:
        spreads = [
            max(point["spreadPct"] for point in check["results"].values())
            for check in result["checks"]
        ]
        out.update(
            stable=result["stable"],
            baselineSpreads=spreads,
            unstablePairs=sum(s > 10 for s in spreads),
        )
    if comparisons:
        i, b, k, value = max(comparisons, key=lambda point: point[3]["growthPct"])
        stable = {
            c["index"]
            for c in checks
            if all(v["band"] != "unstable" for v in c["stability"].values())
        }
        excess = {i for i, _, _, point in comparisons if point["over"]}
        out.update(
            pressureWindows=len(checks),
            stablePressureWindows=len(stable),
            stableWithExcess=len(stable & excess),
            excessByMetric={
                key: sum(v["over"] for _, _, metric, v in comparisons if metric == key)
                for key in sorted({key for _, _, key, _ in comparisons})
            },
            unstablePairs=len(
                {
                    tuple(c["baselines"])
                    for c in checks
                    if any(
                        point["band"] == "unstable" for point in c["stability"].values()
                    )
                }
            ),
            windowsWithExcess=len(excess),
            comparisons=len(comparisons),
            excess=sum(point["over"] for _, _, _, point in comparisons),
            worst={
                "index": i,
                "baseline": b,
                "metric": k,
                "growthPct": value["growthPct"],
            },
        )
    return out


def by_scenario(rows, result, host):
    """压力窗按场景分组。两侧分别求差，再取中位数，不按请求数量加权。"""
    require(len(rows) == len(host), "宿主窗口数不符")
    groups = {}
    for check in result.get("checks", []):
        index = check["index"]
        groups.setdefault(rows[index]["scenario"], []).append(check)

    def metric(i, key):
        vm = host[i]["vm"]
        if key in ("instructions", "cpuNs"):
            return vm[key] / vm["elapsedNs"]
        return vm[key]

    output = {}
    for name, checks in groups.items():

        def difference(key, checks=checks):
            return median(
                metric(c["index"], key) - metric(base, key)
                for c in checks
                for base in c["baselines"]
            )

        points = [v for c in checks for side in c["sides"] for v in side.values()]
        output[name] = {
            "windows": len(checks),
            "comparisons": len(points),
            "excess": sum(p["over"] for p in points),
            "medianGrowthPct": median(v["growthPct"] for v in points),
            "maxGrowthPct": max(v["growthPct"] for v in points),
            "medianDeltaGips": difference("instructions"),
            "medianDeltaCpuSecondsPerSecond": difference("cpuNs"),
            "medianDeltaPPercentagePoints": difference("pCpuPct"),
            "medianDeltaIpc": difference("ipc"),
        }
    return output


def verify_cold(metrics):
    """单批原始增量与 direct_cold 使用同一映射，另外核对双专池。"""
    check_auth_split(metrics)
    require(
        all(type(metrics.get(k)) is int and metrics[k] == 0 for k in CROSS_IAM),
        "冷读跨 IAM 专池",
    )
    aliases = {"access": metrics["authorityTotal"], "bff": metrics["businessBff"]}
    require(
        all(
            k not in metrics or (type(metrics[k]) is int and metrics[k] == v)
            for k, v in aliases.items()
        ),
        "冷读计数别名不一致",
    )
    cold({**metrics, **aliases})


def replay(
    directory, tag, cache="hot", linked=False, full=False, repeat=None, baseline=False
):
    require(re.fullmatch("[a-z][a-z0-9-]*", tag), "无效组名")

    def load(suffix):
        path = directory / (tag + suffix)
        opener = gzip.open if path.suffix == ".gz" else open
        with opener(path, "rt", encoding="utf-8") as stream:
            return (
                list(map(json.loads, stream))
                if ".jsonl" in suffix
                else json.load(stream)
            )

    rows = load(".jsonl.gz")
    resources = load("-resources.json.gz")
    result = assess(
        rows,
        cache,
        linked,
        full=full,
        baseline=baseline,
        repeat=repeat,
        resources=resources,
        gates=True,
        iam_file=True,
        auth_file=True,
    )
    require(
        json.loads(json.dumps(result)) == load("-report.json.gz"),
        "时延或计数报告不一致",
    )
    if not result["errors"]:
        threads = thread_report(
            rows,
            resources,
            startup=load("-ready.jsonl.gz") if not (baseline or repeat) else None,
            boundaries=load("-ready-stats.jsonl.gz")
            if not (baseline or repeat)
            else None,
            cache=cache,
            linked=linked,
        )
        require(threads == load("-cpu.json.gz"), "线程累计值不符")
    if (directory / (tag + "-cold.jsonl")).exists():
        calls = load("-cold.jsonl")
        require(
            [c["kind"] for c in calls]
            == ["directory", "public", "download", 0, 1, 2, 3, 0],
            "冷读记录顺序不一致",
        )
        for row in calls[4:7]:
            verify_cold(row["metrics"])
    samples = (
        load("-set.jsonl.gz")
        if (directory / (tag + "-set.jsonl.gz")).exists()
        else None
    )
    raw = load("-host.jsonl.gz")
    rejection = directory / (tag + "-host-rejection.json")
    if rejection.is_file():
        require(not (directory / (tag + "-host.json")).exists(), "拒绝与宿主汇总并存")
        verify_rejection(rows, raw, samples, load("-host-rejection.json"))
        return {
            **totals(rows, result),
            "hostValid": False,
            "hostRejection": load("-host-rejection.json")["error"],
        }
    vm = host_report(rows, raw, samples)
    require(vm == load("-host.json"), "宿主汇总不符")
    return {
        **totals(rows, result),
        "hostValid": True,
        "scenarios": {} if baseline else by_scenario(rows, result, vm),
    }


def verify_rejection(rows, raw, samples, rejected):
    """坏样本保留原件。拒绝也必须能独立复现，不能拿部分窗口重算。"""
    try:
        host_report(rows, raw, samples)
    except ValueError as exc:
        require(rejected == {"error": str(exc)}, "宿主拒绝原因不一致")
        return
    raise ValueError("未复现宿主拒绝")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("tag")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--stability", action="store_true")
    mode.add_argument("--matrix", action="store_true")
    mode.add_argument("--supplemental", type=int, choices=(1, 2))
    parser.add_argument("--linked", action="store_true")
    parser.add_argument("--cache", choices=("hot", "low"), default="hot")
    args = parser.parse_args()
    result = replay(
        args.directory,
        args.tag,
        args.cache,
        args.linked,
        args.matrix,
        args.supplemental,
        args.stability,
    )
    print(json.dumps(result, indent=2))
    raise SystemExit(
        0 if result.get("stable", result["timingPassed"]) and result["hostValid"] else 1
    )
