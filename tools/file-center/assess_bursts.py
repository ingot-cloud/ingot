"""P3-05.3 两接口各 25 RPS 加突发的离线容量核对。历史试验只报告，不充当复验。"""
import argparse
import json
from pathlib import Path

from assess_writes import percentile

SERIES = ("peak", "uncached", "before", "mix", "after")
RECEIVERS = ("auth", "iam", "member")
POOLS = (*RECEIVERS, "file", "file2")
RESOURCES = {"requests": "request", "jdbc": "jdbc", "redis": "redis"}


def arrivals(row):
    # 30 秒，两个接口每 40 ms 各一条，4、9、14、19、24、29 秒各多发五条。
    expected = {(i, j, k) for i in range(750) for k in (0, 1)
                for j in range(6 if i % 125 == 100 else 1)}
    samples = row["rows"]
    if len(samples) != len(expected) or {tuple(x[:3]) for x in samples} != expected:
        raise ValueError("未按计划发出完整突发序列")
    for sample in samples:
        i, _, _, delay, elapsed, good = sample
        if (any(type(v) is not int for v in sample) or delay < -500 or delay >= elapsed
                or i * 40000 + elapsed > (row["durationMs"] + 2) * 1000 or good not in (0, 1)):
            raise ValueError("业务请求时间或校验标志无效")
    network = row["network"]
    if row["name"] == "peak":
        if network:
            raise ValueError("首轮没有采集网络时间")
    else:
        if len(network) != len(expected) or sum(x[0] for x in network) != 780:
            raise ValueError("浏览器网络时间缺样")
        for kind, start, sent, end in network:
            if (any(type(v) is not int for v in (kind, start, sent, end)) or kind not in (0, 1)
                    or not -500 <= start <= sent <= end <= (row["durationMs"] + 2) * 1000):
                raise ValueError("网络时间顺序不符")
    result = {}
    for k, name in enumerate(("members", "bootstrap")):
        actual = [x for x in samples if x[2] == k]
        sends = [x[2] for x in network if x[0] == k]
        result[name] = dict(verified=sum(x[5] for x in actual),
                            plannedP95=percentile([x[4] for x in actual]) / 1000,
                            plannedP99=percentile([x[4] for x in actual], 99) / 1000,
                            delayP95=percentile([x[3] for x in actual]) / 1000,
                            sentInWindow=sum(t < 30_000_000 for t in sends) if sends else None)
    return result


def downloads(row):
    lanes = {}
    for lane, start, end, status, length, verified in row["downloads"]:
        if not start < end or (status, length, verified) != (200, 64 * 1024 ** 2, 1):
            raise ValueError("原件传输或摘要有误")
        lanes.setdefault(lane, []).append((start, end))
    if set(lanes) != (set(range(5)) if row["name"] == "mix" else set()):
        raise ValueError("下载组不符合窗口")
    rates = []
    for group in lanes.values():
        group.sort()
        if (group[0][0] > 0 or group[-1][1] < 30000
                or any(a[1] > b[0] for a, b in zip(group, group[1:]))):
            raise ValueError("下载区间重叠或未覆盖业务窗")
        rates.append(64000 * len(group) / (group[-1][1] - group[0][0]))
    return round(sum(rates), 3)


def coverage(points, duration):
    if (not points or not -1500 <= points[0][0] <= 1500 or abs(points[-1][0] - duration) > 1500
            or any(not 0 < b[0] - a[0] < 1800 for a, b in zip(points, points[1:]))):
        raise ValueError("资源采样缺失或时序有误")


