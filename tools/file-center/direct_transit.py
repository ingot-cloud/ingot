"""隔离的跨进程相对时钟。必须与同一批已复算的入口、服务和主库记录配对。"""

import argparse
import gzip
import hashlib
import json
from bisect import bisect_right
from collections import defaultdict
from itertools import accumulate, pairwise
from pathlib import Path
from statistics import mean

from direct_chain import anonymize, join
from direct_slo import BUSINESS, percentile, require
from direct_vm import ROLES

VM = {"CPULoad", "Compilation", "GCPhasePause", "SafepointBegin", "SafepointEnd"}
GATEWAY = ("ingress", "bffSend", "bffHeaders", "iamSend", "iamHeaders", "reply")
SEGMENTS = {
    "preBff": ("ingress", "bffSend"),
    "bffIn": ("bffSend", "bffStart"),
    "bffOut": ("bffSql", "bffHeaders"),
    "route": ("bffHeaders", "iamSend"),
    "iamIn": ("iamSend", "iamStart"),
    "iamOut": ("iamSql", "iamHeaders"),
    "write": ("iamHeaders", "reply"),
}


def extract(folder, rows, archive):
    require(anonymize(folder, rows) == archive, "与主库关联归档不一致")
    ids = [
        key
        for i in range(len(rows))
        for key in (folder / f"chain-{i}.ids").read_text().splitlines()
    ]
    relays = {
        k: int(t)
        for k, t in (
            line.split() for line in (folder / "gateway").read_text().splitlines()
        )
    }
    base = min(relays.values())
    points = {key: {} for key in ids}
    vm = {role: [] for role in ROLES}
    for role in ROLES:
        aliases = {}
        starts = {}
        for line in (folder / (role + "-time")).read_text().splitlines():
            require(line != "invalid", "诊断读取失败")
            key, stage, ts, *rest = line.split()
            at = int(ts) - base
            if key == "vm":
                require(stage in VM, "未知 JVM 事件")
                vm[role].append([stage, at, *map(int, rest)])
            elif key in points:
                tid, run, wait, elapsed = map(int, rest)
                if role == "iam":
                    require(stage.startswith(BUSINESS), "IAM 事件归属错误")
                    stage = "iam" + stage.removeprefix("members").removeprefix(
                        "bootstrap"
                    )
                valid = {
                    "gateway": GATEWAY,
                    "iam": ("iamStart", "iamEnd"),
                    "auth": ("bffStart", "bffEnd", "accessStart", "accessEnd"),
                }
                require(
                    stage in valid[role] and stage not in points[key],
                    "事件归属错误或重复",
                )
                alias = aliases.setdefault(tid, len(aliases) + 1)
                first_run, first_wait = starts.setdefault(tid, (run, wait))
                points[key][stage] = [
                    at,
                    alias,
                    run - first_run,
                    wait - first_wait,
                    elapsed,
                ]
    return {"requests": [[relays[key] - base, points[key]] for key in ids], "vm": vm}


def vm_intervals(events):
    periods = defaultdict(list)
    stops = {}
    for stage, at, duration, detail, uncertainty in events:
        require(
            stage in VM
            and all(type(n) is int for n in (at, duration, detail, uncertainty))
            and duration >= 0
            and uncertainty >= 0,
            "JFR 时钟无效",
        )
        if stage == "SafepointBegin":
            require(detail not in stops, "安全点重复")
            stops[detail] = at
        elif stage == "SafepointEnd":
            if detail in stops:
                begin = stops.pop(detail)
                require(begin <= at + duration, "安全点时序无效")
                periods["stop"].append((begin, at + duration))
        elif stage == "CPULoad":
            periods["pulse"].append(at)
        elif stage == "Compilation":
            periods["compile"].append((at, at + duration))
        else:
            periods["gc"].append((at, at + duration))
    pulse = sorted(periods["pulse"])
    require(
        len(pulse) > 1 and all(0 < b - a <= 2500000000 for a, b in pairwise(pulse)),
        "JFR 心跳中断",
    )
    require(not stops or min(stops.values()) > pulse[-1], "安全点缺失结束事件")
    return periods


