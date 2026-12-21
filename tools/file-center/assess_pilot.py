"""仅核对本机 B 探测的聚合增量与双侧时延。不能替代按请求关联的完整报告。"""

import argparse
import itertools
import json
import math
import re
from pathlib import Path

from direct_affinity import validate_partition
from direct_campaign import (
    diagnostic,
    direct_counts,
    matrix,
    single_host_sample,
    stability,
    supplemental,
)
from direct_cold import CROSS_IAM, http_routes
from direct_counts import KINDS, verify_storage
from direct_gates import check_auth_split, verify_gates, verify_iam_fixture
from direct_isolation import verify
from direct_slo import (
    LIMITS,
    baseline_ok,
    baselines,
    compare,
    ordered,
    paired,
    require,
    summary,
)
from direct_telemetry import resources_by_window


def verify_schedule(events, counts):
    """独立核对每个定时器的计划序号。联动 POST 计划比同序号的 GET 晚 95 ms。"""
    times = {k: {} for k in ("linked", "photos", "directory", "public")}
    for kind, index, started, done in events:
        require(
            kind in times
            and all(type(v) is int for v in (index, started, done))
            and 0 <= index < counts[kind]
            and index not in times[kind]
            and 0 <= started <= done,
            "计划序号或请求时序无效",
        )
        times[kind][index] = (started, done)
    for kind, samples in times.items():
        require(len(samples) == counts[kind], "定时器采样缺失 " + kind)
    if counts["linked"] and counts["photos"]:
        require(counts["linked"] == counts["photos"], "联动数量不匹配")
        for _, ready in times["linked"].values():
            require(ready <= 95_000, "列表未赶上头像计划")


def audit(i, spec, row, cache):
    observations = ordered(row, spec, i)
    require(row["scenario"] == spec.mode and row["linked"] is spec.linked, "探测顺序错误")
    if row.get("iamFile"):
        require(
            "receiverGates" in row
            and "serverMs" in row
            and all(type(row["counters"].get(k)) is int and row["counters"][k] == 0 for k in CROSS_IAM),
            "缺少双实例采样或 IAM 调用跨池",
        )
    if "receiverGates" in row:
        accepted = verify_gates(row["receiverGates"], row["counters"])
    require(not row["errors"], "有未成功的文件请求")
    slots = row["verifiedBySlot"]
    require(
        type(slots) is list and all(type(n) is int and n > 0 for n in slots),
        "下载份数错误",
    )
    expected = spec.counts(sum(slots))
    if row.get("iamFile"):
        verify_iam_fixture(accepted, expected)
    verify_schedule(row["timingUs"], expected)
    streams = row["streamSamples"]
    require(
        all(k in ("0", "1", "2", "3", "4", "5") and type(n) is int and n > 0 for k, n in streams.items())
        and sum(streams.values()) == spec.seconds,
        "下载并发采样不完整",
    )
    if slots:
        require(
            len(slots) == 5
            and row["staggered"] is True
            and row["bytesPerFile"] == 64 * 1024**2
            and row["speedMiBps"] == 8
            and 39 <= row["downloadMiBps"] <= 41
            and row["streamSamples"].get("5", 0) > 0,
            "下载未达到稳态要求",
        )
    else:
        require(row["downloadMiBps"] == 0 and streams == {"0": spec.seconds}, "基线存在下载")
    wanted = {
        k: ({"200": value} if value else {})
        for k, value in expected.items()
        if k not in ("members", "bootstrap")
    }
    require(row["results"] == wanted, "非 200、漏发或计数不一致")
    counts = direct_counts(*(expected[k] for k in KINDS))
    total = expected["members"] + expected["linked"] + expected["bootstrap"]
    required = {
        "members": expected["members"] + expected["linked"],
        "bootstrap": expected["bootstrap"],
        "authorityTotal": total + counts["access"],
        "businessBff": total,
        "businessGateway": total,
        "session": counts["session"],
        "batch": counts["batch"],
        "transfer": counts["transfer"],
        "control": expected["photos"],
        "directory": expected["directory"],
        "original": expected["download"],
        "gateway": 0,
    }
    for k, value in required.items():
        require(
            type(row["counters"][k]) is int and row["counters"][k] == value,
            "接收端计数不符 " + k,
        )
    if "serverMs" in row:
        if row.get("authFile"):
            check_auth_split(row["counters"])
            required.update(businessAccess=total, fileAccess=counts["access"])
        require(
            set(row["serverMs"]) == set(http_routes(False, row.get("authFile", False))),
            "服务端时间采样不完整",
        )
        for key, (calls, elapsed) in row["serverMs"].items():
            require(
                type(calls) is int
                and calls == required[key]
                and type(elapsed) in (int, float)
                and math.isfinite(elapsed)
                and (elapsed > 0 if calls else elapsed == 0),
                "服务端耗时与接收计数不符 " + key,
            )
    verify_storage(row["counters"], expected["photos"], "warm" if spec.mode == "warm" else cache)
    return summary(observations)


