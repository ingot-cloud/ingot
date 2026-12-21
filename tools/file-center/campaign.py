"""生成第三阶段固定负载序列。每个拆分和混合窗口都同时有前后基线。"""
import sys

SPLIT = ("photos", "large", "directory", "public", "pair")
RATES = (25, 2, 10)
COLD_COUNTS = {
    "gets": 50, "hits": 0, "iam": 1, "mainIamBatch": 0, "fileGateway": 1,
    "fileBff": 1, "fileAuth": 3, "transfer": 1, "fc1-file": 0,
    "failures": 0, "generation.failures": 0, "original.gets": 0, "generated": 0,
}


def series():
    yield "warm", 60, 25
    for rate in RATES:
        duration = 35 if rate == 10 else 60
        for mode in ("base", *SPLIT, "mix", "base", "mix", *reversed(SPLIT), "base"):
            yield mode, duration, rate


def repeat():
    for mode in ("base", "mix", "base", "mix", "base"):
        yield mode, 35, 25


def args(rows):
    for mode, seconds, rate in rows:
        suffix = "/8/stagger" if mode in ("warm", "mix", "pair", "large") else ""
        yield f"{mode}/{seconds}/{rate}{suffix}"


if __name__ == "__main__":
    print(*args({"main": series, "repeat": repeat}[sys.argv[1]]()))
