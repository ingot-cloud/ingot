"""V4 成员写入定向复测。只处理匿名时间序列，不用于给完整性能矩阵放行。"""
import argparse
import json
import math
import random
from pathlib import Path
from statistics import median

ORDER = ("b1", "b2", "b3", "load1", "b4", "load2", "b5")
# 查单跟踪的两轮使用各自的前后基线，不能共用中间窗。
TRACE_ORDER = ("b1", "b2", "b3", "load1", "b4", "b5", "load2", "b6")
SERIAL = ("sbase1", "sload1", "sload2", "sbase2", "sbase3", "sload3")
KINDS = ("create", "receipt", "list")
FIELDS = ("lag", "prepare", "queue", "ttfb", "body", "verify", "total", "http", "edge", "upstream", "mvc")
METRICS = ("total", "http")
COUNT = 120
BLOCK = 10  # 2 RPS，连续 5 秒
SEED = 20261219
DRAWS = 2000


def percentile(values, p=95):
    return sorted(values)[math.ceil(len(values) * p / 100) - 1]


def download_rates(row):
    """时间以首个计划到达为零。每个区间对应一份完整校验的 64 MiB 原件。"""
    name = row["name"]
    active = name.startswith("load")
    if (len(row["lanes"]) != (5 if active else 0)
            or row["complete"] != row["downloads"]
            or row["downloads"] != sum(map(len, row["lanes"]))):
        raise ValueError(f"{name} 下载数量或摘要错误")
    rates = []
    for lane in row["lanes"]:
        if not lane or lane[0][0] > 0 or lane[-1][1] < 60000:
            raise ValueError(f"{name} 下载未覆盖全窗")
        last = lane[0][0]
        for start, end in lane:
            if not math.isfinite(start + end) or not last <= start < end:
                raise ValueError(f"{name} 单路下载区间错误")
            last = end
        rates.append(64000 * len(lane) / (last - lane[0][0]))
    return rates


def check_spans(row, kind):
    spans = row["auth"][kind], row["gap"][kind], row["snapshot"][kind]
    if any(len(series) != COUNT for series in spans):
        raise ValueError(f"{row['name']} {kind} 缺少分段记录")
    for pair, gap, policy in zip(*spans):
        if pair is None and gap is None and policy is None:
            continue
        if (pair is None or len(pair) != 2 or gap is None
                or not all(math.isfinite(x) and x >= 0 for x in (*pair, gap))
                or (policy is not None and not 0 <= policy <= gap)):
            raise ValueError(f"{row['name']} {kind} 鉴权与策略时间线不一致")


def validate(rows, order=ORDER):
    """不丢弃坏样本，也不从其余窗口挑选替代对照。"""
    if order not in (ORDER, TRACE_ORDER) or tuple(r["name"] for r in rows) != order:
        raise ValueError("窗口顺序或数量错误")
    rates = {}
    for index, row in enumerate(rows):
        name = row["name"]
        if row["gateway"] != rows[0]["gateway"] or row["gateway"] not in ("3s/3s", "5m/30m"):
            raise ValueError(f"{name} 网关缓存配置不一致")
        if row["verified"] is not True or row["requests"] != COUNT * len(KINDS):
            raise ValueError(f"{name} 请求数量或回读失败")
        if row["members"] < 50:
            raise ValueError(f"{name} 首页不足 50 行")
        if index and row["members"] != rows[index - 1]["members"] + COUNT:
            raise ValueError(f"{name} 成员数量不连续")
        rates[name] = download_rates(row)
        for kind in KINDS:
            if len(row[kind]) != COUNT:
                raise ValueError(f"{name} {kind} 缺样")
            check_spans(row, kind)
            for sample in row[kind]:
                if len(sample) != len(FIELDS) or not all(math.isfinite(x) for x in sample):
                    raise ValueError(f"{name} {kind} 无效时长")
                lag, pre, queue, ttfb, body, verify, total, http, *_ = sample
                if (min(sample[1:]) < 0 or min(total, http) <= 0 or lag < -0.51
                        or abs(http - (queue + ttfb + body)) > 0.01
                        or abs(total - (lag + pre + http + verify)) > 0.01):
                    raise ValueError(f"{name} {kind} 时间线不一致")
    return rates


def interval(base, load, draws=DRAWS):
    """两窗各自有放回抽取不重叠时间块，返回 P95 相对增幅的百分位区间。"""
    rng = random.Random(SEED)

    def blocks(values):
        return [values[i:i + BLOCK] for i in range(0, len(values), BLOCK)]

    def sample(groups):
        chunks = rng.choices(groups, k=len(groups))
        return percentile([v for group in chunks for v in group])

    before, after = blocks(base), blocks(load)
    changes = [100 * (sample(after) / sample(before) - 1) for _ in range(draws)]
    return [round(percentile(changes, p), 2) for p in (2.5, 97.5)]


