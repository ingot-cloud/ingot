"""Linux 直连组的固定计算背景与发压进程分区。只记录 CPU 和累积工作量。"""

import argparse
import hashlib
import json
import math
import os
import re
import stat
import sys
import time
import uuid
from pathlib import Path

from affinity import affinity, cpuset, validate_layout
from direct_slo import require

LOADS = ("businessLoad", "fileLoad")


def layout_file(path):
    return validate_layout(json.loads(path.read_text()))


def check_group(layout, roles):
    require(sys.platform == "linux" and hasattr(os, "timerfd_create"), "分区采集需要 Linux Python 3.13+")
    allowed = cpuset(Path("/sys/fs/cgroup/cpuset.cpus.effective").read_text().strip())
    expected = sorted(cpu for role in roles for cpu in layout[role])
    require(allowed == expected, "容器的实际 CPU 集合与清单不一致")


def background(layout, path):
    check_group(layout, ["background"])
    affinity(layout, "background", bind=True)
    block = bytes(1 << 20)
    run = uuid.uuid4().hex
    tmp = path.with_name("." + run)
    total = 0
    while True:
        for _ in range(512):
            hashlib.sha256(block).digest()
        total += 512
        sample = {
            "run": run,
            "cpus": affinity(layout, "background"),
            "timeNs": time.monotonic_ns(),
            "cpuNs": time.process_time_ns(),
            "blocks": total,
        }
        with tmp.open("x") as stream:
            json.dump(sample, stream)
        os.replace(tmp, path)


def sample(layout, path):
    check_group(layout, LOADS)
    affinity(layout, "fileLoad")
    # 共享挂载在原子替换时可能短暂返回 ENOENT。只重试打开，不复用上次采样。
    for attempt in range(3):
        try:
            fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        except FileNotFoundError as exc:
            if attempt == 2:
                raise ValueError("未收到固定背景采样") from exc
            time.sleep(0.001)
        else:
            break
    try:
        require(stat.S_ISREG(os.fstat(fd).st_mode), "背景采样须为普通文件")
        with os.fdopen(fd, "r", encoding="utf-8", closefd=False) as stream:
            record = json.load(stream)
    finally:
        os.close(fd)
    require(0 <= time.monotonic_ns() - record["timeNs"] <= 2_000_000_000, "背景采样已失效")
    return record


def validate_partition(row, layout, previous=None):
    validate_layout(layout)
    start, end = row["window"]
    require(
        all(type(v) in (float, int) and math.isfinite(v) and v > 0 for v in (start, end))
        and math.isclose(end - start, row["seconds"], abs_tol=1e-5),
        "窗口时长与调度计划不一致",
    )
    require(row["profile"] == {"topology": layout, "fileBackground": False}, "分区清单变化")
    require(row["affinity"] == {role: sorted(layout[role]) for role in LOADS}, "发压进程绑定不一致")
    first, last = row["background"]
    for point in (first, last):
        require(
            point["cpus"] == sorted(layout["background"])
            and isinstance(point["run"], str)
            and re.fullmatch("[0-9a-f]{32}", point["run"])
            and all(type(point[k]) is int and point[k] > 0 for k in ("blocks", "timeNs", "cpuNs"))
            and point["blocks"] % 512 == 0,
            "固定背景采样无效",
        )
    require(
        first["run"] == last["run"]
        and last["blocks"] > first["blocks"]
        and 0 < last["cpuNs"] - first["cpuNs"] <= last["timeNs"] - first["timeNs"] + 1_000_000
        and last["timeNs"] - first["timeNs"] >= row["seconds"] * 1_000_000_000,
        "窗口内背景重启、停滞或采集不完整",
    )
    if previous:
        require(
            previous["run"] == first["run"]
            and all(previous[k] <= first[k] for k in ("blocks", "timeNs", "cpuNs")),
            "跨窗背景进程更换或计数倒退",
        )
    return last


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("layout", type=Path)
    parser.add_argument("progress", type=Path)
    args = parser.parse_args()
    background(layout_file(args.layout), args.progress)