def stages(relay, points, event):
    required = set(GATEWAY) | {
        role + side for role in ("bff", "iam", "access") for side in ("Start", "End")
    }
    require(type(relay) is int and set(points) == required, "收发事件缺失或多余")
    for sample in points.values():
        require(
            len(sample) == 5
            and all(type(n) is int for n in sample)
            and sample[1] > 0
            and min(sample[2:]) >= 0,
            "线程样本无效",
        )
    times = {k: v[0] for k, v in points.items()}
    require(times["ingress"] <= relay <= times["bffSend"], "网关决策顺序错误")
    expected_bff = relay + event["toBff"]
    expected_iam = expected_bff + event["bff.lastSql"] + event["toIam"]
    expected_access = expected_iam + event["toAccess"]
    out = {}
    for role, start in (
        ("iam", expected_iam),
        ("bff", expected_bff),
        ("access", expected_access),
    ):
        first, last = points[role + "Start"], points[role + "End"]
        require(
            start
            <= first[0]
            <= start + event[role + ".lastSql"]
            <= start + event[role + ".service"]
            <= last[0],
            "与服务端数据库时序不一致",
        )
        require(
            first[1] == last[1] and first[2] <= last[2] and first[3] <= last[3],
            "接收线程改变或时钟倒退",
        )
        times[role + "Start"] = start
        times[role + "Sql"] = start + event[role + ".lastSql"]
        out[role + "Runnable"] = last[3] - first[3]
        out[role + "Queue"] = event[role + ".queue"]
    for name, (start, end) in SEGMENTS.items():
        require(times[start] <= times[end], "跨端时序错误 " + name)
        out[name] = times[end] - times[start]
    out["netty"] = times["reply"] - times["ingress"]
    out["outsideHeaders"] = event["http"] - out["netty"]
    require(out["outsideHeaders"] >= 0, "网关耗时超过 HTTP")
    out["maxRead"] = max(v[4] for v in points.values())
    return out


def overlap_index(periods):
    """用区间起止两组前缀和计算重叠纳秒数。并行编译按线程累计。"""

    def area(values):
        ordered = sorted(values)
        sums = list(accumulate(ordered, initial=0))

        def at(t):
            pos = bisect_right(ordered, t)
            return pos * t - sums[pos]

        return at

    starts = area(a for a, _ in periods)
    ends = area(b for _, b in periods)
    return lambda a, b: starts(b) - starts(a) - ends(b) + ends(a)


def report(events, data):
    require(set(data["vm"]) == set(ROLES), "进程缺失")
    timeline = {k: vm_intervals(v) for k, v in data["vm"].items()}
    measures = {
        role + "." + kind: overlap_index(windows[kind])
        for role, windows in timeline.items()
        for kind in ("gc", "stop", "compile")
    }
    groups = defaultdict(list)
    gateway_wait = defaultdict(lambda: defaultdict(list))
    for event, (relay, points) in zip(events, data["requests"], strict=True):
        values = stages(relay, points, event)
        values["http"] = event["http"]
        start, end = points["ingress"][0], points["reply"][0]
        for windows in timeline.values():
            require(
                windows["pulse"]
                and min(windows["pulse"]) <= start <= end <= max(windows["pulse"]),
                "JFR 未覆盖完整请求",
            )
        for key, overlap in measures.items():
            values[key] = overlap(start, end)
        group = (event["seq"], BUSINESS[event["i"] % 2])
        groups[group].append(values)
        for stage in ("preBff", "route", "write"):
            a, b = (points[k] for k in SEGMENTS[stage])
            if a[1] == b[1]:
                require(b[3] >= a[3], "网关调度计数倒退")
                gateway_wait[group][stage].append(b[3] - a[3])
    rows = []
    for (seq, route), group in sorted(groups.items()):
        slow = sorted(group, key=lambda d: -d["http"])[: (len(group) + 19) // 20]
        rows.append(
            {
                "seq": seq,
                "route": route,
                "count": len(group),
                "tail": len(slow),
                "gatewaySameThread": {
                    k: {"count": len(v), "waitP95Ms": percentile(v) / 1e6}
                    for k, v in gateway_wait[seq, route].items()
                },
                "tailMeanMs": {
                    k: round(mean(r[k] for r in slow) / 1e6, 6) for k in group[0]
                },
                "p95Ms": {k: percentile([r[k] for r in group]) / 1e6 for k in group[0]},
            }
        )
    return rows


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("windows", type=Path)
    parser.add_argument("chain", type=Path)
    parser.add_argument("timeline", type=Path)
    parser.add_argument("--private", type=Path)
    args = parser.parse_args()
    rows = list(map(json.loads, args.windows.read_text().splitlines()))
    digest = hashlib.sha256(args.chain.read_bytes()).hexdigest()
    with gzip.open(args.chain, "rt") as stream:
        archive = json.load(stream)
    events = join(archive, rows)
    if args.private:
        data = extract(args.private, rows, archive)
        data["chainSha256"] = digest
        report(events, data)
        with gzip.open(args.timeline, "xt", compresslevel=3) as stream:
            json.dump(data, stream, separators=(",", ":"))
    with gzip.open(args.timeline, "rt") as stream:
        data = json.load(stream)
    require(data["chainSha256"] == digest, "链路归档不匹配")
    print(json.dumps(report(events, data), indent=2))
