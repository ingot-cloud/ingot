"""复算隔离探针的逐次接收耗时，与独立的 HTTP 接收计数核对。不推断跨服务调用关系。"""

import argparse
import gzip
import json
import math
from bisect import bisect_left, bisect_right
from collections import Counter, defaultdict
from pathlib import Path

from direct_slo import BUSINESS, ordered, percentile, require

ROUTES = {
    "auth": {"business.bff", "business.access", "file.access", "file.session"},
    "iam": {"business.members", "business.bootstrap", "file.batch"},
}
DUAL = {
    k + suffix: {r for r in routes if r.startswith(prefix)}
    for k, routes in ROUTES.items()
    for suffix, prefix in [("", "business."), ("-file", "file.")]
}
DATABASE = ("driver", "commands", "lookup", "resolutions")
STAGES = ("dispatch", "service", "cpu", "runnable", "jdbc", "borrows")


def expected(row):
    totals = row["counters"]
    for key in (
        "members",
        "bootstrap",
        "businessGateway",
        "businessBff",
        "authorityTotal",
        "session",
        "batch",
    ):
        require(type(totals[key]) is int and totals[key] >= 0, "非法接收计数")
    business = totals["members"] + totals["bootstrap"]
    require(
        totals["businessBff"] == business == totals["businessGateway"],
        "业务接收计数不一致",
    )
    return {
        "business.bff": business,
        "business.access": business,
        "business.members": totals["members"],
        "business.bootstrap": totals["bootstrap"],
        "file.access": totals["authorityTotal"] - business,
        "file.session": totals["session"],
        "file.batch": totals["batch"],
    }


def distribution(values, stages=STAGES):
    stats = {"n": len(values)}
    if values:
        for key, column in zip(stages, zip(*values, strict=True), strict=True):
            stats[key] = [
                percentile(column, q) / (1 if key in ("borrows", "commands", "resolutions") else 1e6)
                for q in (50, 95, 99)
            ]
    return stats


def tail(row, grouped):
    """同一 Linux 时钟下，只统计双方均唯一的 IAM 时间候选，不产生正式逐请求归属。"""
    from direct_campaign import Window

    require(row["linked"] is False, "联动组需独立区分采样来源")
    records = ordered(row, Window(row["scenario"], row["seconds"], row["rate"]), row["seq"])
    result = {}
    for key, name in enumerate(BUSINESS):
        samples = records[key::2]
        events = sorted(grouped["business." + name])
        require(len(samples) == len(events), "客户端与 IAM 请求数不符")
        stamps = [stamp for stamp, _ in events]
        candidates = []
        usage = Counter()
        for i, _, _, _, lag, _, _, http, _ in samples:
            sent = row["window"][0] * 1000 + (round(i * 1e9 / (2 * row["rate"])) + lag) / 1e6
            # 只用接收开始时刻。毫秒截断的边界各留一毫秒，不按完成顺序强行配对。
            left = bisect_left(stamps, sent - 1)
            right = bisect_right(stamps, sent + http / 1e6 + 1)
            usage.update(range(left, right))
            candidates.append(left if right - left == 1 else None)
        p95 = percentile([s[7] for s in samples])
        cohorts = {}
        for slow, label in ((True, "atOrAboveP95"), (False, "belowP95")):
            indices = [c for c, s in zip(candidates, samples, strict=True) if (s[7] >= p95) == slow]
            values = [events[c][1] for c in indices if c is not None and usage[c] == 1]
            cohorts[label] = dict(distribution(values), total=len(indices))
        result[name] = dict(cohorts, httpP95Ms=p95 / 1e6)
    return result


