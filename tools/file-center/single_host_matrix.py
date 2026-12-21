"""按部署复核本机 B 组，保留每次失败。只核对采样和性能，不签发发布或权限结论。"""

import argparse
import gzip
import json
import re
from pathlib import Path

from assess_pilot import assess
from direct_counts import cold
from direct_prime import verify_pages
from direct_readiness import attribution, verify_launch
from direct_replay import totals, verify_cold
from direct_slo import LIMITS, require
from direct_telemetry import resources_by_window

PHASES = ("stable", "matrix", "pair1", "pair2")


def verify_cold_calls(rows, deployment):
    require(deployment in LIMITS, "无效部署")
    require(
        [r["kind"] for r in rows] == ["directory", "public", "download", 0, 1, 2, 3, 0],
        "冷读顺序错误",
    )
    for row in rows[4:7]:
        metrics = row["metrics"]
        if deployment == "enhanced":
            verify_cold(metrics)
        else:
            require("fileAccess" not in metrics, "不应有专池计数")
            aliases = {"access": metrics["authorityTotal"], "bff": metrics["businessBff"]}
            require(all(metrics.get(k, v) == v for k, v in aliases.items()), "冷读计数冲突")
            cold({**metrics, **aliases})


def evaluate(rows, resources, *, deployment, cache, linked, phase, ready=None, boundaries=None):
    require(phase in PHASES and deployment in LIMITS, "无效复测规格")
    split = deployment == "enhanced"
    if phase == "matrix":
        require(bool(rows and ready and boundaries), "缺失就绪记录")
        verify_launch(ready, rows[0], deployment=deployment, cache=cache, linked=linked)
        require(boundaries[-1] == resources["samples"][0], "准备与矩阵采样不连续")
        resources_by_window(ready, boundaries, resources["before"]["services"])
    else:
        require(ready is None and boundaries is None, "不应有额外准备窗")
    result = assess(
        rows,
        cache,
        linked,
        baseline=phase == "stable",
        full=phase == "matrix",
        repeat=int(phase[-1]) if phase.startswith("pair") else None,
        resources=resources,
        gates=True,
        iam_file=split,
        auth_file=split,
        deployment=deployment,
    )
    for row in rows:
        require(not attribution(row)["rejected"], "有定时请求被拒绝")
    return result


def brief(rows, result):
    out = totals(rows, result)
    if result.get("baseline") or not result.get("checks"):
        return out
    checks = result["checks"]
    points = [point for c in checks for side in c["sides"] for point in side.values()]
    out.update(
        alerts=sum(p["alert10"] for p in points),
        absoluteOver=sum(p["absoluteOver"] for p in points),
        overWindows=sum(any(p["over"] for s in c["sides"] for p in s.values()) for c in checks),
        maxDeltaMs=max(p["deltaMs"] for p in points),
        maxPressureMs=max(
            result["windows"][c["index"]][api][clock][0]
            for c in checks
            for api in ("members", "bootstrap")
            for clock in ("plan", "http")
        ),
    )
    return out


def consecutive(previous, current):
    require(previous["time"] < current["time"], "窗口复用或顺序颠倒")
    require(
        previous["topology"] == current["topology"]
        and {k: v["instance"] for k, v in previous["services"].items()}
        == {k: v["instance"] for k, v in current["services"].items()},
        "组间实例或 CPU 分区漂移",
    )


def replay(directory, deployment, cache, linked, *, detail=False):
    """一组固定四次采集，禁止复用低频数据或挑选基线。"""

    def load(name, *, lines=False):
        with gzip.open(directory / (name + ".gz"), "rt", encoding="utf-8") as stream:
            return list(map(json.loads, stream)) if lines else json.load(stream)

    verify_cold_calls(load("cold.jsonl", lines=True), deployment)
    verify_pages(load("pages.jsonl", lines=True), deployment, cache)
    manifest = load("placement.json")
    require(
        manifest["deployment"] == deployment and manifest["cache"] == cache,
        "部署或缓存档不符",
    )
    previous = None
    background = None
    reports = {}
    passed = True
    for phase in PHASES:
        rows = load(phase + ".jsonl", lines=True)
        resources = load(phase + "-resources.json")
        require(
            resources["jars"] == manifest["artifacts"]
            and all(re.fullmatch("[0-9a-f]{64}", h) for h in resources["jars"].values()),
            "服务制品变更",
        )
        if previous is not None:
            consecutive(previous, resources["before"])
            require(rows[0]["background"][0]["run"] == background, "固定背景变更")
        options = {}
        if phase == "matrix":
            options["ready"] = load("ready.jsonl", lines=True)
            options["boundaries"] = load("ready-stats.jsonl", lines=True)
        result = evaluate(
            rows, resources, deployment=deployment, cache=cache, linked=linked, phase=phase, **options
        )
        reports[phase] = result if detail else brief(rows, result)
        passed &= bool(
            result["complete"]
            and not result["errors"]
            and result.get("stable" if phase == "stable" else "timingPassed")
        )
        previous = resources["after"]
        background = rows[-1]["background"][-1]["run"]
    return {
        "scope": "local-performance-only",
        "deployment": deployment,
        "cache": cache,
        "linked": linked,
        "passed": passed,
        "reports": reports,
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--deployment", choices=tuple(LIMITS), required=True)
    parser.add_argument("--cache", choices=("hot", "low"), required=True)
    parser.add_argument("--linked", action="store_true")
    parser.add_argument("--detail", action="store_true")
    args = parser.parse_args()
    report = replay(args.directory, args.deployment, args.cache, args.linked, detail=args.detail)
    print(json.dumps(report, ensure_ascii=False, indent=2))
    raise SystemExit(0 if report["passed"] else 1)
