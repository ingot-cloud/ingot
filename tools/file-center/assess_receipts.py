"""离线复核 V4 的查单跟踪。保留双侧 P95 判定，另报同一批慢请求的分段均值。"""
import argparse
import json
import math
from pathlib import Path
from statistics import mean

from assess_writes import COUNT, DRAWS, TRACE_ORDER, percentile, summarize
from match_receipt_sql import PATTERN

STAGES = ("bff", "access", "iam")
# 起点为相对浏览器发起的毫秒数。计数以外的其余项目为微秒。
FIELDS = ("startMs", "dispatch", "wall", "cpu", "borrows", "borrow", "commands", "driver",
          "redisCalls", "redis", "server", "tableLock", "select", "maxStatement")
DB_FIELDS = FIELDS[-4:]
COUNTS = {"borrows", "commands", "redisCalls"}
TAIL = COUNT - math.ceil(.95 * COUNT) + 1
CALLBACK = ("dispatch", "events", "settle", "check")


def decode(stage, sample):
    if len(sample) != len(FIELDS):
        raise ValueError(f"{stage} 分段字段缺失")
    values = dict(zip(FIELDS, sample))
    matched = sum(values[k] is not None for k in DB_FIELDS)
    if matched not in (0, len(DB_FIELDS)):
        raise ValueError(f"{stage} 数据库配对不完整")
    for key, value in values.items():
        if key in DB_FIELDS and not matched:
            continue
        if type(value) is not int or value < (-1 if key == "startMs" else 0):
            raise ValueError(f"{stage} {key} 非法计数或时长")
    if not values["borrows"] or not values["commands"] or not values["wall"]:
        raise ValueError(f"{stage} 缺少请求或连接记录")
    if any(values[k] > values["wall"] for k in ("cpu", "driver", "redis", "borrow")):
        raise ValueError(f"{stage} 请求内时长越界")
    if matched and (values["server"] > values["driver"]
                    or max(values["select"], values["maxStatement"]) > values["server"]):
        raise ValueError(f"{stage} 语句时长越界")
    return values


def split_request(parts, browser):
    if len(parts) != len(STAGES):
        raise ValueError("查单必须包含两次鉴权及 IAM")
    bff, access, iam = [decode(stage, part) for stage, part in zip(STAGES, parts)]
    # IAM 包含远程 access，不能把三个服务时长直接相加。
    def end(v):
        return v["startMs"] + v["wall"] / 1000

    if (end(bff) > iam["startMs"] + 2 or iam["startMs"] > access["startMs"]
            or end(access) > end(iam) + 2 or iam["wall"] < access["wall"]
            or end(iam) > browser[6] - browser[0] + 5):
        raise ValueError("查单调用顺序或时间边界错误")
    auth = {}
    for key in FIELDS[1:]:
        if bff[key] is None or access[key] is None:
            continue
        auth[key] = (max if key == "maxStatement" else sum)((bff[key], access[key]))
    if "server" in auth:
        auth["driverMinusServer"] = auth["driver"] - auth["server"]
    auth["wallMinusCpu"] = auth["wall"] - auth["cpu"]
    auth["iamWithoutAccess"] = iam["wall"] - access["wall"]
    auth["http"] = 1000 * browser[7]
    auth["outside"] = auth["http"] - iam["wall"] - bff["wall"]
    auth["dispatchAll"] = auth["dispatch"] + iam["dispatch"]
    return {"bff": bff, "access": access, "iam": iam, "auth": auth}


def stats(samples):
    result = {}
    for key in sorted(set().union(*samples) - {"startMs"}):
        series = [s[key] for s in samples if s.get(key) is not None]
        if not series:
            continue
        scale = 1 if key in COUNTS else 1000
        result[key] = dict(n=len(series), mean=round(mean(series) / scale, 4),
                           p95=round(percentile(series) / scale, 4))
    return result