def serial_summary(rows):
    """单条链路直接取首尾时间，不相加三个接口的分位。"""
    if tuple(r["name"] for r in rows) != SERIAL:
        raise ValueError("串行对照窗口顺序或数量错误")
    groups = {"base": [], "load": []}
    windows = {}
    for index, row in enumerate(rows):
        name = row["name"]
        active = name.startswith("sload")
        if (row["members"] < 50 or row["members"] != rows[0]["members"] + index * 12
                or row["verified"] is not True or row["requests"] != 36 or len(row["chain"]) != 12
                or row["complete"] != row["downloads"]
                or (row["complete"] < 5 if active else row["complete"] != 0)):
            raise ValueError(f"{name} 串行对照缺样或校验失败")
        for timing in row["chain"]:
            if (len(timing) != 4 or not all(math.isfinite(t) and t > 0 for t in timing)
                    or timing[0] + .01 < sum(timing[1:])):
                raise ValueError(f"{name} 串行时间线错误")
        groups["load" if active else "base"].extend(row["chain"])
        windows[name] = row["chain"]
    return {key: {kind: round(median(values), 3)
                  for kind, values in zip(("chain", *KINDS), zip(*data))}
            for key, data in {**windows, **groups}.items()}


def endpoint_stats(row, kind):
    columns = dict(zip(FIELDS, zip(*row[kind])))
    # 逐条求差再取分位。边界由不同进程采集，差值不代表单一服务。
    columns["outsideMvc"] = [up - mvc for up, mvc in zip(columns["upstream"], columns["mvc"])]
    # 仅对 IAM 处理开始前能唯一配对的普通端口 Auth 请求归因。
    # 无法配对时保留该样本的两种总耗时，禁止在验收分位中剔除。
    segments = zip(row["auth"][kind], columns["upstream"], columns["mvc"])
    spans = [(s, up, mvc) for s, up, mvc in segments if s is not None]
    if spans:
        columns["bff"] = [s[0] for s, _, _ in spans]
        columns["access"] = [s[1] for s, _, _ in spans]
        columns["auth"] = [sum(s) for s, _, _ in spans]
        columns["residual"] = [up - mvc - sum(s) for s, up, mvc in spans]
    # 时间窗归因只用于诊断，不能将快照回源与未回源分组用作验收基线。
    snapshots = row["snapshot"][kind]
    for gap, policy in zip(row["gap"][kind], snapshots):
        if gap is not None:
            key = "gapWithSnapshot" if policy is not None else "gapWithoutSnapshot"
            columns.setdefault(key, []).append(gap)
        if policy is not None:
            columns.setdefault("snapshot", []).append(policy)
    stats = {key: [round(percentile(series, p), 3) for p in (50, 95, 99)]
             for key, series in columns.items()}
    stats["authMatched"] = len(spans)
    stats["snapshotMatched"] = sum(s is not None for s in snapshots)
    return columns, stats


def summarize(rows, draws=DRAWS, *, order=ORDER):
    rates = validate(rows, order)
    values = {}
    windows = {}
    for row in rows:
        name = row["name"]
        windows[name] = dict(mibPerSec=round(sum(rates[name]), 3), downloads=row["complete"])
        for kind in KINDS:
            values[name, kind], windows[name][kind] = endpoint_stats(row, kind)
    pairs, stability = [], {}
    baselines = [name for name in order if name.startswith("b")]
    for left, right in zip(baselines, baselines[1:]):
        drift = -1
        for kind in KINDS:
            for metric in METRICS:
                a = percentile(values[left, kind][metric])
                b = percentile(values[right, kind][metric])
                ratio = max(a, b) / min(a, b) - 1
                if ratio > drift:
                    drift, worst = ratio, (kind, metric)
        status = "unstable" if drift > .1 + 1e-12 else "variable" if drift > .05 + 1e-12 else "stable"
        stability[left + "/" + right] = dict(percent=round(100 * drift, 2), status=status,
                                             kind=worst[0], metric=worst[1])
    for i, name in enumerate(order):
        if not name.startswith("load"):
            continue
        for kind in KINDS:
            for metric in METRICS:
                load = values[name, kind][metric]
                for ref in (order[i - 1], order[i + 1]):
                    base = values[ref, kind][metric]
                    b, p = percentile(base), percentile(load)
                    pairs.append(dict(load=name, base=ref, kind=kind, metric=metric,
                                      deltaMs=round(p - b, 3), percent=round(100 * (p / b - 1), 2),
                                      over=p > 1.1 * b, ci95=interval(base, load, draws)))
    return dict(gateway=rows[0]["gateway"], windows=windows, stability=stability, pairs=pairs)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    parser.add_argument("--serial", action="store_true", help="改为复核六个串行窗口")
    args = parser.parse_args()
    with args.input.open(encoding="utf-8") as source:
        report = (serial_summary if args.serial else summarize)([json.loads(line) for line in source])
    print(json.dumps(report, ensure_ascii=False, indent=2))
