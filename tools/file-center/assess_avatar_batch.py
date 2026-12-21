"""核对 P3-05.4 同一成员页的 SQL、编译、分片一致性和真实展示窗口。"""
import argparse
from collections import Counter
import json
from pathlib import Path
import re
from statistics import mean

from assess_writes import percentile

PROFILES = {"old": (4, 0), "off": (1, 0), "on": (0, 1)}
SIZES = (1, 10, 50, 7)
ROUNDS = 12


def batches(rows):
    expected = [(p, i, size) for p in PROFILES for i in range(ROUNDS)
                for size in (reversed(SIZES) if i % 2 else SIZES)]
    if [(r["profile"], r["round"], r["n"]) for r in rows] != expected:
        raise ValueError("缺少完整的正反序批次")
    digests, sql = {}, {}
    for row in rows:
        p, n = row["profile"], row["n"]
        if (row["status"] != 200 or row["reads"] != 1 or not 0 < row["bytes"] <= 2 * 1024 ** 2
                or (row["parses"], row["lookups"]) != PROFILES[p]):
            raise ValueError("响应、来源批查或解析次数异常")
        pair = row["order"], row["digest"]
        if (any(not re.fullmatch(r"[a-f0-9]{64}", value) for value in pair)
                or pair != digests.setdefault(n, pair)):
            raise ValueError("引用顺序或派生图摘要变化")
        counts = Counter(command for command, _ in row["sql"])
        if (row["queries"] != len(row["sql"]) or counts["select.fw_file_reference"] != 1
                or counts["insert.fw_file_nonce"] != 1 or counts["commit"] != 1
                or counts != sql.setdefault(p, counts)):
            raise ValueError("命令数量或 SQL 分类随批次变化")
        if (not 0 < row["first"] <= row["total"] or not 0 < row["readNs"] <= row["elapsed"]
                or not 0 <= row["parseNs"] <= row["cpu"] or row["cpu"] <= 0
                or any(type(us) is not int or us < 0 for _, us in row["sql"])):
            raise ValueError("处理时序异常")
    if len({digest for _, digest in digests.values()}) != len(SIZES):
        raise ValueError("不同可见集使用了相同摘要")
    report = {}
    for profile in PROFILES:
        tested = [r for r in rows if r["profile"] == profile]
        report[profile] = {"counts": sql[profile]}
        for n in SIZES:
            data = [r for r in tested if r["n"] == n]
            report[profile][n] = dict(samples=len(data),
                                      cpuMs=round(mean(r["cpu"] for r in data) / 1e6, 3),
                                      parseUs=round(mean(r["parseNs"] for r in data) / 1000, 2),
                                      mysqlMs=round(mean(sum(us for _, us in r["sql"]) for r in data) / 1000, 3),
                                      iamP95=round(percentile([r["elapsed"] for r in data]) / 1e6, 2),
                                      clientP95=percentile([r["total"] for r in data]))
    return report


def display(rows):
    if len(rows) != 40:
        raise ValueError("需要冷、热各 20 个完整窗口")
    for i, row in enumerate(rows):
        cold = not i % 2
        expected = [1, 1, 1, 1, 50, 0, 0, 0, 50] if cold else [1, 1, 1, 1, 0, 50, 0, 0, 0]
        stamps = row["timings"]
        if row["step"] != i or row["cold"] is not cold or row["delta"] != expected:
            raise ValueError("窗口顺序、请求或存储计数错误")
        if (row["valid"] != 50 or len(stamps) != 50 or sorted(stamps) != stamps
                or any(type(t) is not int or t < 0 for t in stamps)):
            raise ValueError("头像缺失或时序非法")
    report = {}
    for offset, name, limit in [(0, "cold", 1500), (1, "warm", 500)]:
        group = rows[offset::2]
        first = percentile([r["timings"][0] for r in group])
        report[name] = dict(images=sum(r["valid"] for r in group), firstP95=first,
                            lastP95=percentile([r["timings"][-1] for r in group]), over=first > limit)
    return report


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("phase", type=Path)
    root = cli.parse_args().phase
    for name, check in (("v2-batches", batches), ("v2-display", display)):
        with (root / (name + ".jsonl")).open(encoding="utf-8") as source:
            print(json.dumps(check([json.loads(line) for line in source]), indent=2))
