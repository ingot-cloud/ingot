"""Linux 双专池的窗间 CPU 诊断。只持久化线程类别、组内别名和计数。"""

import argparse
import json
from pathlib import Path

from assess_pilot import check_resources
from direct_readiness import verify_launch
from direct_slo import require
from direct_telemetry import difference

ROLES = ("gateway", "auth", "iam", "file", "auth-file", "iam-file")
KINDS = ("http", "compiler", "gc", "vm", "redis", "other")
FIELDS = ("runNs", "waitNs", "slices", "migrations", "voluntary", "involuntary")
# 仅读取目标 JVM。分类在容器内完成，不输出线程名、地址、命令行。
PROBE = r"""
set -eu
for p in /proc/1/task/[0-9]*;do
    read -r name < "$p/comm" || continue
    case "$name" in
        https-jsse-nio-*|http-nio-*|reactor-http-*) g=http ;;
        C[12]\ Compiler*) g=compiler ;;
        G1\ *|GC\ Thread*) g=gc ;;
        VM\ Thread*) g=vm ;;
        lettuce-*) g=redis ;;
        *) g=other ;;
    esac
    read -r stat < "$p/stat" || continue
    set -- ${stat##*) }
    start=${20}
    read -r run wait slices < "$p/schedstat" || continue
    migrations= voluntary= involuntary=
    while read -r key colon value;do
        if [ "$key" = se.nr_migrations ];then migrations=$value; break;fi
    done < "$p/sched" || continue
    while read -r key value;do
        case "$key" in
            voluntary_ctxt_switches:) voluntary=$value ;;
            nonvoluntary_ctxt_switches:) involuntary=$value ;;
        esac
    done < "$p/status" || continue
    test -d "$p" || continue
    echo "${p##*/} $start $g $run $wait $slices $migrations $voluntary $involuntary"
done
"""


def snapshot(raw, aliases):
    result = {}
    for line in raw.splitlines():
        tid, boot, role, *stats = line.split()
        identity = (int(tid), int(boot))
        key = str(aliases.setdefault(identity, len(aliases) + 1))
        require(
            role in KINDS and key not in result and len(stats) == len(FIELDS),
            "线程样本无效",
        )
        result[key] = [role, *map(int, stats)]
    require(result, "JVM 线程为空")
    return result


def compare(left, right):
    groups = {}
    for sample in (left, right):
        require(sample, "缺少线程快照")
        for key, (group, *counters) in sample.items():
            require(
                key.isdecimal()
                and group in KINDS
                and len(counters) == len(FIELDS)
                and all(type(c) is int and c >= 0 for c in counters),
                "非法线程统计",
            )
    retained = left.keys() & right.keys()
    changed = 0
    for key in sorted(retained):
        original, *a = left[key]
        group, *b = right[key]
        if group != original:
            changed += 1
            continue
        totals = groups.setdefault(group, dict.fromkeys(FIELDS, 0))
        for field, x, y in zip(FIELDS, a, b, strict=True):
            totals[field] += difference(x, y)
    require(groups, "没有可比线程")
    return {
        "started": len(right) - len(retained),
        "gone": len(left) - len(retained),
        "reclassified": changed,
        "groups": groups,
    }


def report(
    rows, resources, *, startup=None, boundaries=None, cache="hot", linked=False
):
    samples = resources["samples"]
    # 复用身份、资源与窗间时间验证，不能在业务窗中间采样。
    require(rows and samples, "缺少窗口或资源快照")
    require((startup is None) == (boundaries is None), "准备记录与资源边界须成对提供")
    if startup is not None:
        require(boundaries and boundaries[-1] == samples[0], "准备和压力未共享同一边界")
        verify_launch(startup, rows[0], cache=cache, linked=linked)
        check_resources(
            startup + rows, {**resources, "samples": boundaries[:-1] + samples}
        )
    else:
        check_resources(rows, resources)
    result = []
    for row, left, right in zip(rows, samples[:-1], samples[1:], strict=True):
        item = {"seq": row["seq"], "scenario": row["scenario"]}
        for role in ROLES:
            a, b = left[role], right[role]
            delta = {
                k: difference(a[k], b[k])
                for k in (
                    "usage_usec",
                    "user_usec",
                    "system_usec",
                    "throttled_usec",
                    "cpuWaitUs",
                )
            }
            delta.update(compare(a["threads"], b["threads"]))
            item[role] = delta
        result.append(item)
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("windows", type=Path)
    parser.add_argument("resources", type=Path)
    parser.add_argument("--startup", type=Path, help="三档准备记录")
    parser.add_argument("--boundaries", type=Path, help="准备阶段的四个资源边界")
    parser.add_argument("--cache", choices=("hot", "low"), default="hot")
    parser.add_argument("--linked", action="store_true")
    args = parser.parse_args()
    print(
        json.dumps(
            report(
                list(map(json.loads, args.windows.read_text().splitlines())),
                json.loads(args.resources.read_text()),
                cache=args.cache,
                linked=args.linked,
                startup=list(map(json.loads, args.startup.read_text().splitlines()))
                if args.startup
                else None,
                boundaries=list(
                    map(json.loads, args.boundaries.read_text().splitlines())
                )
                if args.boundaries
                else None,
            ),
            indent=2,
        )
    )
