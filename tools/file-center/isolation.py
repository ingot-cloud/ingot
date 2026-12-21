"""在宿主机采集专用验收容器的 cgroup v2 数据，不输出命令行、环境变量或卷路径。"""
import argparse
import hashlib
import json
import re
import subprocess
import time
from pathlib import Path

from affinity import cpuset, validate_layout

SERVICES = {
    "business": ("auth", "iam", "gateway", "security", "bff", "19504"),
    "files": ("member", "file", "fileGateway", "fileAuth", "fileIam", "edge", "19503"),
    "authority": ("19640", "redis"), "filedb": ("19641",), "storage": ("minio",),
    "background": ("bg",), "load": ("load",),
}


def assignments(layout):
    validate_layout(layout)
    groups = dict(layout, load=layout["businessLoad"] + layout["fileLoad"])
    return {name: sorted(groups[key]) for key, names in SERVICES.items() for name in names}


def docker(*args):
    return subprocess.check_output(["docker", *args], text=True, timeout=10).strip()


def snapshot(prefix, layout):
    return sample_services(prefix, layout, assignments(layout))


def sample_services(prefix, layout, expected):
    if not re.fullmatch(r"fc3-[a-z0-9]{8,24}", prefix):
        raise ValueError("仅允许专用的 FC3 隔离环境")
    services = {}
    for name, cpus in expected.items():
        container = prefix + "-" + name
        state = docker("inspect", "-f", "{{.Id}} {{.State.StartedAt}} {{.RestartCount}} "
                       "{{.State.Running}} {{.State.OOMKilled}} {{.HostConfig.CpusetCpus}}", container)
        identity, start, restarts, running, killed, configured = state.split()
        if running != "true" or killed != "false" or cpuset(configured) != cpus:
            raise ValueError("实例状态或绑定异常 " + name)
        data = docker("exec", container, "cat", *("/sys/fs/cgroup/" + key for key in
                      ("cpuset.cpus.effective", "memory.current", "memory.swap.current",
                       "memory.events", "cpu.stat"))).splitlines()
        stats = {k: int(v) for k, v in (line.split() for line in data[3:])}
        if cpuset(data[0]) != cpus:
            raise ValueError("实际 CPU 集合不匹配 " + name)
        wait = docker("exec", container, "cat", "/sys/fs/cgroup/cpu.pressure")
        services[name] = {
            "cpuWaitUs": int(wait.splitlines()[0].split("total=")[1]),
            "instance": hashlib.sha256((identity + start).encode()).hexdigest(),
            "restarts": int(restarts), "effective": cpus, "memory": int(data[1]), "swap": int(data[2]),
            **{key: stats[key] for key in ("max", "oom", "oom_kill", "usage_usec", "throttled_usec")},
        }
    return {"time": time.time(), "topology": layout, "services": services}


def verify(before, after, windows):
    layout = before["topology"]
    verify_services(before, after, windows, assignments(layout))


def verify_services(before, after, windows, expected):
    layout = before["topology"]
    if not (before["time"] <= windows[0]["window"][0] < windows[-1]["window"][1] <= after["time"]
            and layout == after["topology"] and set(expected) == set(before["services"]) == set(after["services"])):
        raise ValueError("采样未覆盖同一拓扑的完整窗口")
    for name, cpus in expected.items():
        a, b = before["services"][name], after["services"][name]
        if (a["effective"] != cpus or b["effective"] != cpus or a["instance"] != b["instance"]
                or not re.fullmatch("[0-9a-f]{64}", a["instance"]) or a["restarts"] != b["restarts"]
                or any(a[k] != b[k] for k in ("oom", "oom_kill", "throttled_usec"))
                or b["cpuWaitUs"] < a["cpuWaitUs"]
                or b["usage_usec"] <= a["usage_usec"] or b["max"] < a["max"]
                or any(min(item["memory"], item["swap"]) < 0 for item in (a, b))):
            raise ValueError("实例更换、资源异常或 CPU 绑定不一致 " + name)
    loads = {group: sorted(layout[group]) for group in ("businessLoad", "fileLoad")}
    if any(row["affinity"] != loads or row["profile"]["fileBackground"]
           or row["profile"]["topology"] != layout for row in windows):
        raise ValueError("发压进程绑定或调度不一致")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("prefix")
    parser.add_argument("manifest", type=Path)
    args = parser.parse_args()
    print(json.dumps(snapshot(args.prefix, json.loads(args.manifest.read_text())["topology"]), indent=2))