def recovery_checks(rows, confidence=True, *, deployment=None):
    """三个连续的等长基线。第二窗必须同时参加前、后两次比较。"""
    require(len(rows) == 3, "恢复检查需要三个连续基线")
    checks = []
    for i in (0, 1):
        results = compare(rows[i]["observations"], rows[i + 1]["observations"], 25, confidence, deployment=deployment)
        checks.append({"pair": [i, i + 1], "results": results})
    stable = baseline_ok(checks)
    return {"stable": stable, "checks": checks}


def check_resources(rows, resources):
    keys = {"affinity", "profile", "window", "background"}
    pinned = any(keys.intersection(row) for row in rows)
    require(pinned == (resources is not None), "分区诊断必须同时提供前后资源快照")
    if pinned:
        require(all(keys.issubset(row) for row in rows), "分区采样不完整")
        require({"before", "after"}.issubset(resources), "缺少分区资源快照")
        before, after = resources["before"], resources["after"]
        previous = None
        for row in rows:
            previous = validate_partition(row, before["topology"], previous)
        verify(before, after, rows, before["deployment"])
        if "samples" in resources:
            return resources_by_window(rows, resources["samples"], before["services"])
    return None


def assess(
    rows,
    cache,
    linked,
    components=False,
    recovery=False,
    *,
    baseline=False,
    full=False,
    sample=False,
    repeat=None,
    resources=None,
    gates=False,
    iam_file=False,
    auth_file=False,
    deployment=None,
):
    require(sum((components, recovery, baseline, full, sample, repeat is not None)) <= 1, "诊断模式不可合并")
    options = {}
    if deployment is not None:
        require(deployment in LIMITS, "未知的单机部署档")
        require(gates and resources and resources.get("samples") and
                resources["before"]["deployment"] == deployment == resources["after"]["deployment"],
                "部署档与采样分区不符或缺少接收端证据")
        require(auth_file is iam_file is (deployment == "enhanced"), "单机诊断实例与部署档不符")
        require(all("serverMs" in row for row in rows), "缺少服务端采样")
        options["deployment"] = deployment
    complete_layout = gates and (deployment == "standard" or (auth_file and iam_file))
    if sample:
        require(deployment and linked, "抽样需要显式部署和真实联动")
        plan = single_host_sample()
    elif repeat is not None:
        require(type(repeat) is int and repeat in (1, 2), "补测轮次无效")
        require(complete_layout, "补测需要标准版分区或双专池和准入证据")
        plan = supplemental(linked)[repeat - 1]
    elif full:
        require(complete_layout, "完整诊断矩阵需要标准版分区或双专池和准入证据")
        plan = matrix(linked)
    else:
        plan = stability(linked) if baseline else diagnostic(linked, components, recovery)
    require(0 < len(rows) <= len(plan), "窗口数错误")
    require(
        all(row.get("iamFile", False) is iam_file for row in rows),
        "IAM 放置与复算参数不符",
    )
    require(
        all(row.get("authFile", False) is auth_file for row in rows) and (not auth_file or iam_file),
        "Auth 放置与复算参数不符",
    )
    if iam_file:
        require(
            gates and resources and resources.get("samples"),
            "IAM 专池缺少分区与准入材料",
        )
        jars = resources.get("jars", {})
        require(
            isinstance(jars.get("iam"), str)
            and re.fullmatch("[a-f0-9]{64}", jars["iam"])
            and jars["iam"] == jars.get("iam-file"),
            "IAM 双实例制品不一致",
        )
        if auth_file:
            require(
                isinstance(jars.get("auth"), str)
                and re.fullmatch("[a-f0-9]{64}", jars["auth"])
                and jars["auth"] == jars.get("auth-file"),
                "Auth 双实例制品不一致",
            )
    deltas = check_resources(rows, resources)
    require(len({"serverMs" in row for row in rows}) == 1, "不能混用有、无服务端采样的窗口")
    if gates or any("receiverGates" in row for row in rows):
        require(
            all(
                isinstance(row.get("receiverGates"), list) and len(row["receiverGates"]) == 2 for row in rows
            ),
            "缺少接收端准入采样",
        )
        for first, second in itertools.pairwise(rows):
            require(
                first["receiverGates"][1] == second["receiverGates"][0],
                "窗间存在额外文件调用或接收端重置",
            )
    errors = {}
    windows = []
    for i, row in enumerate(rows):
        try:
            windows.append(audit(i, plan[i], row, cache))
        except ValueError as e:
            errors[i] = str(e)
    output = {
        "scope": "diagnostic-only",
        "components": components,
        "recovery": recovery,
        "baseline": baseline,
        "partitioned": resources is not None,
        "linked": linked,
        "cache": cache,
        "errors": errors,
        "complete": len(plan) == len(rows),
    }
    if deployment is not None:
        output["deployment"] = deployment
    if repeat is not None:
        output["supplementalRound"] = repeat
    if sample:
        output["scope"] = "single-host-sample-only"
    if full:
        output["matrixWindows"] = len(plan)
    if deltas is not None:
        output["resourceDeltas"] = deltas
    if not errors and output["complete"] and baseline:
        result = baselines(rows, **options)
        output.update({k: v for k, v in result.items() if k != "scope"})
    elif not errors and output["complete"] and recovery:
        output.update(recovery_checks(rows, **options), windows=windows)
    elif not errors and output["complete"]:
        output.update(paired(plan, rows, **options))
    else:
        output["windows"] = windows
    return output


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("file", type=Path)
    parser.add_argument("--cache", choices=("hot", "low"), required=True)
    parser.add_argument("--linked", action="store_true")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--sample", action="store_true", help="独立三窗联动抽样，不替代完整矩阵")
    mode.add_argument("--supplemental", type=int, choices=(1, 2), help="2 RPS 独立正反序轮次")
    mode.add_argument("--matrix", action="store_true", help="单机 51 窗诊断，独立于正式验收")
    mode.add_argument("--components", action="store_true")
    mode.add_argument("--recovery", action="store_true")
    mode.add_argument("--stability", action="store_true")
    parser.add_argument("--resources", type=Path, help="分区诊断的 before 和 after 资源快照")
    parser.add_argument("--gates", action="store_true", help="要求每窗均有完整接收端准入采样")
    parser.add_argument(
        "--iam-file",
        action="store_true",
        help="独立 IAM 专口及业务端口必须同窗、同版、无跨池",
    )
    parser.add_argument("--auth-file", action="store_true", help="核对 Auth 两个实例的专口和业务计数")
    parser.add_argument("--deployment", choices=tuple(LIMITS), help="两版单机复测必填，省略仅复算旧诊断")
    args = parser.parse_args()
    report = assess(
        [json.loads(line) for line in args.file.read_text().splitlines()],
        args.cache,
        args.linked,
        args.components,
        args.recovery,
        baseline=args.stability,
        full=args.matrix,
        sample=args.sample,
        repeat=args.supplemental,
        gates=args.gates,
        iam_file=args.iam_file,
        auth_file=args.auth_file,
        deployment=args.deployment,
        resources=json.loads(args.resources.read_text()) if args.resources else None,
    )
    print(json.dumps(report, separators=(",", ":")))
    raise SystemExit(0 if report.get("stable" if args.stability or args.recovery else "timingPassed") else 1)
