"""JDK 21 隔离对照。只导出相对时间、编译层级计数、GC 和安全点的耗时，不保存方法与日志原文。"""

import argparse
import gzip
import hashlib
import json
import re
from collections import Counter
from pathlib import Path

from direct_campaign import Window
from direct_slo import BUSINESS, ordered, percentile, require

ROLES = ("gateway", "auth", "iam")
DECORATORS = re.compile(r"^\[(\d+)ms\]\[(\d+)ms\]\[([a-z,]+) *\] (.*)$")
LEVEL = re.compile(r"^\s*\d+\s+[%!sb ]*([1-4])\s+")
STOP = re.compile(r"Reaching safepoint: (\d+) ns, .*Total: (\d+) ns$")
GC = re.compile(r"^GC\(\d+\) Pause (\w+) .* (\d+\.\d+)ms$")


def extract(lines, origin):
    collector = None
    events = []
    clocks = {}
    boot = None
    for line in lines:
        found = DECORATORS.fullmatch(line.rstrip())
        require(found, "JVM 日志缺少时间或标签")
        clock, uptime, kind, content = found.groups()
        at = int(clock) - origin
        if boot is None:
            boot = at - int(uptime)
        # 每个窗口分别采集墙钟锚点。压缩为逐秒极值，不能跨窗共用启动时的偏差。
        drift = at - int(uptime) - boot
        bucket = at // 1000
        lo, hi = clocks.get(bucket, (drift, drift))
        clocks[bucket] = min(lo, drift), max(hi, drift)
        require(clocks[bucket][1] - clocks[bucket][0] <= 5, "JVM 秒内时钟漂移")
        if kind == "gc":
            if content.startswith("Using "):
                require(
                    collector is None and content in ("Using Serial", "Using G1"),
                    "未知或重启的 JVM",
                )
                collector = content.split()[1]
            elif pause := GC.match(content):
                name = "full" if pause[1] == "Full" else "pause"
                events.append([at, name, round(float(pause[2]) * 1e6), 0])
            else:
                require(" Pause " not in content, "未知暂停格式")
        elif kind == "safepoint":
            stop = STOP.search(content)
            require(stop, "安全点日志不完整")
            events.append([at, "stop", int(stop[2]), int(stop[1])])
        elif kind == "jit,compilation":
            level = LEVEL.match(content)
            if (
                level
                and "made not entrant" not in content
                and "made zombie" not in content
            ):
                events.append([at, "compile", int(level[1]), 0])
        else:
            raise ValueError("未知的诊断日志")
    require(
        collector and {e[1] for e in events} >= {"stop", "compile"}, "缺少 JVM 事件"
    )
    return {
        "collector": collector,
        "bootMs": boot,
        "events": events,
        "clockMs": [[second, lo, hi] for second, (lo, hi) in sorted(clocks.items())],
    }


def overlaps(start, end, periods):
    return any(left < end and start < right for left, right in periods)


def report(rows, records):
    require(set(records) == set(ROLES), "JVM 角色不全")
    output = []
    origin = round(rows[0]["window"][0] * 1000)
    for record in records.values():
        require(
            record["events"]
            and max(e[0] for e in record["events"])
            >= round(rows[-1]["window"][1] * 1000) - origin,
            "JVM 日志未覆盖最后一窗",
        )
    for i, row in enumerate(rows):
        samples = ordered(row, Window(row["scenario"], row["seconds"], row["rate"]), i)
        begin = round((row["window"][0] * 1000 - origin) * 1e6)
        end = begin + row["seconds"] * 10**9
        require(
            abs(end / 1e6 - (row["window"][1] * 1000 - origin)) <= 1
            and (not i or row["window"][0] >= rows[i - 1]["window"][1]),
            "业务窗口时钟无效",
        )
        intervals = []
        for s in samples:
            start = begin + round(s[0] * 1e9 / (2 * row["rate"])) + s[4]
            intervals.append((start, start + s[7], s[7]))
        last = max(end, max(sample[1] for sample in intervals))
        out = {"seq": i, "scenario": row["scenario"]}
        for name, record in records.items():
            require(
                record["collector"] in ("Serial", "G1") and record["bootMs"] < 0,
                "JVM 启动时序错误",
            )
            bounds = []
            for second, low, high in record["clockMs"]:
                require(
                    type(second) is int
                    and type(low) is int
                    and type(high) is int
                    and low <= high,
                    "无效 JVM 时钟",
                )
                if begin // 10**9 - 1 <= second <= last // 10**9 + 1:
                    bounds.extend([low, high])
            require(bounds and max(bounds) - min(bounds) <= 5, "JVM 单窗时钟漂移")
            times = []
            gc = []
            counts = Counter()
            for ms, kind, value, delay in record["events"]:
                require(
                    all(type(k) is int for k in (ms, value, delay))
                    and 0 <= delay <= value,
                    "事件无效",
                )
                at = ms * 1000000
                if kind == "compile":
                    require(1 <= value <= 4, "编译层级错误")
                    if begin <= at < end:
                        counts[value] += 1
                else:
                    require(kind in ("pause", "full", "stop"), "未知事件")
                    if begin < at and at - value < last:
                        if kind == "stop":
                            times.append((at - value, at))
                        else:
                            gc.append((at - value, at))
                            counts[kind] += 1
            item = {
                "clockRangeMs": max(bounds) - min(bounds),
                "compiled": sum(counts[k] for k in range(1, 5)),
                "level4": counts[4],
                "gc": len(gc),
                "full": counts["full"],
                "stops": len(times),
                "maxStopMs": max((b - a for a, b in times), default=0) / 1e6,
                "maxGcMs": max((b - a for a, b in gc), default=0) / 1e6,
            }
            for key, route in enumerate(BUSINESS):
                group = intervals[key::2]
                tail = sorted(group, key=lambda s: -s[2])[: (len(group) + 19) // 20]
                item[route] = {
                    "tail": len(tail),
                    "tailStop": sum(overlaps(a, b, times) for a, b, _ in tail),
                    "tailGc": sum(overlaps(a, b, gc) for a, b, _ in tail),
                    "httpP95Ms": percentile([s[2] for s in group]) / 1e6,
                }
            out[name] = item
        output.append(out)
    return output


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("windows", type=Path)
    parser.add_argument("events", type=Path)
    parser.add_argument("--private", type=Path)
    args = parser.parse_args()
    rows = list(map(json.loads, args.windows.read_text().splitlines()))
    digest = hashlib.sha256(args.windows.read_bytes()).hexdigest()
    if args.private:
        origin = round(rows[0]["window"][0] * 1000)
        data = {}
        for role in ROLES:
            with (args.private / (role + ".log")).open() as stream:
                data[role] = extract(stream, origin)
        report(rows, data)
        with gzip.open(args.events, "xt", compresslevel=3) as target:
            json.dump(
                {"windowsSha256": digest, "roles": data}, target, separators=(",", ":")
            )
    with gzip.open(args.events, "rt") as stream:
        archive = json.load(stream)
    require(archive["windowsSha256"] == digest, "业务窗口与归档不匹配")
    print(json.dumps(report(rows, archive["roles"]), indent=2))
