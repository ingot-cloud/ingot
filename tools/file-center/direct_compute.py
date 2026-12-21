"""Linux DEV 固定工作量旁路采样。额外消耗 CPU，所在组不用于准入。"""

import argparse
import json
import os
import sys
import time
from pathlib import Path
from statistics import median


def batch():
    value = 196409
    for i in range(8192):
        value = ((value * 257) ^ i) & 0x7FFFFFFF
    if value != 864747321:
        raise ValueError("计算结果不符")


def collect():
    allowed = sorted(os.sched_getaffinity(0))
    if not 1 <= len(allowed) <= 16:
        raise ValueError("请显式限定采样 CPU")
    for _ in range(32):
        batch()
    end = time.monotonic() + 420
    index = 0
    while time.monotonic() < end:
        target = allowed[index % len(allowed)]
        os.sched_setaffinity(0, {target})
        if os.sched_getaffinity(0) != {target}:
            raise RuntimeError("采样进程 CPU 与分配不一致")
        # 变换间隔，避免固定落在压测端的整秒或发批时点。
        time.sleep((63 + index * 7 % 17) / 1000)
        start = time.time_ns()
        wall = time.monotonic_ns()
        cpu = time.thread_time_ns()
        batch()
        cpu = time.thread_time_ns() - cpu
        wall = time.monotonic_ns() - wall
        print(json.dumps([index, target, start, cpu, wall]), flush=True)
        index += 1


def measure(rows, samples):
    cpus = sorted(
        [
            *rows[0]["profile"]["topology"]["business"],
            rows[0]["profile"]["topology"]["authority"][0],
        ]
    )
    previous = None
    for number, sample in enumerate(samples):
        if len(sample) != 5 or any(type(k) is not int for k in sample):
            raise ValueError("采样列无效")
        n, core, start, cpu, wall = sample
        if (
            n != number
            or cpus[n % len(cpus)] != core
            or not (0 < cpu <= wall)
            or (previous is not None and not 0 < start - previous < 1_000_000_000)
        ):
            raise ValueError("采样缺失、顺序或调度时钟不符")
        previous = start
    result = []
    for row in rows:
        if row["profile"] != rows[0]["profile"]:
            raise ValueError("CPU 布局变化")
        begin, end = (round(t * 1e9) for t in row["window"])
        current = {"seq": row["seq"], "scenario": row["scenario"], "cpus": {}}
        for core in cpus:
            group = [
                s
                for s in samples
                if s[1] == core and begin <= s[2] and s[2] + s[4] <= end
            ]
            if (
                len(group) < 2 * row["seconds"]
                or group[0][2] - begin > 10**9
                or end - group[-1][2] > 10**9
            ):
                raise ValueError("计算样本未覆盖整窗")
            cpu = sorted(s[3] for s in group)
            current["cpus"][str(core)] = {
                "count": len(cpu),
                "cpuP50Us": median(cpu) / 1000,
                "cpuP95Us": cpu[(len(cpu) * 95 + 99) // 100 - 1] / 1000,
                "wallP50Us": median(s[4] for s in group) / 1000,
                "busyPct": round(100 * sum(cpu) / (end - begin), 5),
            }
        result.append(current)
    return result


if __name__ == "__main__":
    if sys.argv[1:] == ["--collect"]:
        collect()
    else:
        parser = argparse.ArgumentParser(description=__doc__)
        parser.add_argument("windows", type=Path)
        parser.add_argument("samples", type=Path)
        args = parser.parse_args()
        print(
            json.dumps(
                measure(
                    *[
                        list(map(json.loads, path.read_text().splitlines()))
                        for path in (args.windows, args.samples)
                    ]
                ),
                indent=2,
            )
        )
