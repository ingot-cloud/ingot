"""从 IAM 隔离读写采样推算单库 CPU 预算。只处理已脱敏数值，不连接目标环境。"""

import argparse
import json
import math
from bisect import bisect_left
from fractions import Fraction
from pathlib import Path

WINDOW_MS = 60_000
# 每五秒采一次，两个连续样本相隔超过两个周期时，不跨缺口补值。
MAX_GAP_MS = 10_000
TARGET = Fraction(70, 100)


def demand(samples):
    """取相邻计数差。对计时段内的完整 60 秒窗口线性插值，返回最忙窗口所用核数。"""
    fields = samples["fields"]
    if len(fields) != len(set(fields)):
        raise ValueError("重复采样列")
    time = fields.index("elapsedMs")
    cpu = fields.index("usage_usec")
    points = []
    for row in samples["rows"]:
        if len(fields) != len(row):
            raise ValueError("采样列数不符")
        x, y = row[time], row[cpu]
        if type(x) is not int or type(y) is not int or x < 0 or y < 0:
            raise ValueError("采样时间和累计 CPU 微秒必须是非负整数")
        if points:
            last, before = points[-1]
            if not 0 < x - last <= MAX_GAP_MS or y < before:
                raise ValueError("采样缺失、时间乱序或累计 CPU 计数回退")
        points.append((x, y))
    if len(points) < 2 or points[-1][0] - points[0][0] < WINDOW_MS:
        return None
    times, values = zip(*points)

    def counter(at):
        i = max(1, bisect_left(times, at))
        part = Fraction(at - times[i - 1], times[i] - times[i - 1])
        return values[i - 1] + (values[i] - values[i - 1]) * part

    # 两端累计值之差分段线性，极大值必可在某一端与采样时刻重合处取得。
    starts = set(times) | {t - WINDOW_MS for t in times}
    used, start = max(
        ((counter(t + WINDOW_MS) - counter(t)) / (WINDOW_MS * 1000), t)
        for t in starts if times[0] <= t <= times[-1] - WINDOW_MS
    )
    return {"startMs": start, "peakCores": round(float(used), 4),
            "coresAt70Percent": math.ceil(used / TARGET)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("samples", type=Path, help="各场 fields 和 rows，时间从接流开始，不含停载样本")
    parser.add_argument("runs", nargs="*", help="场次名。缺省计算全部")
    args = parser.parse_args()
    data = json.loads(args.samples.read_text(encoding="utf-8"))
    results = {name: demand(data[name]) for name in args.runs or data}
    print(json.dumps({"scope": "isolated_iam_mysql_only", "windowMs": WINDOW_MS,
                      "target": float(TARGET), "runs": results}, indent=2))


if __name__ == "__main__":
    main()
