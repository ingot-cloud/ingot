"""Estimate placement for the Ingot worker-only replicated services before any mutation."""
from dataclasses import dataclass
from decimal import Decimal, InvalidOperation
import json

from runtime_env import Problem, memory_bytes, require

NANO = 10**9
GIB = 1024**3


@dataclass(frozen=True)
class Demand:
    replicas: int
    cpu: int
    memory: int

    def __post_init__(self):
        require(self.replicas >= 0 and self.cpu > 0 and self.memory > 0,
                "请核对副本数并显式提供正数 CPU 和内存预留")


def worker_only(constraints, maximum):
    require(not maximum and all("".join(c.split()) == "node.role==worker" for c in constraints or ()),
            "容量检查仅支持普通 Worker 放置，无法核实额外约束或每节点副本上限")


def rendered_demand(deploy):
    require(deploy.get("mode", "replicated") == "replicated", "仅支持 replicated 服务")
    placement = deploy.get("placement") or {}
    worker_only(placement.get("constraints"), placement.get("max_replicas_per_node"))
    resources = deploy.get("resources") or {}
    reservation = resources.get("reservations") or {}
    limits = resources.get("limits") or {}
    try:
        cpu = int(Decimal(str(reservation.get("cpus", 0))) * NANO)
        limit = int(Decimal(str(limits.get("cpus", 0))) * NANO)
    except (InvalidOperation, OverflowError, ValueError):
        raise Problem("请核对 CPU 预留与上限") from None
    require(not limit or cpu <= limit, "CPU 预留超过服务上限，请核对 *_CPU_RESERVATION")
    return Demand(int(deploy.get("replicas", 1)), cpu, memory_bytes(str(reservation.get("memory", 0))) or 0)


def current_demand(spec):
    mode = spec["Mode"].get("Replicated")
    require(isinstance(mode, dict), "仅支持 replicated 服务")
    task = spec["TaskTemplate"]
    placement = task.get("Placement") or {}
    worker_only(placement.get("Constraints"), placement.get("MaxReplicas"))
    reservation = (task.get("Resources") or {}).get("Reservations") or {}
    return Demand(mode["Replicas"], reservation.get("NanoCPUs", 0), reservation.get("MemoryBytes", 0))


def workers(query):
    ids = query("node", "ls", "-q").split()
    require(ids, "无法取得 Swarm 节点")
    rows = query("node", "inspect", "--format",
                 "{{.ID}} {{.Spec.Role}} {{.Spec.Availability}} {{.Status.State}} {{.Description.Platform.OS}} "
                 "{{.Description.Resources.NanoCPUs}} {{.Description.Resources.MemoryBytes}}", *ids).splitlines()
    require(len(rows) == len(ids), "节点清单已变化，请复查集群")
    free = {}
    for row in rows:
        node, role, availability, state, system, cpu, memory = row.split()
        if role == "worker" and availability == "active":
            require(system == "linux", "加密 Overlay 仅支持 Linux Worker，请核对可调度节点")
            if state == "ready":
                free[node] = (int(cpu), int(memory))
    require(free, "编排要求至少一个 Ready 且 Active 的 Linux Worker")
    return free


def check_capacity(query, stack, demands):
    free = workers(query)
    # Use service IDs, not name prefixes. Keep reservations for unrelated and omitted services.
    owned = {}
    services = query("service", "ls", "--filter", "label=com.docker.stack.namespace=" + stack,
                     "--format", "{{.Name}}").splitlines()
    existing = [name for name in services if name in demands]
    if existing:
        rows = query("service", "inspect", "--format", "{{.ID}} {{.Spec.Name}}", *existing)
        owned = dict(row.split() for row in rows.splitlines())
        require(set(owned.values()) == set(existing), "服务清单已变化，请重新预检")
    remaining = {name: demand.replicas for name, demand in demands.items()}
    # Docker may repeat task IDs when querying multiple nodes.
    tasks = sorted(set(query("node", "ps", "--no-trunc", "-q", *free).split()))
    for start in range(0, len(tasks), 100):
        batch = tasks[start:start + 100]
        rows = query("inspect", "--type", "task", "--format",
                     "{{.NodeID}} {{.ServiceID}} {{.Status.State}} {{json .Spec.Resources}}", *batch).splitlines()
        require(len(rows) == len(batch), "任务清单变化，请重新预检")
        for row in rows:
            node, service, state, resources = row.split(maxsplit=3)
            if state in ("shutdown", "complete", "failed", "rejected", "remove", "orphaned"):
                continue
            require(node in free, "任务所在节点已变化，请重新预检")
            reservation = (json.loads(resources) or {}).get("Reservations") or {}
            cpu, memory = reservation.get("NanoCPUs", 0), reservation.get("MemoryBytes", 0)
            name = owned.get(service)
            if name:
                # A stop-first replacement can reuse its slot. Pin unchanged replicas in place.
                demand = demands[name]
                if not remaining[name] or (cpu, memory) != (demand.cpu, demand.memory):
                    continue
                remaining[name] -= 1
            available_cpu, available_memory = free[node]
            free[node] = (available_cpu - cpu, available_memory - memory)

    require(all(min(pair) >= 0 for pair in free.values()), "Worker 已超出可用预留，请先核对集群资源")
    # Place large reservations first. Never assume two nodes can jointly host one replica.
    for name in sorted(demands, key=lambda n: (demands[n].cpu, demands[n].memory), reverse=True):
        demand = demands[name]
        count = remaining[name]
        for node in sorted(free, key=free.get):
            cpu, memory = free[node]
            taken = min(count, cpu // demand.cpu, memory // demand.memory)
            free[node] = (cpu - taken * demand.cpu, memory - taken * demand.memory)
            count -= taken
            if not count:
                break
        require(not count, f"Worker 容量预检未通过，{name} 仍有 {count} 个副本无法放置，"
                f"每个需 {demand.cpu / NANO:g} 核、{demand.memory / GIB:g} GiB，请核对节点预留与资源分布")
    cpu = sum(d.cpu * d.replicas for d in demands.values())
    memory = sum(d.memory * d.replicas for d in demands.values())
    print(f"容量预检通过，{len(free)} 台可用 Worker，目标合计预留 {cpu / NANO:g} 核、{memory / GIB:g} GiB。")
