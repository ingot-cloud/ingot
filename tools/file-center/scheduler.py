"""仅用于正式窗口之外的 Linux JVM 线程调度诊断。输出不包含线程名或 ID。"""
import argparse
import json
import re
import time

from isolation import docker

# Linux comm 截断到 15 字节。五位端口无法区分 Poller、Acceptor 与工作线程。
GROUPS = {"iam": "http-nio-5200-e", "auth": "http-nio-5100-e", "gateway": "reactor-http-ni",
          "fileIam": "http-nio-15200-", "fileAuth": "http-nio-15100-", "file": "http-nio-5500-e"}
READ = """
set -eu
for d in /proc/1/task/*; do
    read -r comm <"$d/comm" || continue
    [ "$comm" = "$1" ] || continue
    read -r cpu wait slices <"$d/schedstat"
    read -r stat <"$d/stat"
    set -- "$1" ${stat##*) }
    echo "${d##*/} ${21} $cpu $wait $slices"
done
"""


def snapshot(prefix):
    if not re.fullmatch(r"fc3-[a-z0-9]{8,24}", prefix):
        raise ValueError("仅允许专用的 FC3 隔离环境")
    result = {}
    for service, group in GROUPS.items():
        raw = docker("exec", prefix + "-" + service, "sh", "-c", READ, "sh", group)
        threads = {}
        for line in raw.splitlines():
            tid, start, cpu, wait, slices = map(int, line.split())
            threads[f"{tid}-{start}"] = [cpu, wait, slices]
        if not threads:
            raise ValueError("未识别到线程组 " + service)
        result[service] = {"time": time.monotonic_ns(), "threads": threads}
    return result


def delta(start, end):
    a, b = start["threads"], end["threads"]
    elapsed = end["time"] - start["time"]
    if elapsed <= 0 or not a or a.keys() != b.keys():
        raise ValueError("时间异常或线程集合变化，需重新预热后复测")
    changes = []
    for tid, values in a.items():
        cpu, wait, slices = (v - u for u, v in zip(values, b[tid], strict=True))
        if min(cpu, wait, slices) < 0:
            raise ValueError("调度计数器回退")
        changes.append((cpu, wait, slices))
    cpu, wait, slices = map(sum, zip(*changes))
    if bool(cpu or wait) != bool(slices):
        raise ValueError("调度统计不可用")
    return dict(threads=len(a), seconds=round(elapsed / 1e9, 3), cpuMs=round(cpu / 1e6, 3),
                waitMs=round(wait / 1e6, 3), slices=slices, waitUsPerSlice=round(wait / slices / 1e3, 3) if slices else None)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("prefix")
    args = parser.parse_args()
    start = snapshot(args.prefix)
    input("READY\n")
    end = snapshot(args.prefix)
    print(json.dumps({key: delta(start[key], end[key]) for key in GROUPS}))