def check_commands(item, groups):
    if len(groups) != len(STAGES):
        raise ValueError("缺少命令分段")
    for kind, commands in zip(STAGES, groups):
        stage = item[kind]
        if len(commands) != stage["commands"]:
            raise ValueError("命令数量错误")
        matched = stage["server"] is not None
        for driver, server in commands:
            if type(driver) is not int or driver < 0 or matched != (server is not None):
                raise ValueError("命令计时不完整")
            if matched and (type(server) is not int or not 0 <= server <= driver + 21):
                raise ValueError("数据库执行时间越界")
        # 单条命令取整与总和取整会有不足半个计时单位的差异。
        if abs(sum(d for d, _ in commands) - stage["driver"]) > (len(commands) + 1) / 2:
            raise ValueError("驱动计时合计不符")
        stage["maxDriver"] = max(d for d, _ in commands)
        if matched:
            pattern = PATTERN[kind]
            if (len(commands) != len(pattern)
                    or sum(s for _, s in commands) != stage["server"]
                    or max(s for _, s in commands) != stage["maxStatement"]
                    or sum(s for (_, s), op in zip(commands, pattern) if op == "select") != stage["select"]):
                raise ValueError("MySQL 命令计时合计不符")
            stage["maxDriverMinusServer"] = max(d - s for d, s in commands)


def window(row):
    if row["gateway"] != "5m/30m" or any(len(row[k]) != COUNT for k in ("trace", "receipt", "sql")):
        raise ValueError("网关配置不符或跟踪缺样")
    items = [split_request(t, b) for t, b in zip(row["trace"], row["receipt"])]
    for item, groups in zip(items, row["sql"]):
        check_commands(item, groups)
    slow = sorted(range(COUNT), key=lambda i: row["receipt"][i][7])[-TAIL:]
    planned = sorted(range(COUNT), key=lambda i: row["receipt"][i][6])[-TAIL:]
    result = {kind: {"all": stats([s[kind] for s in items]),
                     "tail": stats([items[i][kind] for i in slow])}
              for kind in (*STAGES, "auth")}
    # 用选中请求的实际时间线解释计划 P95，不能把各段各自的 P95 相加。
    timeline = []
    for i in planned:
        lag, prepare, _, _, _, verify, total, http, *_ = row["receipt"][i]
        auth = items[i]["auth"]
        timeline.append(dict(total=total, lag=lag, prepare=prepare, http=http, verify=verify,
                             auth=auth["wall"] / 1000, iamWithoutAccess=auth["iamWithoutAccess"] / 1000,
                             outside=round(auth["outside"] / 1000, 4)))
    result["planned"] = dict(index=planned[0], atP95=timeline[0], overlap=len(set(slow) & set(planned)),
                             tailMean={k: round(mean(v[k] for v in timeline), 4) for k in timeline[0]})
    return result


def callbacks(row):
    """复核 XHR 完成事件至客户端判定。没有加密响应头时不把拦截器耗时算成解密。"""
    samples = row["callbacks"]
    if len(samples) != COUNT:
        raise ValueError("查单回调缺样")
    for browser, sample in zip(row["receipt"], samples):
        if len(sample) != 6 or any(type(x) is not int or x < 0 for x in sample) or sample[4] > 1:
            raise ValueError("回调计时或计数非法")
        if abs(sum(sample[:4]) - 1000 * browser[5]) > 3:
            raise ValueError("回调与查单校验区间不符")
    tail = sorted(range(COUNT), key=lambda i: row["receipt"][i][6])[-TAIL:]
    result = {"encrypted": sum(x[4] for x in samples), "withLongTask": sum(x[5] > 0 for x in samples)}
    for i, name in enumerate(CALLBACK):
        series = [x[i] / 1000 for x in samples]
        result[name] = dict(p95=percentile(series), maximum=max(series),
                            tailMean=round(mean(series[n] for n in tail), 4))
    return result


def assess(rows, draws=DRAWS):
    report = summarize(rows, draws=draws, order=TRACE_ORDER)
    extended = any("callbacks" in r or "account" in r for r in rows)
    for row in rows:
        data = report["windows"][row["name"]]
        data["trace"] = window(row)
        if extended:
            expected = "different" if row["name"] in ("b5", "load2", "b6") else "same"
            if row.get("account") != expected or "callbacks" not in row:
                raise ValueError("账号对照顺序错误或回调不完整")
            data.update(account=expected, callbacks=callbacks(row))
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    with parser.parse_args().input.open(encoding="utf-8") as source:
        print(json.dumps(assess([json.loads(line) for line in source]), indent=2))
