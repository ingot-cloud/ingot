"""P3-05 双口径。原始时间均为整数纳秒，判定不使用舍入后的百分比。"""

import argparse
import json
import math
import random
from pathlib import Path

from direct_campaign import VERSION, stability

CLOCKS = {"plan": 8, "http": 7}
BUSINESS = ("members", "bootstrap")
BLOCK = 5
SEED = 20261219
RESAMPLES = 1000
MS = 1_000_000
# (绝对上限 ms, 相对百分比, 短基线容差 ms)
LIMITS = {"standard": (40, 25, 5), "enhanced": (30, 20, 3)}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def exceeds(baseline, pressure, limits):
    require(
        all(type(v) is int and v > 0 for v in (baseline, pressure)),
        "P95 必须为正整数纳秒",
    )
    cap, rate, floor = limits
    return max(baseline, pressure) > cap * MS or (pressure - baseline) * 100 > max(
        rate * baseline, floor * MS * 100
    )


def baseline_ok(checks):
    return all(
        item["band"] != "unstable" and not item.get("absoluteOver", False)
        for check in checks for item in check["results"].values()
    )


def ordered(row, window, number):
    require(
        all(type(row[k]) is int for k in ("seq", "rate", "seconds"))
        and (row["seq"], row["rate"], row["seconds"]) == (number, window.rate, window.seconds),
        "计划顺序、频率或时长不符",
    )
    samples = row["observations"]
    require(len(samples) == 2 * window.rate * window.seconds, "业务样本不完整")
    for i, record in enumerate(samples):
        require(len(record) == 9 and all(type(x) is int for x in record), "必须为整数阶段时间")
        seq, key, status, checked, lag, wait, headers, http, plan = record
        require((seq, key) == (i, i % 2), "业务样本缺失、重复或归属错误")
        require((status, checked) == (200, 1), "业务错误或内容未核验")
        require(
            0 <= wait <= headers <= http and 0 < http <= plan and 0 <= lag <= plan - http,
            "阶段耗时或双口径不符",
        )
    return samples


def percentile(samples, q=95):
    return sorted(samples)[(len(samples) * q + 99) // 100 - 1]


def summary(samples):
    results = {}
    for group, name in enumerate(BUSINESS):
        data = samples[group::2]
        stages = {**CLOCKS, "dispatch": 4, "queue": 5, "headers": 6}
        parts = {k: [s[index] for s in data] for k, index in stages.items()}
        parts["body"] = [s[7] - s[6] for s in data]
        parts["verify"] = [s[8] - s[4] - s[7] for s in data]
        results[name] = {
            "n": len(data),
            **{k: [percentile(v, q) / 1e6 for q in (95, 99)] for k, v in parts.items()},
        }
    return results


def interval(left, right, rate):
    """分别按计划时间切连续五秒块，块内顺序不变，左右独立有放回重采样。"""
    rng = random.Random(SEED)
    step = BLOCK * rate
    require(len(left) == len(right) and len(left) % step == 0, "块长与计划不匹配")
    groups = range(0, len(left), step)

    def quantile(values):
        draw = [rng.choice(groups) for _ in groups]
        return percentile([x for i in draw for x in values[i : i + step]])

    values = []
    for _ in range(RESAMPLES):
        a, b = quantile(left), quantile(right)
        values.append(100 * (b - a) / a)
    values.sort()
    return [values[math.ceil(RESAMPLES * p) - 1] for p in (0.025, 0.975)]


def compare(before, after, rate, confidence=True, *, deployment=None):
    """省略部署档仅用于回放原 10% 诊断，不能由样本结果反选档位。"""
    require(deployment is None or deployment in LIMITS, "未知的单机部署档")
    results = {}
    for group, name in enumerate(BUSINESS):
        for clock, col in CLOCKS.items():
            left = [s[col] for s in before[group::2]]
            right = [s[col] for s in after[group::2]]
            require(len(left) == len(right) and len(left) > 0, "不可跨频率或时长比较")
            a, b = percentile(left), percentile(right)
            lo, hi = sorted((a, b))
            require(lo > 0, "零分位数无效")
            result = {
                "deltaMs": (b - a) / 1e6,
                "growthPct": 100 * (b - a) / a,
                "spreadPct": 100 * (hi - lo) / lo,
                "over": 10 * b > 11 * a,
                "band": "unstable" if 10 * hi > 11 * lo else "variable" if 20 * hi > 21 * lo else "stable",
            }
            if deployment is not None:
                cap, growth, floor = LIMITS[deployment]
                result.update(
                    alert10=result["over"],
                    absoluteOver=hi > cap * MS,
                    allowedDeltaMs=max(growth * a, floor * MS * 100) / (100 * MS),
                    over=exceeds(a, b, LIMITS[deployment]),
                )
            if confidence:
                result["growth95"] = interval(left, right, rate)
            results[name + "." + clock] = result
    return results


def baselines(rows, confidence=True, *, deployment=None):
    plan = stability()
    require(len(plan) == len(rows), "须含预热和四组各三次连续基线")
    records = [ordered(r, p, i) for i, (r, p) in enumerate(zip(rows, plan))]
    checks = []
    for start in range(1, len(plan), 3):
        for i in (start, start + 1):
            results = compare(records[i], records[i + 1], plan[i].rate, confidence, deployment=deployment)
            checks.append({"pair": [i, i + 1], "results": results})
    passed = baseline_ok(checks)
    return {
        "version": VERSION,
        "scope": "baseline-only",
        "stable": passed,
        "windows": list(map(summary, records)),
        "checks": checks,
        "blockSeconds": BLOCK,
        "seed": SEED,
        "iterations": RESAMPLES if confidence else 0,
    }


def paired(plan, rows, confidence=True, *, deployment=None):
    """每个压力窗独立核对最近的同频同长两侧基线，保留全部失败。"""
    require(len(rows) == len(plan), "矩阵不完整")
    samples = [ordered(r, p, i) for i, (r, p) in enumerate(zip(rows, plan))]
    indexes = [i for i, w in enumerate(plan) if w.mode == "base"]
    checks = []
    for i, w in enumerate(plan):
        if w.mode in ("warm", "base"):
            continue
        same = [
            n
            for n in indexes
            if (plan[n].seconds, plan[n].rate, plan[n].linked) == (w.seconds, w.rate, w.linked)
        ]
        a, b = max(n for n in same if n < i), min(n for n in same if n > i)
        stable = compare(samples[a], samples[b], w.rate, False)
        sides = [compare(samples[n], samples[i], w.rate, confidence, deployment=deployment) for n in (a, b)]
        passed = all(item["band"] != "unstable" for item in stable.values()) and not any(
            item["over"] for side in sides for item in side.values()
        )
        checks.append(
            {"index": i, "baselines": [a, b], "stability": stable, "sides": sides, "passed": passed}
        )
    require(checks, "无压力窗")
    return {
        "timingPassed": all(c["passed"] for c in checks),
        "checks": checks,
        "windows": list(map(summary, samples)),
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("file", type=Path)
    parser.add_argument("--deployment", choices=tuple(LIMITS), required=True)
    args = parser.parse_args()
    result = baselines([json.loads(line) for line in args.file.read_text().splitlines()], deployment=args.deployment)
    print(json.dumps(result, separators=(",", ":")))
    raise SystemExit(0 if result["stable"] else 1)