def summarize(rows, sources, *, include_tail=False, dual=False):
    routes = DUAL if dual else ROUTES
    stages = STAGES + DATABASE if dual else STAGES
    if dual:
        from direct_gates import check_auth_split

        require(not include_tail, "双专池按实例分别复核")
        for row in rows:
            require(
                row.get("authFile") is True and row.get("iamFile") is True,
                "缺少双专池标记",
            )
            check_auth_split(row["counters"])
    require(set(sources) == set(routes) and rows, "缺少独立接收端或客户端窗口")
    windows = []
    starts = []
    for i, row in enumerate(rows):
        start, end = row["window"]
        require(
            row["seq"] == i
            and start > 0
            and end > start
            and math.isclose(end - start, row["seconds"], abs_tol=1e-5),
            "时间窗无效",
        )
        # 五路下载以 1.6 秒间隔提前启动。每个响应收完后才开始下一窗的 7 秒准备。
        first = start - (6.4 if row["verifiedBySlot"] else 0)
        require(not i or rows[i - 1]["window"][1] < first, "时间窗重叠")
        starts.append(math.floor(first * 1000))
        windows.append(defaultdict(list))
    for name, lines in sources.items():
        for line in lines:
            stamp, kind, *fields = line.split()
            require(
                kind in routes[name] and len(fields) == len(stages),
                "未知接收端或采样格式",
            )
            values = [int(x) for x in fields]
            require(
                min(values) >= 0
                and values[1] > 0
                and values[4] <= values[1]
                and (values[4] > 0) == (values[5] > 0),
                "缺失事件或非法耗时",
            )
            if dual:
                service = values[1]
                driver, commands, lookup, resolutions = values[-4:]
                require(
                    driver <= service
                    and (driver > 0) == (commands > 0)
                    and lookup <= service
                    and (lookup > 0) == (resolutions > 0),
                    "数据库计时缺失或越界",
                )
                if kind.endswith(".access"):
                    require(commands > 0 and resolutions == 1, "在线核验未覆盖")
            index = bisect_right(starts, int(stamp)) - 1
            require(index >= 0, "窗外采样")
            start, end = rows[index]["window"]
            # 提前启动的仅有下载。业务和文件请求的客户端总超时分别为 10 和 30 秒。
            if kind.startswith("business."):
                require(
                    math.floor(start * 1000) <= int(stamp) <= (end + 10) * 1000,
                    "窗外业务采样",
                )
            else:
                require(int(stamp) <= (end + 30) * 1000, "窗外文件采样")
            windows[index][kind].append((int(stamp), values))
    report = []
    for row, grouped in zip(rows, windows, strict=True):
        summary = {}
        for kind, count in expected(row).items():
            values = grouped[kind]
            require(len(values) == count, "探针与独立接收计数不一致 " + kind)
            if count == 0:
                continue
            summary[kind] = distribution([sample for _, sample in values], stages)
        if include_tail:
            summary["iamTimeCandidates"] = tail(row, grouped)
        report.append(summary)
    return report


def read_trace(path):
    """按行复核原始探针记录，支持归档后的 gzip 文件。"""
    with (
        gzip.open(path, "rt", encoding="ascii") if path.suffix == ".gz" else path.open(encoding="ascii")
    ) as stream:
        yield from stream


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--tail",
        action="store_true",
        help="本机固定组额外核对 HTTP 慢请求的 IAM 时间候选",
    )
    parser.add_argument("--dual", action="store_true", help="双专池和逐请求数据库计时")
    parser.add_argument("--auth-file", type=Path)
    parser.add_argument("--iam-file", type=Path)
    for key in ("windows", "auth", "iam"):
        parser.add_argument(key, type=Path)
    args = parser.parse_args()
    if args.dual != bool(args.auth_file and args.iam_file) or bool(args.auth_file) != bool(args.iam_file):
        parser.error("双专池必须同时指定 --dual、--auth-file 和 --iam-file")
    result = summarize(
        [json.loads(s) for s in args.windows.read_text().splitlines()],
        {n: read_trace(getattr(args, n.replace("-", "_"))) for n in (DUAL if args.dual else ROUTES)},
        dual=args.dual,
        include_tail=args.tail,
    )
    print(json.dumps(result, ensure_ascii=False))
