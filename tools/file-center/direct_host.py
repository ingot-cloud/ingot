"""仅用于本机 arm64 诊断。虚拟机累计值和独立工作集采样分别按原压力时窗汇总。"""

import argparse
import json
import math
from pathlib import Path
from statistics import median

from direct_slo import require

CPUS = (0, 2, 3, 6)
SIZES = (0, 16, 2048, 32768)
NS = 1_000_000_000


def integers(row, length):
    require(
        type(row) is list
        and len(row) == length
        and all(type(x) is int and x >= 0 for x in row),
        "快照字段错误",
    )


def check_host(stream):
    require(len(stream) >= 2, "虚拟机采样不足")
    for i, row in enumerate(stream):
        integers(row, 14)
        require(0 < row[3] and 0 < row[4] and row[2] <= 5_000_000, "宿主计时异常")
        if i:
            old = stream[i - 1]
            require(
                0 < row[0] - old[0] <= 300_000_000
                and 0 < row[1] - old[1] <= 300_000_000
                and abs((row[0] - row[1]) - (stream[0][0] - stream[0][1])) <= 5_000_000,
                "宿主时钟漂移或中途缺采",
            )
            require(
                row[3:5] == old[3:5]
                and all(x <= y for x, y in zip(old[5:], row[5:], strict=True)),
                "宿主计数器变化或倒退",
            )


def host_delta(a, b):
    elapsed = b[0] - a[0]
    dur = [(v - u) * a[3] / a[4] for u, v in zip(a[5:10], b[5:10], strict=True)]
    user, system, pu, ps, runnable = dur
    ins, cycles, pins, pcycles = [v - u for u, v in zip(a[10:], b[10:], strict=True)]
    cpu = user + system
    require(
        0 < cpu
        and 0 <= pu + ps <= cpu
        and cycles > 0
        and ins > 0
        and 0 <= pins <= ins
        and 0 <= pcycles <= cycles,
        "宿主累计值缺失或分量无效",
    )
    return {
        "elapsedNs": elapsed,
        "cpuNs": round(cpu),
        "pCpuNs": round(pu + ps),
        "runnableNs": round(runnable),
        "instructions": ins,
        "cycles": cycles,
        "pInstructions": pins,
        "pCycles": pcycles,
        "ipc": round(ins / cycles, 4),
        "pCpuPct": round((pu + ps) * 100 / cpu, 3),
        "cyclesPerCpuNs": round(cycles / cpu, 4),
    }


def calibrate(stream, runs):
    check_host(stream)
    require(len(runs) == 12, "校准样本缺失")
    estimates = []
    last = 0
    for i, row in enumerate(runs):
        integers(row, 8)
        seq, core, size, steps, t, cpu, elapsed, value = row
        require(
            [seq, core, size, steps] == [i, 2, 0, 500000000]
            and t > last
            and 0 < cpu
            and 0 < elapsed
            and value > 0,
            "校准参数不符",
        )
        before = [h for h in stream if h[0] <= t]
        after = [h for h in stream if h[0] >= t + elapsed]
        require(before and after, "校准覆盖不足")
        a, b = before[-1], after[0]
        idle = [h for h in before if last <= h[0] <= 2 * a[0] - b[0]]
        require(idle, "缺少相邻空闲段")
        x = host_delta(a, b)
        y = host_delta(idle[-1], a)
        estimates.append(
            round(
                x["instructions"] - y["instructions"] * x["elapsedNs"] / y["elapsedNs"]
            )
        )
        last = t + elapsed
    return {
        "expectedLoopInstructions": 2000000000,
        "estimatedIncrement": estimates,
        "median": median(estimates),
    }