def pools(row):
    plan = row["plan"]
    tuned = row["name"] in SERIES[2:]
    if (set(row["pools"]) != set(POOLS) | ({"security"} if tuned else set())
            or set(plan["slots"]) != set(RECEIVERS) or plan["replicas"] != 1
            or set(plan["businessPools"]) != {*POOLS, "gateway", "security", "bff"}
            or any(type(x) is not int or x <= 0 for x in plan["businessPools"].values())):
        raise ValueError("服务清单不完整")
    peaks, errors = {}, []
    for name, points in row["pools"].items():
        coverage(points, row["durationMs"])
        high, calls = {}, {}
        for _, point in points:
            for label, (left, peak, count) in point.items():
                if any(type(x) is not int for x in (left, peak, count)) or not 0 <= left <= peak or count < 0:
                    raise ValueError("资源计数非法")
                high[label] = max(peak, high.get(label, 0))
                calls[label] = calls.get(label, 0) + count
        peaks[name] = dict(high=high, calls=calls)
        if name in ("auth", "iam"):
            expected = 3120 if name == "auth" else 1560
            if calls.get("biz.request", 0) < expected or (tuned and calls.get("biz.dispatch", 0) < expected):
                errors.append(name + ".coverage")
        if name not in RECEIVERS:
            continue
        for resource, metric in RESOURCES.items():
            q, r, h, f = plan["slots"][name][resource]
            if (any(type(x) is not int for x in (q, r, h, f))
                    or r <= 0 or h < 0 or f <= 0 or f + r + h > q):
                raise ValueError("文件上限侵占预留")
            if resource == "jdbc" and not r <= plan["businessPools"][name] <= q - h - f:
                raise ValueError("业务连接池与预留不符")
            for zone, limit in (("biz", r), ("file", f)):
                label = zone + "." + metric
                if high.get(label, 0) > limit:
                    errors.append(name + "." + label)
            # 其他来源与后台任务分别取峰值后相加，作为保守上界。
            if sum(high.get(prefix + metric, 0) for prefix in ("job.", "other.")) > h:
                errors.append(name + ".overhead." + metric)
    return peaks, errors


def assess(rows):
    if (tuple(r["name"] for r in rows) != SERIES or rows[0]["plan"] != rows[1]["plan"]
            or any(r["plan"] != rows[2]["plan"] for r in rows[3:])):
        raise ValueError("窗口顺序或复验配置有误")
    result = {}
    for row in rows:
        name = row["name"]
        data = arrivals(row)
        rate = downloads(row)
        peaks, errors = pools(row)
        if name == "mix" and not 39 <= rate <= 41:
            errors.append("downloadRate")
        if any(x["verified"] != 780 or x["sentInWindow"] != 780 for x in data.values()):
            errors.append("business")
        plan = row["plan"]
        # 没有连接池的进程也按清单上界计入，不将各 JVM 的不同秒峰值拼成实测并发。
        mysql = sum(plan["businessPools"].values()) + sum(x["jdbc"][3] for x in plan["slots"].values())
        declared = sum(x["jdbc"][0] for x in plan["slots"].values()) + sum(
            n for k, n in plan["businessPools"].items() if k not in RECEIVERS)
        if max(mysql, declared) >= plan["databaseLimit"]:
            errors.append("mysql")
        points = row["system"]
        coverage(points, row["durationMs"])
        system = {k: max(x[k] for _, x in points)
                  for k in ("Threads_connected", "connected_clients", "blocked_clients", "evicted_keys",
                            "rejected_connections", "Innodb_row_lock_waits", "Innodb_row_lock_time", "Slow_queries")}
        system["redisPingP95Us"] = percentile([x["ping"] for _, x in points])
        system["cpu"] = round(max(sum(x["cpu"].values()) for _, x in points), 1)
        for key in ("disk", "rx", "tx"):
            rates = [1000 * (y[key] - x[key]) / (b - a) for (a, x), (b, y) in zip(points, points[1:])]
            if min(rates) < 0:
                raise ValueError("资源计数器回退")
            system[key] = round(max(rates) / (1 if key == "disk" else 1048576), 2)
        if system["Threads_connected"] >= plan["databaseLimit"] or system["connected_clients"] >= plan["clientsLimit"]:
            errors.append("connections")
        if system["evicted_keys"] or system["rejected_connections"]:
            errors.append("redis")
        result[name] = dict(traffic=data, mibPerSec=rate, mysqlBound=mysql, mysqlPlan=declared, pools=peaks, system=system,
                            issues=errors)
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    with parser.parse_args().input.open(encoding="utf-8") as source:
        print(json.dumps(assess([json.loads(line) for line in source]), indent=2))
