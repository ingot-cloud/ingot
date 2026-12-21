"""核对 P3 文件独立实例池的逐窗计数和前后基线。输入为 measure.py 原始 JSONL。"""
import json
import math
import re
import sys
from pathlib import Path

from campaign import SPLIT, series, repeat

BUSINESS = ("members", "bootstrap")


def validate(row):
    mode, sec, rate = row["scenario"], row["duration"], row["rps"]
    failures = []
    photos = mode in {"photos", "pair", "mix", "warm"}
    large = mode in {"large", "pair", "mix", "warm"}
    begin, end = row["window"]
    if not math.isfinite(begin + end) or not math.isclose(end - begin, sec, abs_tol=1e-5):
        failures.append("window")
    if "affinity" in row:
        pressure = row["pressure"]
        if (pressure["peakRunnable"] < 1 or pressure["cpuWaitUs"] < 0 or pressure["samples"] < sec * 0.75
                or not sec - 4 <= pressure["seconds"] <= sec + 2):
            failures.append("pressure")
    if row["sampling"] != "actuator-heap-liveThreads-cpu":
        failures.append("sampling")
    if row["stoppedEarly"] or row["elapsed"] != sec or row["errors"]:
        failures.append("incomplete")
    if mode not in set(SPLIT) | {"base", "mix", "warm"} or rate not in (2, 10, 25) or sec < (60 if rate == 2 else 35):
        failures.append("workload")
    if any(not math.isfinite(row["latency"][k][1]) or row["latency"][k][1] <= 0 for k in BUSINESS):
        failures.append("latency")
    for k in BUSINESS:
        if row["actualCount"][k] != sec * rate:
            failures.append("samples-" + k)
        if any(row["serviceTimes"][service][k]["count"] != sec * rate for service in ("gateway", "iam")):
            failures.append("service-" + k)
        for q in (row["actualMs"][k], row["latency"][k],
                  *(row["serviceTimes"][service][k]["ms"] for service in ("gateway", "iam"))):
            if len(q) != 4 or not all(math.isfinite(d) and d > 0 for d in q) or sorted(q) != q:
                failures.append("quantiles-" + k)
    slots = row["verifiedBySlot"]
    if large and (len(slots) != 5 or min(slots) < 1 or row["bytesPerFile"] != 64 * 1024**2
                  or row["speedMiBps"] != 8 or not row["staggered"] or not row["streamSamples"].get("5")
                  or not 39 <= (row.get("downloadMiBps") or 0) <= 41):
        failures.append("download")
    counts = dict(members=sec*rate, bootstrap=sec*rate, photos=sec*10 if photos else 0,
                  public=sec*5 if mode in {"public", "mix", "warm"} else 0,
                  directory=sec*2 if mode in {"directory", "mix", "warm"} else 0,
                  download=sum(slots) if large else 0)
    for key, count in counts.items():
        if row["results"].get(key, {}) != ({"200": count} if count else {}):
            failures.append(key)
    if any(row["server"][k]["count"] != counts[k] or not 0 < row["server"][k]["totalMs"] < math.inf for k in BUSINESS):
        failures.append("server")
    file_calls = counts["photos"] + counts["directory"] + counts["download"]
    business = sec*rate*2
    connections = row["connections"]
    if (connections.get("opened", 0) < 1 or connections.get("reused", 0) < 1
            or connections["opened"] + connections["reused"] != business):
        failures.append("connections")
    authority_timer = row["server"]["authority"]
    if authority_timer["count"] != business or not 0 < authority_timer["totalMs"] < math.inf:
        failures.append("authority-timer")
    metrics = row["metrics"]
    # 本夹具的在线复核基数。来源或动作变化时须先同步复核拓扑，防止漏验或重复核验。
    authority = counts["photos"]*3 + counts["directory"]*8 + counts["download"]*13
    expected = {"fileAuth": authority, "transfer": counts["photos"] + counts["public"] + counts["download"],
                "bffCommand": business, "auth": business, "in-service-iam": business, "fc1-file": 0,
                "iam": counts["photos"], "mainIamBatch": 0, "check": 0, "fileGateway": file_calls, "fileBff": file_calls}
    for key, count in expected.items():
        if metrics.get(key) != count:
            failures.append(key)
    hits, gets = metrics.get("hits", -1), metrics.get("gets", -1)
    if (min(hits, gets) < 0 or hits + gets != 50 * counts["photos"]
            or row["avatarPages"] != (4 if photos else 0)):
        failures.append("source")
    if any(metrics.get(k) != 0 for k in ("failures", "generation.failures", "original.gets", "generated")):
        failures.append("thumbnail-errors")
    if photos and mode != "warm":
        if row["profile"]["cache"] == "hot" and gets:
            failures.append("unexpected-miss")
        if row["profile"]["cache"] == "low" and gets < 25 * counts["photos"]:
            failures.append("low-miss-load")
    return failures


