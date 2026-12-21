"""隔离短窗的入口、Gateway、IAM、Auth、主库逐请求归并。输出只保留窗口内序号与整数时长。"""

import argparse
import gzip
import json
import re
from decimal import Decimal
from pathlib import Path

from direct_campaign import Window
from direct_slo import BUSINESS, ordered, percentile, require

FIELDS = (
    "start",
    "status",
    "queue",
    "service",
    "cpu",
    "loans",
    "borrow",
    "commands",
    "driver",
    "redisOps",
    "redis",
    "lookup",
)


def unique(target, key, value):
    require(key not in target, "同一序号重复接收")
    target[key] = value


def pop(target, key):
    require(key in target, "请求、调用或数据库事件缺失")
    return target.pop(key)


def seconds(value):
    require(re.fullmatch(r"[0-9]+\.[0-9]{3}", value), "入口时钟无效")
    return int(Decimal(value) * 1_000_000_000)


def source(folder, name):
    return folder[name] if isinstance(folder, dict) else (folder / name).read_text()


def join(folder, rows):
    def lines(name):
        for line in source(folder, name).splitlines():
            yield line.split()

    edge, gateway, db, services = {}, {}, {}, {}
    for key, status, total, upstream in lines("edge"):
        require(status == "200", "入口失败")
        unique(edge, key, (seconds(total), seconds(upstream)))
    for key, arrival in lines("gateway"):
        unique(gateway, key, int(arrival))
    for marker, connection, elapsed, locked, errors in lines("db"):
        require(errors == "0" and int(elapsed) > 0 and int(locked) >= 0, "主库异常")
        unique(db, marker, (int(connection), int(elapsed), int(locked)))
    for name, kinds in (("iam", BUSINESS), ("auth", ("bff", "access"))):
        for key, kind, *values in lines(name):
            require(
                kind in kinds and len(values) == len(FIELDS) + 1, "服务端样本结构错误"
            )
            commands = values.pop().rstrip(",").split(",")
            event = dict(zip(FIELDS, map(int, values), strict=True))
            require(
                event.pop("status") == 200
                and min(event.values()) >= 0
                and event["commands"] == len(commands) > 0
                and (event["lookup"] > 0) == (kind == "access"),
                "服务端计数或时钟无效",
            )
            end = total = mysql = lock = 0
            for seq, record in enumerate(commands):
                cid, offset, duration = map(int, record.split(":"))
                actual, elapsed, locked = pop(db, f"{key}:{kind[:2]}:{seq}")
                require(
                    cid == actual > 0
                    and end <= offset
                    and duration > 0
                    and offset + duration <= event["service"],
                    "驱动区间或主库连接不符",
                )
                end = offset + duration
                total += duration
                mysql += elapsed
                lock += locked
            require(total == event["driver"], "驱动累计不一致")
            event.update(mysql=mysql, lock=lock, lastSql=end)
            unique(services, (key, kind), event)
    result = []
    seen = set()
    for seq, row in enumerate(rows):
        spec = Window(row["scenario"], row["seconds"], row["rate"])
        samples = ordered(row, spec, seq)
        n = len(samples)
        counts = row["counters"]
        require(
            not row["linked"]
            and not row["errors"]
            and all(
                counts[k] == n
                for k in ("businessGateway", "businessBff", "businessAccess")
            )
            and all(counts[k] == n // 2 for k in BUSINESS),
            "独立计数与诊断窗不符",
        )
        ids = source(folder, f"chain-{seq}.ids").splitlines()
        for key, sample in zip(ids, samples, strict=True):
            require(
                re.fullmatch("[0-9a-f]{32}", key)
                and key != "0" * 32
                and key not in seen,
                "入口序号无效或复用",
            )
            seen.add(key)
            route = BUSINESS[sample[1]]
            entrance, upstream = pop(edge, key)
            start = pop(gateway, key)
            bff, iam, access = [
                pop(services, (key, k)) for k in ("bff", route, "access")
            ]
            # 三个 JVM 同处一台 Linux 虚机。用单调时钟核对嵌套，不用邻近时间推测归属。
            b, a, c = [s.pop("start") for s in (bff, iam, access)]
            # 响应提交后容器仍可执行收尾。以每段最后一次数据库命令返回为因果边界，
            # 同时保留完整服务时间和超出下游开始 / 客户端计时的重叠下界。
            span = a + iam["lastSql"] - start
            require(
                0
                < start
                <= b
                < b + bff["lastSql"]
                <= a
                <= c
                < c + access["lastSql"]
                <= a + iam["lastSql"],
                "跨端调用次序异常",
            )
            require(span <= sample[7], "入口与数据库跨度冲突")
            data = {
                "i": sample[0],
                "plan": sample[8],
                "http": sample[7],
                "edge": entrance,
                "upstream": upstream,
                "toBff": b - start,
                "toIam": a - b - bff["lastSql"],
                "bffOverlap": max(0, b + bff["service"] - a),
                "iamOverlap": max(0, a + iam["service"] - start - sample[7]),
                "toAccess": c - a,
                "iamOther": iam["lastSql"] - access["lastSql"],
                "outside": sample[7] - span,
            }
            for prefix, part in (("bff", bff), ("iam", iam), ("access", access)):
                data.update({prefix + "." + k: v for k, v in part.items()})
            result.append(dict(seq=seq, **data))
    require(
        result and not (edge or gateway or db or services),
        "未匹配的额外入口、接收或数据库事件",
    )
    return result


def report(rows, events):
    require(len(events) == sum(len(r["observations"]) for r in rows), "请求总数不符")
    out = []
    offset = 0
    for seq, row in enumerate(rows):
        samples = ordered(
            row, Window(row["scenario"], row["seconds"], row["rate"]), seq
        )
        group = events[offset : offset + len(samples)]
        offset += len(samples)
        for s, e in zip(samples, group, strict=True):
            require(
                (e["seq"], e["i"], e["plan"], e["http"]) == (seq, s[0], s[8], s[7]),
                "关联序号或客户端时钟不符",
            )
            require(
                e["http"]
                == e["outside"]
                + e["toBff"]
                + e["bff.lastSql"]
                + e["toIam"]
                + e["iamOther"]
                + e["access.lastSql"],
                "链路时钟未闭合",
            )
        for i, kind in enumerate(BUSINESS):
            subset = group[i::2]
            limit = percentile([s["http"] for s in subset])
            tail = [s for s in subset if s["http"] >= limit]

            def timing(part, q):
                return {
                    k: round(percentile([s[k] for s in part], q) / 1e6, 6)
                    for k in part[0]
                    if k not in ("seq", "i")
                    and not k.endswith((".loans", ".commands", ".redisOps"))
                }

            out.append(
                {
                    "seq": seq,
                    "route": kind,
                    "n": len(subset),
                    "tail": len(tail),
                    "commands": sum(
                        s[r + ".commands"]
                        for r in ("iam", "bff", "access")
                        for s in subset
                    ),
                    "p95": timing(subset, 95),
                    "slowMedian": timing(tail, 50),
                }
            )
    return out


def anonymize(folder, rows):
    """保留原始跨端关系，不保存入口随机数、真实连接号、绝对时钟或请求内容。"""
    expected = join(folder, rows)
    names, connections, archive, base = {}, {}, {}, {}

    def alias(cid):
        return connections.setdefault(int(cid), str(1 + len(connections)))

    for index in range(len(rows)):
        name = f"chain-{index}.ids"
        ids = source(folder, name).splitlines()
        archive[name] = []
        for key in ids:
            names[key] = f"{len(names) + 1:032x}"
            archive[name].append(names[key])
    for table in ("gateway", "edge", "auth", "iam", "db"):
        archive[table] = []
        for line in source(folder, table).splitlines():
            key, *value = line.split()
            marker, *extra = key.split(":")
            if table == "gateway":
                base[marker] = int(value[0]) - 1
                value = ["1"]
            elif table == "db":
                value[0] = alias(value[0])
            elif table in ("auth", "iam"):
                value[1] = str(int(value[1]) - base[marker])
                commands = []
                for command in value[-1].rstrip(",").split(","):
                    cid, at, duration = command.split(":")
                    commands.append(
                        ":".join((alias(cid), str(int(at)), str(int(duration))))
                    )
                value[-1] = ",".join(commands)
            archive[table].append(" ".join([":".join([names[marker], *extra]), *value]))
    result = {name: "\n".join(lines) for name, lines in archive.items()}
    require(join(result, rows) == expected, "脱敏前后归因变化")
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("windows", type=Path)
    parser.add_argument("events", type=Path)
    parser.add_argument("--private", type=Path)
    args = parser.parse_args()
    rows = [json.loads(line) for line in args.windows.read_text().splitlines()]
    if args.private:
        archive = anonymize(args.private, rows)
        with gzip.open(args.events, "xt", compresslevel=3) as stream:
            json.dump(archive, stream, separators=(",", ":"))
    with gzip.open(args.events, "rt") as stream:
        print(json.dumps(report(rows, join(json.load(stream), rows)), indent=2))