def check_sets(samples):
    require(len(samples) >= 16 and len(samples) % 4 == 0, "工作集采样截断")
    last = 0
    for i, row in enumerate(samples):
        integers(row, 8)
        index, core, size, steps, t, cpu, elapsed, end = row
        require(
            index == i // 4
            and core == CPUS[index % 4]
            and size == SIZES[(index // 4 + i % 4) % 4]
            and steps == (4096 if size else 65536)
            and (end > 0 if not size else (end % 16 == 0 and end < size * 256))
            and t >= last
            and cpu > 0
            and elapsed > 0,
            "工作集参数、时序或指针错误",
        )
        last = t + elapsed


def report(rows, stream, probes=None):
    check_host(stream)
    if probes is not None:
        check_sets(probes)
    output = []
    previous = 0
    for i, row in enumerate(rows):
        start, end = (round(t * NS) for t in row["window"])
        require(
            row["seq"] == i
            and previous <= start < end
            and abs(end - start - row["seconds"] * NS) <= 10000,
            "压测窗口错误",
        )
        previous = end
        require(stream[0][0] <= start and end <= stream[-1][0], "宿主采样缺少首尾")
        inside = [
            pt
            for pt in stream
            if start <= pt[0] and pt[0] + pt[2] <= end and start <= pt[0] - pt[2]
        ]
        require(len(inside) >= 2, "宿主窗内采样不足")
        item = {
            "seq": i,
            "scenario": row["scenario"],
            "snapshots": len(inside),
            "vm": host_delta(inside[0], inside[-1]),
        }
        if probes is not None:
            require(
                probes[0][4] <= start and end <= probes[-1][4], "工作集采样缺少首尾"
            )
            group = [p for p in probes if p[4] >= start and p[4] + p[6] <= end]
            item["workingSet"] = {}
            for core in CPUS:
                per_core = [r for r in group if r[1] == core]
                data = {}
                for size in SIZES:
                    points = [p for p in per_core if p[2] == size]
                    require(len(points) >= row["seconds"], "工作集采样不足")
                    values = sorted(p[5] / p[3] for p in points)
                    data[str(size)] = {
                        "n": len(values),
                        "medianNs": round(median(values), 4),
                        "p95Ns": round(values[math.ceil(0.95 * len(values)) - 1], 4),
                        "cpuNs": sum(p[5] for p in points),
                        "wallNs": sum(p[6] for p in points),
                    }
                item["workingSet"][str(core)] = data
        output.append(item)
    require(output, "没有压测窗")
    return output


def control(stream, probes, periods):
    """仅在没有应用压力时使用。去掉各阶段首尾各一秒，保持相同的观测长度。"""
    require(len(periods) == 6, "访存对照不完整")
    rows = []
    for i, (point, expected) in enumerate(
        zip(periods, (0, 16, 32768, 32768, 16, 0), strict=True)
    ):
        integers(point, 9)
        index, kib, begin = point[:3]
        require(
            index == i and kib == expected and begin == periods[0][2] + 24 * i * NS,
            "访存顺序或时长错误",
        )
        for cpu, steps, skips in (point[3:6], point[6:9]):
            if kib:
                require(
                    11 * NS <= cpu <= 13 * NS
                    and steps > 0
                    and steps % 1024 == 0
                    and skips <= 30,
                    "访存对照负载不匹配",
                )
            else:
                require(
                    cpu < 0.01 * NS and steps == 0 and skips == 0, "空闲段有额外工作"
                )
        rows.append(
            {
                "seq": i,
                "window": [begin / NS + 1, begin / NS + 23],
                "seconds": 22,
                "scenario": str(kib),
            }
        )
    return report(rows, stream, probes)


def read(path):
    return list(map(json.loads, path.read_text().splitlines()))


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("host", type=Path)
    choice = ap.add_mutually_exclusive_group(required=True)
    choice.add_argument("--windows", type=Path)
    choice.add_argument("--calibration", type=Path)
    choice.add_argument("--control", type=Path)
    ap.add_argument("--probes", type=Path)
    opts = ap.parse_args()
    if opts.control:
        if not opts.probes:
            ap.error("工作集对照缺少采样")
        results = control(read(opts.host), read(opts.probes), read(opts.control))
    elif opts.calibration:
        if opts.probes:
            ap.error("校准必须独立执行")
        results = calibrate(read(opts.host), read(opts.calibration))
    else:
        results = report(
            read(opts.windows),
            read(opts.host),
            read(opts.probes) if opts.probes else None,
        )
    print(json.dumps(results, indent=2))