def sequence(rows):
    return [(r["scenario"], r["duration"], r["rps"]) for r in rows]


def complete(rows):
    return sequence(rows) == list(series())


def campaign(rows, extra, driver="MINIO", cache="hot"):
    if not complete(rows) or sequence(extra) != list(repeat()):
        return False
    profile = rows[0]["profile"]
    if (profile["driver"] != driver or profile["cache"] != cache or not re.fullmatch(r"[a-f0-9]{64}", profile["fingerprint"])
            or any(w["profile"] != profile or w["sampling"] != rows[0]["sampling"] for w in rows + extra)):
        return False
    windows = [w["window"] for w in rows + extra]
    if any(b[0] < a[1] for a, b in zip(windows, windows[1:])):
        return False
    ok = assess(rows)
    return assess(extra) and ok


def assess(rows):
    if not rows:
        raise ValueError("没有采样")
    passed = True
    for i, row in enumerate(rows):
        mode = row["scenario"]
        errors = validate(row)
        deltas = {}
        if mode not in ("base", "warm"):
            for side, step in (("before", -1), ("after", 1)):
                base = next((rows[n] for n in range(i+step, len(rows) if step > 0 else -1, step)
                             if rows[n]["scenario"] == "base"), None)
                if not base or any(base[k] != row[k] for k in ("rps", "duration", "sampling")):
                    errors.append(side)
                    continue
                for k in BUSINESS:
                    for metric in ("latency", "actualMs"):
                        p95 = row[metric][k][1]
                        ref = base[metric][k][1]
                        key = f"{side}-{k}-{metric}"
                        if p95 > 1.1 * ref:
                            errors.append(key)
                        deltas[key] = round(100 * (p95 / ref - 1), 2)
        print(i, mode, row["rps"], deltas, errors)
        passed &= not errors
    return passed and any(row["scenario"] == "mix" for row in rows)


if __name__ == "__main__":
    import argparse
    parser = argparse.ArgumentParser()
    parser.add_argument("main", type=Path)
    parser.add_argument("repeat", type=Path)
    parser.add_argument("--driver", choices=["MINIO", "RUSTFS"], default="MINIO")
    parser.add_argument("--cache", choices=["hot", "low"], default="hot")
    parser.add_argument("--isolation", type=Path, nargs=2, metavar=("BEFORE", "AFTER"))
    config = parser.parse_args()
    rows, extra = ([json.loads(line) for line in path.read_text().splitlines()]
                   for path in (config.main, config.repeat))
    if config.isolation or any("affinity" in row or "topology" in row["profile"] for row in rows + extra):
        if not config.isolation:
            sys.exit("绑定 CPU 的报告必须提供 --isolation 前后快照")
        from isolation import verify
        before, after = (json.loads(path.read_text()) for path in config.isolation)
        verify(before, after, rows + extra)
    if not campaign(rows, extra, config.driver, config.cache):
        sys.exit("缺少完整双时长同环境对照，或有指标不合格")
