"""Linux 联验的 CPU 分区。每个角色可以使用多个逻辑 CPU。"""
import asyncio
import os
import re
import time
from pathlib import Path

GROUPS = ("business", "authority", "files", "filedb", "storage", "fileLoad", "businessLoad", "background")


def validate_layout(layout):
    if not isinstance(layout, dict) or set(layout) != set(GROUPS):
        raise ValueError("缺失或未知的 CPU 资源组")
    used = set()
    for key in GROUPS:
        cpus = layout[key]
        if not isinstance(cpus, list) or not cpus:
            raise ValueError("资源组没有 CPU")
        for cpu in cpus:
            if type(cpu) is not int or not 0 <= cpu <= 65535 or cpu in used:
                raise ValueError("CPU 无效或有重叠")
            used.add(cpu)
    return layout


def affinity(layout, group, *, bind=False):
    if layout is None:
        return None
    expected = set(layout[group])
    if bind:
        os.sched_setaffinity(0, expected)
    actual = os.sched_getaffinity(0)
    if actual != expected:
        raise RuntimeError("压测进程的实际 CPU 与分区不一致")
    return sorted(actual)


def cpuset(value):
    """读取 cgroup 的有效 CPU 列表（含连续范围）。"""
    result = set()
    for part in value.split(","):
        if not re.fullmatch(r"[0-9]+(-[0-9]+)?", part):
            raise ValueError("无效 CPU 编号")
        first, _, last = part.partition("-")
        lo, hi = int(first), int(last or first)
        if lo < 0 or hi < lo or hi > 65535:
            raise ValueError("无效 CPU 范围")
        result.update(range(lo, hi + 1))
    return sorted(result)


def pressure():
    """虚拟机全局累积 CPU 排队时间及采样时可运行任务数。"""
    run = next(line for line in Path("/proc/stat").read_text().splitlines() if line.startswith("procs_running "))
    cpu = Path("/proc/pressure/cpu").read_text().splitlines()[0]
    return {"runnable": int(run.split()[1]), "cpuWaitUs": int(cpu.split("total=")[1])}


async def wait_until(deadline):
    """Linux 固定到达率使用绝对单调时钟，避免事件循环轮询超时取整。"""

    if deadline <= time.monotonic():
        await asyncio.sleep(0)
        return
    loop = asyncio.get_running_loop()
    future = loop.create_future()
    fd = os.timerfd_create(time.CLOCK_MONOTONIC, flags=os.TFD_NONBLOCK | os.TFD_CLOEXEC)

    def ready():
        loop.remove_reader(fd)
        if not future.done():
            future.set_result(None)

    try:
        os.timerfd_settime_ns(fd, flags=os.TFD_TIMER_ABSTIME, initial=round(deadline * 1e9))
        loop.add_reader(fd, ready)
        await future
    finally:
        loop.remove_reader(fd)
        os.close(fd)
